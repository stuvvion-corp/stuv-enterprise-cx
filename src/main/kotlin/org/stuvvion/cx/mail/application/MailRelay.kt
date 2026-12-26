package org.stuvvion.cx.mail.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.mail.api.ConnectedMail
import org.stuvvion.cx.mail.api.MailIdentity
import org.stuvvion.cx.mail.api.MailInbox
import org.stuvvion.cx.mail.api.MailOutcome
import org.stuvvion.cx.mail.domain.MailAccount
import org.stuvvion.cx.mail.domain.MailKind
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.InvalidInputException

/**
 * Envía y lee por la cuenta de cada espacio. Si una cuenta falla no se usa otra en su lugar: el mensaje espera o falla, y se avisa a quien la administra.
 * [background] anota cómo va cada cuenta fuera de la transacción de quien llama: si esa se deshace, el motivo del fallo no se pierde con ella.
 */
class MailRelay(
    private val accounts: MailAccountRepository, private val microsoft: MicrosoftMail, private val servers: PasswordMail, private val box: SecretBox, private val notices: Notices, private val tx: TenantTransaction,
    private val clock: Clock, private val background: CoroutineScope,
) : ConnectedMail {
    private class Ready(val account: MailAccount, val sealed: ByteArray)
    /** [owners] = las claves guardadas a las que corresponde: al volver a conectar la cuenta, deja de valer. */
    private class Access(val token: String, val until: Instant, val owners: List<ByteArray>)
    private val access = ConcurrentHashMap<UUID, Access>()

    override suspend fun identity(tenantId: UUID, institutionId: UUID?, address: String): MailIdentity? =
        tx.inTenant(tenantId) { accounts.byAddress(tenantId, address.trim().lowercase()) }?.takeIf { it.institutionId == null || it.institutionId == institutionId }?.identity()

    override suspend fun main(tenantId: UUID): MailIdentity? = tx.inTenant(tenantId) { accounts.main(tenantId) }?.identity()

    override suspend fun send(tenantId: UUID, address: String, to: String, mime: ByteArray): MailOutcome = try {
        deliver(tenantId, open(tenantId, address), to, mime)
        MailOutcome.Sent
    } catch (e: MailFailure) { MailOutcome.Refused(e.reason, e.retry) }

    override suspend fun read(tenantId: UUID, address: String, cursor: String?): MailInbox {
        try {
            val ready = open(tenantId, address)
            if (!ready.account.reads) return MailInbox(emptyList(), cursor.orEmpty())
            return using(tenantId, ready) { secret -> if (ready.account.kind == MailKind.SMTP) servers.read(ready.account, secret, cursor) else microsoft.read(ready.account, secret, cursor) }
        } catch (e: MailFailure) { throw InvalidInputException(e.reason) }
    }

    /** Falla con [MailFailure]. */
    suspend fun deliver(tenantId: UUID, id: UUID, to: String, mime: ByteArray) = deliver(tenantId, load(tenantId) { accounts.find(tenantId, id) }, to, mime)

    /** Renueva las claves que llevan días sin usarse, antes de que caduquen. */
    suspend fun keepAlive() {
        if (!microsoft.ready || !box.ready) return
        for (tenant in accounts.tenantsWithStaleMail()) for (account in tx.inTenant(tenant) { accounts.stale(tenant, clock.instant() - STALE) }) try {
            using(tenant, load(tenant) { accounts.find(tenant, account.id) }) { }
        } catch (_: MailFailure) { /* Ya quedó anotado en la cuenta. */ }
    }

    // ---- interno ----
    private suspend fun open(tenantId: UUID, address: String) = load(tenantId) { accounts.byAddress(tenantId, address.trim().lowercase()) }

    private suspend fun load(tenantId: UUID, find: suspend () -> MailAccount?): Ready {
        if (!box.ready) throw MailFailure("El servidor no puede leer la clave del correo: falta su clave de cifrado.", true)
        val ready = tx.inTenant(tenantId) { find()?.let { a -> accounts.secret(tenantId, a.id)?.let { Ready(a, it) } } } ?: throw MailFailure("Ese correo ya no está conectado. Conéctalo de nuevo en Correo.", false)
        if (ready.account.expired) throw MailFailure(EXPIRED, false)
        return ready
    }

    private suspend fun deliver(tenantId: UUID, ready: Ready, to: String, mime: ByteArray) =
        using(tenantId, ready) { secret -> if (ready.account.kind == MailKind.SMTP) servers.send(ready.account, secret, to, mime) else microsoft.send(ready.account, secret, to, mime) }

    /** Llama a [action] con la contraseña, o con un token de acceso vigente, y anota cómo fue. */
    private suspend fun <T> using(tenantId: UUID, ready: Ready, action: suspend (String) -> T): T = try {
        val account = ready.account
        val result = if (account.kind == MailKind.SMTP) action(box.open(ready.sealed, account.id)) else try { action(token(tenantId, ready)) } catch (e: MailFailure) {
            // Microsoft puede retirar un token antes de su hora: se pide otro una vez.
            if (!e.expired || access.remove(account.id) == null) throw e
            action(token(tenantId, ready))
        }
        val now = clock.instant()
        if (account.failingSince != null || (account.lastOkAt ?: Instant.EPOCH) < now - FRESH) background.launch { tx.inTenant(tenantId) { accounts.worked(tenantId, account.id, now) } }
        result
    } catch (e: MailFailure) {
        if (e.account) background.launch { failed(tenantId, ready.account, e) }
        throw e
    }

    private suspend fun token(tenantId: UUID, ready: Ready): String {
        val now = clock.instant()
        val account = ready.account
        access[account.id]?.takeIf { it.until > now && it.owners.any(ready.sealed::contentEquals) }?.let { return it.token }
        val fresh = microsoft.renew(account.kind, account.reads, box.open(ready.sealed, account.id))
        val sealed = box.seal(fresh.refresh ?: box.open(ready.sealed, account.id), account.id)
        // La clave anterior sigue valiendo: si esto no llega a guardarse no se pierde nada.
        background.launch { tx.inTenant(tenantId) { accounts.renewSecret(tenantId, account.id, ready.sealed, sealed, now) } }
        access[account.id] = Access(fresh.access, fresh.expiresAt - MARGIN, listOf(ready.sealed, sealed))
        return fresh.access
    }

    private suspend fun failed(tenantId: UUID, account: MailAccount, e: MailFailure) = tx.inTenant(tenantId) {
        if (accounts.failed(tenantId, account.id, e.reason, e.expired, clock.instant())) notices.tellThoseWith(
            tenantId, Permission.CHANNELS_MANAGE, account.institutionId, "El correo ${account.address} dejó de funcionar: ${e.reason}", NoticeSubject("mail_account", account.id),
        )
    }

    private fun MailAccount.identity() = MailIdentity(address, name, reads)

    companion object {
        const val EXPIRED = "Hay que volver a conectar este correo con Microsoft, en la sección Correo."
        private val FRESH: Duration = Duration.ofHours(1)
        private val MARGIN: Duration = Duration.ofMinutes(5)
        private val STALE: Duration = Duration.ofDays(7)
    }
}
