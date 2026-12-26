package org.stuvvion.cx.notifications.application

import java.util.UUID
import org.stuvvion.cx.mail.api.ConnectedMail
import org.stuvvion.cx.mail.api.MailOutcome

/** El correo de invitaciones y avisos de un espacio. */
interface Mailer {
    /** false = el espacio no tiene correo propio y el servidor tampoco tiene uno común. */
    suspend fun ready(tenantId: UUID): Boolean
    /** Falla si no se pudo enviar. */
    suspend fun send(tenantId: UUID, to: String, subject: String, text: String)
}

/** El correo del servidor, el mismo para todos los espacios que no conectaron el suyo. */
interface SharedMailer {
    val enabled: Boolean
    suspend fun send(to: String, subject: String, text: String)
}

class OwnMailException(reason: String) : Exception(reason)

/** Si el espacio tiene cuenta principal, todo sale por ella. Cuando falla no se recurre al correo común: gastaría una cuota que es de todos y escondería el fallo. El evento se reintenta. */
class WorkspaceMailer(private val own: ConnectedMail, private val shared: SharedMailer, private val write: (from: String, name: String?, to: String, subject: String, text: String) -> ByteArray) : Mailer {
    override suspend fun ready(tenantId: UUID) = shared.enabled || own.main(tenantId) != null

    override suspend fun send(tenantId: UUID, to: String, subject: String, text: String) {
        val account = own.main(tenantId) ?: return shared.send(to, subject, text)
        (own.send(tenantId, account.address, to, write(account.address, account.name, to, subject, text)) as? MailOutcome.Refused)?.let { throw OwnMailException(it.reason) }
    }
}
