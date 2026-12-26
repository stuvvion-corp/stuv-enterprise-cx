package org.stuvvion.cx.omnichannel.adapter

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import java.io.ByteArrayOutputStream
import java.util.Properties
import org.stuvvion.cx.mail.api.ConnectedMail
import org.stuvvion.cx.mail.api.MailOutcome
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.ChannelSite
import org.stuvvion.cx.omnichannel.application.Delivery
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.Polled
import org.stuvvion.cx.omnichannel.application.PolledAdapter
import org.stuvvion.cx.omnichannel.application.SettingField
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Un canal que escribe y lee por una cuenta conectada en la sección Correo. No guarda claves: las tiene la cuenta. */
class ConnectedMailAdapter(private val mail: ConnectedMail) : PolledAdapter {
    override val provider = "connected-mail"
    override val version = 1
    override val label = "Correo conectado en la sección Correo (Microsoft 365, Outlook u otro)"
    override val kinds = setOf(ChannelKind.EMAIL)
    override val fields = listOf(SettingField(ADDRESS, "Dirección de la cuenta conectada", true), SettingField(NAME, "Nombre que ve quien recibe, si no es el de la cuenta", false))

    override suspend fun verify(site: ChannelSite, settings: Map<String, String>) {
        mail.identity(site.tenantId, site.institutionId, settings.getValue(ADDRESS)) ?: throw InvalidInputException("${settings.getValue(ADDRESS).take(100)} no está conectada para esta institución. Conéctala primero en la sección Correo.")
    }

    override suspend fun send(message: Outgoing): Delivery {
        val account = mail.identity(message.site.tenantId, message.site.institutionId, message.settings.getValue(ADDRESS)) ?: return Delivery.Rejected("El correo del canal ya no está conectado. Conéctalo de nuevo en la sección Correo.", false)
        val id = messageId(message, account.address)
        val bytes = ByteArrayOutputStream().also { compose(LOCAL, message, id, account.address, message.settings[NAME] ?: account.name).writeTo(it) }.toByteArray()
        return when (val result = mail.send(message.site.tenantId, account.address, message.to, bytes)) {
            MailOutcome.Sent -> Delivery.Accepted(id)
            is MailOutcome.Refused -> Delivery.Rejected(result.reason, result.retry)
        }
    }

    override suspend fun poll(site: ChannelSite, settings: Map<String, String>, keys: ChannelKeys, cursor: String?): Polled {
        val account = mail.identity(site.tenantId, site.institutionId, settings.getValue(ADDRESS)) ?: throw InvalidInputException("El correo de este canal ya no está conectado. Conéctalo de nuevo en la sección Correo.")
        if (!account.reads) return Polled(emptyList(), cursor.orEmpty())
        val inbox = mail.read(site.tenantId, account.address, cursor)
        return Polled(inbox.messages.flatMap { readable(MimeMessage(LOCAL, it.inputStream()), account.address) }, inbox.cursor)
    }

    private companion object {
        const val ADDRESS = "address"; const val NAME = "fromName"
        /** Solo da formato: la conexión la hace la cuenta. */
        val LOCAL: Session = Session.getInstance(Properties())
    }
}
