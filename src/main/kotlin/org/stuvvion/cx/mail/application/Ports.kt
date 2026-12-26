package org.stuvvion.cx.mail.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.mail.api.MailInbox
import org.stuvvion.cx.mail.domain.MailAccount
import org.stuvvion.cx.mail.domain.MailKind
import org.stuvvion.cx.mail.domain.MailLink
import org.stuvvion.cx.shared.domain.InstitutionScope

/** El servidor de correo no aceptó. [account] = falla la cuenta, no este mensaje; [expired] = además hay que volver a conectarla. El mensaje se muestra a las personas. */
class MailFailure(val reason: String, val retry: Boolean, val account: Boolean = false, val expired: Boolean = false) : Exception(reason)

interface MailAccountRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<MailAccount>
    suspend fun find(tenantId: UUID, id: UUID): MailAccount?
    suspend fun byAddress(tenantId: UUID, address: String): MailAccount?
    suspend fun main(tenantId: UUID): MailAccount?
    suspend fun insert(tenantId: UUID, account: MailAccount, secret: ByteArray, at: Instant)
    /** Todo menos la clave y cómo va. false = la cambió otra persona. */
    suspend fun update(tenantId: UUID, account: MailAccount): Boolean
    /** Deja de haber cuenta principal. */
    suspend fun clearMain(tenantId: UUID)
    suspend fun delete(tenantId: UUID, id: UUID)
    suspend fun secret(tenantId: UUID, id: UUID): ByteArray?
    /** Clave nueva: borra también los fallos anteriores. */
    suspend fun setSecret(tenantId: UUID, id: UUID, secret: ByteArray, at: Instant)
    /** La misma cuenta con su clave renovada, si nadie la cambió entretanto. */
    suspend fun renewSecret(tenantId: UUID, id: UUID, before: ByteArray, after: ByteArray, at: Instant)
    suspend fun worked(tenantId: UUID, id: UUID, at: Instant)
    /** true = hasta ahora funcionaba. */
    suspend fun failed(tenantId: UUID, id: UUID, problem: String, expired: Boolean, at: Instant): Boolean
    suspend fun tenantsWithStaleMail(): List<UUID>
    suspend fun stale(tenantId: UUID, before: Instant): List<MailAccount>

    suspend fun insertLink(tenantId: UUID, link: MailLink, stateHash: String, now: Instant)
    /** La que espera la vuelta de Microsoft, sin usar y a tiempo. */
    suspend fun waitingLink(tenantId: UUID, stateHash: String, now: Instant): MailLink?
    /** false = ya se había usado. */
    suspend fun enterLink(tenantId: UUID, link: MailLink, secret: ByteArray): Boolean
    /** Suma un intento a la conexión de [memberId] y la devuelve con su clave. */
    suspend fun tryLink(tenantId: UUID, id: UUID, memberId: UUID, now: Instant): Pair<MailLink, ByteArray?>?
    suspend fun deleteLink(tenantId: UUID, id: UUID)
}

/** [refresh] null = sigue valiendo la anterior. */
class MicrosoftToken(val access: String, val expiresAt: Instant, val refresh: String?)
class MicrosoftGrant(val token: MicrosoftToken, val address: String, val name: String?)

/** Microsoft: entrar, renovar la clave, enviar y leer. Todo falla con [MailFailure]. */
interface MicrosoftMail {
    /** false = el servidor no tiene registrada su aplicación en Microsoft. */
    val ready: Boolean
    fun signIn(kind: MailKind, reads: Boolean, state: String, challenge: String, hint: String?): String
    suspend fun enter(kind: MailKind, reads: Boolean, code: String, verifier: String): MicrosoftGrant
    suspend fun renew(kind: MailKind, reads: Boolean, refresh: String): MicrosoftToken
    suspend fun send(account: MailAccount, access: String, to: String, mime: ByteArray)
    suspend fun read(account: MailAccount, access: String, cursor: String?): MailInbox
}

/** Servidores SMTP e IMAP con usuario y contraseña. Todo falla con [MailFailure]. */
interface PasswordMail {
    /** Entra y sale, sin enviar nada. */
    suspend fun check(account: MailAccount, password: String)
    suspend fun send(account: MailAccount, password: String, to: String, mime: ByteArray)
    suspend fun read(account: MailAccount, password: String, cursor: String?): MailInbox
}

fun interface LetterWriter {
    fun write(from: String, name: String?, to: String, subject: String, text: String): ByteArray
}
