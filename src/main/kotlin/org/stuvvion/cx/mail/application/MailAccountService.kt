package org.stuvvion.cx.mail.application

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.mail.domain.MailAccount
import org.stuvvion.cx.mail.domain.MailKind
import org.stuvvion.cx.mail.domain.MailLink
import org.stuvvion.cx.mail.domain.SmtpPlan
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.fingerprint
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.staleVersion

/** [microsoft] = se puede entrar con Microsoft. [ready] = el servidor puede guardar claves. [shared] = sin cuenta principal, las invitaciones y los avisos salen por el correo de STUVVION. [everywhere] = quien mira puede conectar cuentas de todo el espacio. */
data class MailOverview(val microsoft: Boolean, val ready: Boolean, val shared: Boolean, val everywhere: Boolean, val accounts: List<MailAccount>)
/** [url] se abre en el navegador. Al terminar, la página muestra un código que completa la conexión [id]. */
data class MailSignIn(val id: UUID, val url: String)
/** Lo que ve la persona al volver de Microsoft. [code] null = no se conectó, por [problem]. */
class MailReturn(val address: String?, val code: String?, val problem: String?)
data class MailTest(val to: String, val problem: String?)

/** Las cuentas de correo del espacio. La clave no se devuelve nunca. */
class MailAccountService(
    private val accounts: MailAccountRepository, private val relay: MailRelay, private val microsoft: MicrosoftMail, private val servers: PasswordMail, private val writer: LetterWriter, private val institutions: Institutions,
    private val box: SecretBox, private val gate: AccessGate, private val audit: AuditTrail, private val tx: TenantTransaction, private val clock: Clock, private val shared: Boolean, private val insecure: Boolean,
) {
    suspend fun overview(caller: Caller): MailOverview = gate.allow(caller, MANAGE) { actor ->
        val scope = institutions.scope(caller, actor)
        MailOverview(microsoft.ready, box.ready, shared, scope.all, accounts.all(caller.tenantId, scope))
    }

    // ---- SMTP ----
    /** Antes de guardar se comprueba que el servidor acepta el usuario y la contraseña. */
    suspend fun connect(caller: Caller, plan: SmtpPlan, password: String, institutionId: UUID?, main: Boolean): MailAccount {
        val checked = checked(plan, password)
        val draft = gate.allow(caller, MANAGE) { actor ->
            requirePlace(caller, actor, institutionId, main)
            requireFree(caller, checked.address)
            checked.account(UUID.randomUUID(), institutionId, main, actor.email, 1)
        }
        verify(draft, password)
        return gate.allow(caller, MANAGE) { actor ->
            requireFree(caller, checked.address)
            insert(caller, actor, draft, box.seal(password, draft.id))
        }
    }

    /** [password] null = conserva la guardada, salvo que cambien el servidor o el usuario: no se envía la clave de un sitio a otro. */
    suspend fun change(caller: Caller, id: UUID, plan: SmtpPlan, password: String?, main: Boolean, version: Long): MailAccount {
        val checked = checked(plan, password)
        val before = gate.allow(caller, MANAGE) { actor -> visible(caller, actor, id).also { requirePlace(caller, actor, it.institutionId, main) } }
        if (before.kind != MailKind.SMTP) throw ConflictException("Esta cuenta entra con Microsoft: no tiene servidor ni contraseña que cambiar.")
        if (checked.address != before.address) throw InvalidInputException("La dirección no se cambia. Conecta la nueva y desconecta esta.")
        val after = checked.account(id, before.institutionId, main, before.createdBy, version)
        if (password == null && (after.smtp != before.smtp || after.imap?.takeIf { it != before.imap } != null || after.login != before.login)) throw InvalidInputException("Escribe la contraseña: cambiaste el servidor o el usuario.")
        if (password != null) verify(after, password)
        return gate.allow(caller, MANAGE) { actor ->
            save(caller, actor, visible(caller, actor, id), after)
            if (password != null) accounts.setSecret(caller.tenantId, id, box.seal(password, id), clock.instant())
            accounts.find(caller.tenantId, id)!!
        }
    }

    // ---- las dos clases ----
    /** Cambia el nombre que ve quien recibe y si es la cuenta principal. */
    suspend fun rename(caller: Caller, id: UUID, name: String?, main: Boolean, version: Long): MailAccount = gate.allow(caller, MANAGE) { actor ->
        val before = visible(caller, actor, id)
        requirePlace(caller, actor, before.institutionId, main)
        save(caller, actor, before, before.copy(name = optionalText(name, "Nombre", 80), main = main, version = version))
        accounts.find(caller.tenantId, id)!!
    }

    /** Borra la clave. Los canales que la usaban dejan de enviar y lo dicen. */
    suspend fun disconnect(caller: Caller, id: UUID) = gate.allow(caller, MANAGE) { actor ->
        val account = visible(caller, actor, id)
        accounts.delete(caller.tenantId, id)
        record(caller, actor, "mail.disconnected", account, account, null)
    }

    /** Escribe a quien lo pide. */
    suspend fun test(caller: Caller, id: UUID): MailTest {
        val (account, to) = gate.allow(caller, MANAGE) { actor -> visible(caller, actor, id) to actor.email }
        val problem = try {
            relay.deliver(caller.tenantId, id, to, writer.write(account.address, account.name, to, "Prueba de correo", "Este mensaje salió de ${account.address} a través de STUV Enterprise CX. Si lo recibiste, la cuenta está bien conectada."))
            null
        } catch (e: MailFailure) { e.reason }
        return MailTest(to, problem)
    }

    // ---- Microsoft ----
    /** [accountId] = vuelve a conectar esa cuenta. */
    suspend fun startMicrosoft(caller: Caller, kind: MailKind, reads: Boolean, institutionId: UUID?, main: Boolean, accountId: UUID?): MailSignIn = gate.allow(caller, MANAGE) { actor ->
        requireBox()
        if (!microsoft.ready) throw ConflictException("Este servidor todavía no puede entrar con Microsoft. Pídeselo a STUVVION.")
        val again = accountId?.let { visible(caller, actor, it) }
        val chosen = again?.kind ?: kind
        if (chosen == MailKind.SMTP) throw InvalidInputException("Esta cuenta no es de Microsoft.")
        requirePlace(caller, actor, if (again == null) institutionId else again.institutionId, again?.main ?: main)
        val state = "${caller.tenantId.toString().replace("-", "")}.${random()}"
        val link = MailLink(UUID.randomUUID(), actor.memberId, chosen, if (again == null) institutionId else again.institutionId, reads, again?.main ?: main, again?.id, random(), clock.instant() + LINK)
        accounts.insertLink(caller.tenantId, link, fingerprint(state), clock.instant())
        MailSignIn(link.id, microsoft.signIn(chosen, reads, state, fingerprint(link.verifier), again?.address))
    }

    /**
     * Microsoft devuelve aquí a la persona, sin sesión de CX. No basta para conectar: quien envíe a otra su enlace no se queda con su correo,
     * porque el código solo lo ve quien entró y solo sirve en la sesión de quien empezó.
     */
    suspend fun returned(state: String, code: String?, error: String?): MailReturn {
        val tenantId = STATE.matchEntire(state)?.let { m -> m.groupValues[1].let { UUID.fromString("${it.take(8)}-${it.substring(8, 12)}-${it.substring(12, 16)}-${it.substring(16, 20)}-${it.drop(20)}") } } ?: return MailReturn(null, null, OLD)
        val link = tx.inTenant(tenantId) { accounts.waitingLink(tenantId, fingerprint(state), clock.instant()) } ?: return MailReturn(null, null, OLD)
        if (code == null) return MailReturn(null, null, if (error == "access_denied") "No diste permiso a CX, así que no se conectó nada." else "Microsoft no completó el acceso. Puede que el administrador de tu empresa tenga que aprobar la aplicación.")
        val grant = try { microsoft.enter(link.kind, link.reads, code, link.verifier) } catch (e: MailFailure) { return MailReturn(null, null, e.reason) }
        val refresh = grant.token.refresh ?: return MailReturn(grant.address, null, "Microsoft no dio permiso para mantener la conexión.")
        val digits = RANDOM.nextInt(1_000_000).toString().padStart(6, '0')
        val entered = link.copy(address = grant.address, name = optionalText(grant.name?.take(80), "Nombre", 80), codeHash = fingerprint("${link.id}:$digits"))
        val done = tx.inTenant(tenantId) { accounts.enterLink(tenantId, entered, box.seal(refresh, link.id)) }
        return if (done) MailReturn(grant.address, digits, null) else MailReturn(null, null, OLD)
    }

    suspend fun completeMicrosoft(caller: Caller, id: UUID, code: String): MailAccount {
        // El intento queda contado aunque el código no valga.
        val (link, sealed) = gate.allow(caller, MANAGE) { actor -> accounts.tryLink(caller.tenantId, id, actor.memberId, clock.instant()) } ?: throw NotFoundException("Esta conexión caducó. Empieza de nuevo.")
        val hash = link.codeHash
        if (sealed == null || hash == null) throw ConflictException("Todavía no has terminado de entrar en Microsoft.")
        if (link.attempts > ATTEMPTS) throw NotFoundException("Demasiados intentos. Empieza de nuevo.")
        if (!MessageDigest.isEqual(hash.encodeToByteArray(), fingerprint("$id:${code.filter { it.isDigit() }}").encodeToByteArray())) throw InvalidInputException("Ese no es el código que muestra la página.")
        val refresh = box.open(sealed, id)
        val address = link.address!!
        return gate.allow(caller, MANAGE) { actor ->
            requirePlace(caller, actor, link.institutionId, link.main)
            accounts.deleteLink(caller.tenantId, id)
            val same = accounts.byAddress(caller.tenantId, address)
            if (link.accountId != null && same?.id != link.accountId) throw ConflictException("Entraste con $address, que no es la cuenta que querías volver a conectar.")
            if (same == null) return@allow insert(caller, actor, MailAccount(UUID.randomUUID(), link.kind, address, link.name, link.institutionId, null, null, null, link.reads, link.main, createdBy = actor.email), refresh)
            if (same.kind != link.kind || (link.accountId == null && same.institutionId != link.institutionId)) throw ConflictException("$address ya está conectada de otra forma. Desconéctala primero.")
            save(caller, actor, same, same.copy(reads = link.reads, main = link.main))
            accounts.setSecret(caller.tenantId, same.id, box.seal(refresh, same.id), clock.instant())
            accounts.find(caller.tenantId, same.id)!!
        }
    }

    // ---- interno ----
    private fun checked(plan: SmtpPlan, password: String?): SmtpPlan {
        requireBox()
        val checked = plan.checked(insecure)
        if (password != null && (password.isEmpty() || password.length > 1000 || password.any { it.isISOControl() })) throw InvalidInputException("Escribe la contraseña del correo.")
        // Microsoft retira la entrada con contraseña: conectarla así dejaría de funcionar en semanas.
        if (microsoft.ready && MICROSOFT.any { checked.smtp.host == it || checked.smtp.host.endsWith(".$it") }) throw InvalidInputException("Ese correo es de Microsoft, que ya no admite entrar con contraseña. Conéctalo con el botón de Microsoft 365 u Outlook.")
        return checked
    }

    private suspend fun verify(account: MailAccount, password: String) = try { servers.check(account, password) } catch (e: MailFailure) { throw InvalidInputException(e.reason) }

    private fun SmtpPlan.account(id: UUID, institutionId: UUID?, main: Boolean, by: String, version: Long) =
        MailAccount(id, MailKind.SMTP, address, name, institutionId, username, smtp, imap, imap != null, main, createdBy = by, version = version)

    /** Por una cuenta de todo el espacio puede escribir cualquier institución: solo la conecta quien las ve todas. */
    private suspend fun requirePlace(caller: Caller, actor: Actor, institutionId: UUID?, main: Boolean) {
        institutions.requireUsable(caller, actor, institutionId)
        if (institutionId == null && !institutions.scope(caller, actor).all) throw ForbiddenOperationException("Elige una institución: no ves todas las del espacio.")
        if (institutionId != null && main) throw InvalidInputException("Las invitaciones y los avisos salen por una cuenta de todo el espacio, no de una institución.")
    }

    private suspend fun requireFree(caller: Caller, address: String) { if (accounts.byAddress(caller.tenantId, address) != null) throw ConflictException("$address ya está conectada.") }
    private fun requireBox() { if (!box.ready) throw ConflictException("Falta la clave de cifrado en el servidor (CX_TELEPHONY_KEY).") }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): MailAccount {
        val scope = institutions.scope(caller, actor)
        return accounts.find(caller.tenantId, id)?.takeIf { if (it.institutionId == null) scope.all else scope.sees(it.institutionId) } ?: throw NotFoundException("No existe esa cuenta de correo.")
    }

    private suspend fun insert(caller: Caller, actor: Actor, account: MailAccount, refresh: String) = insert(caller, actor, account, box.seal(refresh, account.id))
    private suspend fun insert(caller: Caller, actor: Actor, account: MailAccount, sealed: ByteArray): MailAccount {
        if (account.main) accounts.clearMain(caller.tenantId)
        accounts.insert(caller.tenantId, account, sealed, clock.instant())
        record(caller, actor, "mail.connected", account, null, account)
        return accounts.find(caller.tenantId, account.id)!!
    }

    private suspend fun save(caller: Caller, actor: Actor, before: MailAccount, after: MailAccount) {
        if (after.main && !before.main) accounts.clearMain(caller.tenantId)
        if (!accounts.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, "mail.changed", after, before, after)
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, account: MailAccount, before: MailAccount?, after: MailAccount?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "mail_account", account.id.toString(), before?.let(::snapshot), after?.let(::snapshot)))

    private fun snapshot(a: MailAccount) = mapOf(
        "address" to a.address, "kind" to a.kind.name, "name" to a.name, "institutionId" to a.institutionId, "server" to a.smtp?.let { "${it.host}:${it.port}" }, "incoming" to a.imap?.let { "${it.host}:${it.port}" }, "reads" to a.reads, "main" to a.main,
    )

    private fun random() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(RANDOM::nextBytes))

    private companion object {
        val MANAGE = Permission.CHANNELS_MANAGE
        val RANDOM = SecureRandom()
        val STATE = Regex("([0-9a-f]{32})\\.[A-Za-z0-9_-]{43}")
        val LINK: Duration = Duration.ofMinutes(15)
        const val ATTEMPTS = 5
        const val OLD = "Este acceso ya no vale. Vuelve a CX y empieza de nuevo."
        val MICROSOFT = listOf("office365.com", "outlook.com", "live.com", "hotmail.com")
    }
}
