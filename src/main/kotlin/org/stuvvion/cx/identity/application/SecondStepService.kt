package org.stuvvion.cx.identity.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.stuvvion.cx.audit.api.AuditOutcome
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.SecondStepNeed
import org.stuvvion.cx.identity.domain.SecondStep
import org.stuvvion.cx.identity.domain.Totp
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.SecondStepRequiredException
import org.stuvvion.cx.shared.domain.TooManyRequestsException
import org.stuvvion.cx.shared.domain.fingerprint

/** [validUntil]: hasta cuándo vale en esta sesión. null = no la ha pasado o ya caducó. */
data class SecondStepState(val active: Boolean, val need: SecondStepNeed, val validUntil: Instant?, val recoveryCodes: Int)

/** [secret] se escribe a mano si no se puede leer [uri] como código QR. Solo se muestra ahora. */
data class SecondStepEnrollment(val secret: String, val uri: String)

/** Solo se muestran una vez. */
data class RecoveryCodes(val codes: List<String>)

/** La verificación en dos pasos de cada persona. Vive en CX y no en la cuenta STUVVION: solo afecta a quien usa CX. */
class SecondStepService(private val access: AccessService, private val security: AccessSecurityRepository, private val box: SecretBox, private val audit: AuditTrail, private val clock: Clock) {

    suspend fun state(caller: Caller): SecondStepState = access.own(caller) { SecondStepState(it.secondStep, it.need, it.validUntil, security.recoveryCodes(caller.tenantId, it.member.id)) }

    /** Empieza a activarla, o a cambiarla de teléfono. Hasta confirmar, la anterior sigue valiendo. */
    suspend fun enroll(caller: Caller): SecondStepEnrollment = access.own(caller) { a ->
        requireKey()
        if (a.secondStep) requireRecent(a)
        val secret = Totp.newSecret()
        security.save(caller.tenantId, security.lockSecondStep(caller.tenantId, a.member.id).starting(box.seal(secret, a.member.id)))
        SecondStepEnrollment(secret, Totp.uri(secret, a.member.email))
    }

    suspend fun confirm(caller: Caller, code: String): RecoveryCodes = attempt(caller) { a, step, now ->
        val pending = step.pending ?: throw ConflictException("Empieza de nuevo la activación.")
        if (a.secondStep) requireRecent(a)
        val period = Totp.accept(box.open(pending, a.member.id), digits(code), now, 0) ?: return@attempt null
        security.save(caller.tenantId, step.confirmed(period, now))
        security.prove(caller.tenantId, a.member.id, caller.session!!.key, now)
        audit.record(a.member.toActor().entry(caller, if (step.active) "second_step.replaced" else "second_step.activated", "member", a.member.id))
        newCodes(caller, a)
    }

    /** Con un código de la aplicación o con uno de recuperación. */
    suspend fun verify(caller: Caller, code: String): SecondStepState {
        attempt(caller) { a, step, now -> passed(caller, a, step, code, now)?.also { security.prove(caller.tenantId, a.member.id, caller.session!!.key, now) } }
        return state(caller)
    }

    suspend fun remove(caller: Caller, code: String): SecondStepState {
        attempt(caller) { a, step, now ->
            passed(caller, a, step, code, now)?.also {
                security.removeSecondStep(caller.tenantId, a.member.id)
                audit.record(a.member.toActor().entry(caller, "second_step.removed", "member", a.member.id))
            }
        }
        return state(caller)
    }

    /** Los anteriores dejan de servir. */
    suspend fun renewCodes(caller: Caller, code: String): RecoveryCodes = attempt(caller) { a, step, now ->
        passed(caller, a, step, code, now)?.let {
            audit.record(a.member.toActor().entry(caller, "second_step.codes_renewed", "member", a.member.id))
            newCodes(caller, a)
        }
    }

    private suspend fun newCodes(caller: Caller, a: Access): RecoveryCodes {
        val codes = Totp.recoveryCodes()
        security.replaceRecoveryCodes(caller.tenantId, a.member.id, codes.map { hash(it) })
        return RecoveryCodes(codes)
    }

    /** null = código incorrecto. */
    private suspend fun passed(caller: Caller, a: Access, step: SecondStep, code: String, now: Instant): Unit? {
        val secret = step.secret ?: throw ConflictException("No tienes activa la verificación en dos pasos.")
        val typed = code.filterNot { it.isWhitespace() }
        if (typed.length == 6) {
            val period = Totp.accept(box.open(secret, a.member.id), typed, now, step.lastPeriod) ?: return null
            security.save(caller.tenantId, step.passed(period))
        } else {
            if (!security.useRecoveryCode(caller.tenantId, a.member.id, hash(typed))) return null
            security.save(caller.tenantId, step.passed(step.lastPeriod))
            audit.record(a.member.toActor().entry(caller, "second_step.recovery_used", "member", a.member.id))
        }
        return Unit
    }

    /** [action] devuelve null si el código no vale. El fallo se guarda antes de avisar: si se lanzara dentro, la transacción lo olvidaría. */
    private suspend fun <T : Any> attempt(caller: Caller, action: suspend (Access, SecondStep, Instant) -> T?): T {
        requireKey()
        val outcome: Any = access.own(caller) { a ->
            val now = clock.instant()
            val step = security.lockSecondStep(caller.tenantId, a.member.id)
            if (step.locked(now)) return@own locked()
            action(a, step, now) ?: run {
                val failed = step.failed(now)
                security.save(caller.tenantId, failed)
                if (!failed.locked(now)) return@run InvalidInputException("El código no es correcto o ya se usó.")
                audit.record(a.member.toActor().entry(caller, "second_step.locked", "member", a.member.id, outcome = AuditOutcome.DENIED))
                locked()
            }
        }
        if (outcome is CxException) throw outcome
        @Suppress("UNCHECKED_CAST")
        return outcome as T
    }

    private fun locked() = TooManyRequestsException("Demasiados intentos. Espera ${SecondStep.LOCK.toMinutes()} minutos.")

    private fun requireRecent(a: Access) {
        if (a.secondStepAt == null || a.secondStepAt + RECENT < clock.instant()) throw SecondStepRequiredException(true)
    }

    private fun requireKey() { if (!box.ready) throw ConflictException("El servidor todavía no puede guardar la verificación en dos pasos: falta su clave de cifrado.") }
    private fun digits(code: String) = code.filterNot { it.isWhitespace() }
    private fun hash(code: String) = fingerprint(code.uppercase().filter { it.isLetterOrDigit() })

    private companion object { val RECENT: Duration = Duration.ofMinutes(10) }
}
