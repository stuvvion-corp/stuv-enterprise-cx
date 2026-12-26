package org.stuvvion.cx.omnichannel.adapter

import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.ChannelSite
import org.stuvvion.cx.omnichannel.application.Delivery
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.Polled
import org.stuvvion.cx.omnichannel.application.PolledAdapter
import org.stuvvion.cx.omnichannel.application.SecretField
import org.stuvvion.cx.omnichannel.application.SettingField
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.shared.adapter.MailLogin
import org.stuvvion.cx.shared.adapter.MailServerException
import org.stuvvion.cx.shared.adapter.MailServers
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail

/** Un buzón de correo de atención: envía por SMTP y lee por IMAP, siempre cifrado. [insecure] permite lo contrario y servidores internos: solo para desarrollo y pruebas. */
class MailboxAdapter(insecure: Boolean) : PolledAdapter {
    private val servers = MailServers(insecure)
    override val provider = "mailbox"
    override val version = 1
    override val label = "Correo (SMTP e IMAP)"
    override val kinds = setOf(ChannelKind.EMAIL)
    override val fields = listOf(
        SettingField(FROM, "Dirección de correo", true), SettingField(NAME, "Nombre que ve quien recibe", false), SettingField(USER, "Usuario, si no es la dirección", false),
        SettingField(SMTP, "Servidor de salida (SMTP)", true), SettingField(SMTP_PORT, "Puerto de salida: 587 o 465", true), SettingField(IMAP, "Servidor de entrada (IMAP). Vacío = este canal solo envía", false),
        SettingField(IMAP_PORT, "Puerto de entrada: 993", false), SettingField(FOLDER, "Carpeta que se lee (INBOX si se deja vacía)", false),
    )
    override val secrets = listOf(SecretField(PASSWORD, "Contraseña del buzón o contraseña de aplicación", true))

    override fun check(settings: Map<String, String>) {
        super.check(settings)
        normalizedEmail(settings.getValue(FROM))
        for (key in listOf(SMTP_PORT, IMAP_PORT)) settings[key]?.let { port -> if (port.toIntOrNull() !in 1..65535) throw InvalidInputException("El puerto es un número entre 1 y 65535.") }
        for (key in listOf(SMTP, IMAP)) settings[key]?.let { if (!HOST.matches(it)) throw InvalidInputException("Escribe el servidor sin https:// ni barras, como smtp.ejemplo.com.") }
    }

    private fun Map<String, String>.user() = this[USER] ?: getValue(FROM)

    // ---- salida ----
    override suspend fun send(message: Outgoing): Delivery {
        val settings = message.settings
        val from = settings.getValue(FROM)
        val id = messageId(message, from)
        return try {
            servers.send(settings.getValue(SMTP), settings.getValue(SMTP_PORT).toInt(), login(settings, message.keys)) { compose(it, message, id, from, settings[NAME]) }
            Delivery.Accepted(id)
        } catch (e: MailServerException) { Delivery.Rejected(if (e.login) "El servidor de correo no acepta el usuario o la contraseña del canal" else e.message!!, e.retry) }
    }

    // ---- entrada ----
    override suspend fun poll(site: ChannelSite, settings: Map<String, String>, keys: ChannelKeys, cursor: String?): Polled {
        val host = settings[IMAP] ?: return Polled(emptyList(), cursor.orEmpty())
        val own = settings.getValue(FROM)
        return try {
            servers.read(host, settings[IMAP_PORT]?.toInt() ?: 993, login(settings, keys), settings[FOLDER] ?: "INBOX", cursor) { readable(it, own) }.let { Polled(it.items.flatten(), it.cursor) }
        } catch (e: MailServerException) { throw InvalidInputException(if (e.login) "El buzón rechazó el usuario o la contraseña." else e.message!!) }
    }

    private fun login(settings: Map<String, String>, keys: ChannelKeys) = MailLogin(settings.user(), keys.require(PASSWORD))

    private companion object {
        const val FROM = "from"; const val NAME = "fromName"; const val USER = "username"; const val SMTP = "smtpHost"; const val SMTP_PORT = "smtpPort"; const val IMAP = "imapHost"; const val IMAP_PORT = "imapPort"; const val FOLDER = "folder"
        const val PASSWORD = "password"
        val HOST = Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,250}[A-Za-z0-9])?")
    }
}
