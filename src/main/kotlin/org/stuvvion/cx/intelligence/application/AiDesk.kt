package org.stuvvion.cx.intelligence.application

import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.UUID
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.stuvvion.cx.configuration.api.AiPolicy
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.ConflictException

/** Sobre qué se consulta a la IA. */
data class AiSubject(val kind: SubjectKind, val id: UUID, val institutionId: UUID?)

/** Única puerta hacia el modelo: comprueba que el espacio lo acepta y su tope diario, y deja constancia de cada consulta. */
class AiDesk(private val model: LanguageModel, private val uses: AiUseRepository, private val policy: AiPolicy, private val region: RegionalPolicy, private val tx: TenantTransaction, private val clock: Clock) {
    /** Dentro de la transacción del tenant, antes de [ask]. */
    suspend fun reserve(tenantId: UUID, email: String, purpose: AiPurpose, subject: AiSubject, promptVersion: String): AiUse {
        if (!model.ready) throw ConflictException("El servidor no tiene configurado un proveedor de IA.")
        if (!policy.aiAllowed()) throw ConflictException("El uso de la IA está desactivado en la configuración del espacio.")
        val now = clock.instant()
        if (today(tenantId) >= policy.aiDailyRequests()) throw ConflictException("Se alcanzó el tope de consultas a la IA de hoy.")
        return AiUse(UUID.randomUUID(), purpose, subject.kind, subject.id, subject.institutionId, email, now, promptVersion, model.name).also { uses.insert(tenantId, it) }
    }

    /** Consultas de hoy, en la zona del espacio. */
    suspend fun today(tenantId: UUID): Int = ZoneId.of(region.timezone()).let { zone -> uses.since(tenantId, clock.instant().atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()) }

    /** Fuera de toda transacción: el modelo puede tardar. */
    suspend fun <T : Any> ask(tenantId: UUID, use: AiUse, prompt: Prompt, type: KClass<T>): T {
        fun lasted() = Duration.between(use.requestedAt, clock.instant()).toMillis()
        val done = try {
            model.ask(prompt, type)
        } catch (e: Exception) {
            withContext(NonCancellable) { tx.inTenant(tenantId) { uses.finish(tenantId, use.copy(status = AiStatus.FAILED, millis = lasted())) } }
            if (e is CancellationException) throw e
            throw ConflictException("El proveedor de IA no respondió. Inténtalo de nuevo o sigue sin la sugerencia.")
        }
        tx.inTenant(tenantId) {
            uses.finish(tenantId, use.copy(
                status = if (done.value == null) AiStatus.REFUSED else AiStatus.DONE, model = done.model, inputTokens = done.inputTokens, outputTokens = done.outputTokens, millis = lasted(), output = done.value,
            ))
        }
        return done.value ?: throw ConflictException("El proveedor de IA no quiso responder a esta consulta.")
    }
}
