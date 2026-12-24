package org.stuvvion.cx.notifications.application

import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.INVITATION_EVENT

interface Mailer {
    /** false si no hay correo configurado. */
    val enabled: Boolean
    suspend fun send(to: String, subject: String, text: String)
}

/**
 * Envía el correo de invitación. Sale del outbox: si el servidor de correo falla se reintenta, y acaba en los eventos fallidos.
 * Entrega al menos una vez: un corte justo después de enviar puede repetir el correo.
 */
class InvitationNotifier(private val directory: Directory, private val mailer: Mailer, private val appUrl: String) : EventConsumer {
    override val name = "invitation-mail"
    override val types = setOf(INVITATION_EVENT)

    override suspend fun handle(event: DomainEvent) {
        if (!mailer.enabled) return
        val invitee = directory.pendingInvitation(event.tenantId, event.entityId) ?: return
        val where = if (appUrl.isBlank()) "STUV Enterprise CX" else appUrl
        mailer.send(
            invitee.email,
            "Te invitaron a STUV Enterprise CX",
            "Hola ${invitee.displayName}:\n\n${event.actorEmail} te invitó a su espacio de trabajo.\n\n" +
                "Entra en $where con tu cuenta STUVVION usando este correo verificado. Si todavía no tienes cuenta, créala primero.\n\n" +
                "Si no esperabas esta invitación, ignora este mensaje.",
        )
    }
}
