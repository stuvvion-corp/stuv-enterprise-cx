package org.stuvvion.cx.omnichannel.adapter

import jakarta.activation.DataHandler
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Authenticator
import jakarta.mail.Folder
import jakarta.mail.FolderNotFoundException
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.UIDFolder
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.internet.MimeUtility
import jakarta.mail.util.ByteArrayDataSource
import java.io.IOException
import java.net.InetAddress
import java.util.Date
import java.util.Properties
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.Delivery
import org.stuvvion.cx.omnichannel.application.IncomingFile
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.Polled
import org.stuvvion.cx.omnichannel.application.PolledAdapter
import org.stuvvion.cx.omnichannel.application.SecretField
import org.stuvvion.cx.omnichannel.application.SettingField
import org.stuvvion.cx.omnichannel.application.Signal
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.shared.adapter.internal
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail

/** Un buzón de correo de atención: envía por SMTP y lee por IMAP, siempre cifrado. [insecure] permite lo contrario y servidores internos: solo para desarrollo y pruebas. */
class MailboxAdapter(private val insecure: Boolean) : PolledAdapter {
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

    private fun session(settings: Map<String, String>, keys: ChannelKeys, protocol: String, host: String, extra: Map<String, String>): Session {
        if (!insecure && InetAddress.getAllByName(host).any { it.internal() }) throw InvalidInputException("El servidor de correo no puede estar en una dirección interna.")
        val properties = Properties().apply {
            put("mail.$protocol.ssl.checkserveridentity", "true")
            for (limit in listOf("connectiontimeout", "timeout", "writetimeout")) put("mail.$protocol.$limit", "15000")
            putAll(extra)
        }
        return Session.getInstance(properties, object : Authenticator() { override fun getPasswordAuthentication() = PasswordAuthentication(settings.user(), keys.require(PASSWORD)) })
    }

    // ---- salida ----
    override suspend fun send(message: Outgoing): Delivery = withContext(Dispatchers.IO) {
        val settings = message.settings
        val port = settings.getValue(SMTP_PORT).toInt()
        val protocol = if (port == 465) "smtps" else "smtp"
        val id = "<${message.reference}@${settings.getValue(FROM).substringAfter('@')}>"
        try {
            val session = session(settings, message.keys, protocol, settings.getValue(SMTP), mapOf("mail.$protocol.auth" to "true", "mail.smtp.starttls.enable" to (!insecure).toString(), "mail.smtp.starttls.required" to (!insecure).toString()))
            val mail = compose(session, message, id)
            session.getTransport(protocol).use { it.connect(settings.getValue(SMTP), port, settings.user(), message.keys.require(PASSWORD)); it.sendMessage(mail, mail.allRecipients) }
            Delivery.Accepted(id)
        } catch (_: AuthenticationFailedException) {
            Delivery.Rejected("El servidor de correo no acepta el usuario o la contraseña del canal", false)
        } catch (e: MessagingException) {
            // 5xx = no lo aceptará nunca; 4xx o sin conexión = puede funcionar más tarde.
            val answer = generateSequence<Throwable>(e) { (it as? MessagingException)?.nextException ?: it.cause.takeIf { c -> c !== it } }.take(5).mapNotNull { ANSWER.find(it.message.orEmpty())?.value }.firstOrNull()
            Delivery.Rejected(answer?.let { "El servidor de correo respondió: ${it.replace(Regex("\\s+"), " ").trim().take(200)}" } ?: if (e.cause is SSLException) "El certificado del servidor de correo no es de confianza o no admite conexiones cifradas" else "No se pudo conectar con el servidor de correo", answer?.startsWith('5') != true)
        }
    }

    private fun compose(session: Session, message: Outgoing, id: String): MimeMessage {
        val mail = object : MimeMessage(session) { override fun updateMessageID() = setHeader("Message-ID", id) }
        mail.setFrom(InternetAddress(message.settings.getValue(FROM), message.settings[NAME], "UTF-8"))
        mail.setRecipient(Message.RecipientType.TO, InternetAddress(message.to, true))
        mail.setSubject((message.subject ?: "Mensaje de ${message.settings[NAME] ?: message.settings.getValue(FROM)}").let { if (message.replyTo != null && !it.startsWith("Re:", true)) "Re: $it" else it }, "UTF-8")
        mail.sentDate = Date()
        message.replyTo?.takeIf { MESSAGE_ID.matches(it) }?.let { mail.setHeader("In-Reply-To", it); mail.setHeader("References", it) }
        // Baja con un clic (RFC 8058): los servicios de correo la exigen a quien envía a muchos.
        message.unsubscribe?.let { mail.setHeader("List-Unsubscribe", "<$it>"); mail.setHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click"); mail.setHeader("Precedence", "bulk") }
        val text = MimeBodyPart().apply { setText(message.text, "UTF-8") }
        val body = message.html?.let { html -> MimeBodyPart().apply { setContent(MimeMultipart("alternative").apply { addBodyPart(text); addBodyPart(MimeBodyPart().apply { setContent(html, "text/html; charset=UTF-8") }) }) } } ?: text
        mail.setContent(MimeMultipart("mixed").apply {
            addBodyPart(body)
            for (file in message.files) addBodyPart(MimeBodyPart().apply { dataHandler = DataHandler(ByteArrayDataSource(file.bytes, file.contentType)); fileName = MimeUtility.encodeText(file.name, "UTF-8", null); disposition = Part.ATTACHMENT })
        })
        mail.saveChanges()
        return mail
    }

    // ---- entrada ----
    override suspend fun poll(settings: Map<String, String>, keys: ChannelKeys, cursor: String?): Polled = withContext(Dispatchers.IO) {
        val host = settings[IMAP] ?: return@withContext Polled(emptyList(), cursor.orEmpty())
        val protocol = if (insecure) "imap" else "imaps"
        try {
            session(settings, keys, protocol, host, mapOf("mail.$protocol.partialfetch" to "true")).getStore(protocol).use { store ->
                store.connect(host, settings[IMAP_PORT]?.toInt() ?: 993, settings.user(), keys.require(PASSWORD))
                store.getFolder(settings[FOLDER] ?: "INBOX").use { folder ->
                    folder.open(Folder.READ_ONLY)
                    read(folder, cursor, settings.getValue(FROM))
                }
            }
        } catch (_: AuthenticationFailedException) { throw InvalidInputException("El buzón rechazó el usuario o la contraseña.") } catch (_: FolderNotFoundException) { throw InvalidInputException("El buzón no tiene la carpeta indicada.") } catch (e: MessagingException) {
            throw InvalidInputException("No se pudo leer el buzón (${(e.cause ?: e).javaClass.simpleName}).")
        }
    }

    /** cursor = «validez:último»: el servidor cambia la validez cuando renumera la carpeta, y entonces se empieza otra vez desde ahora. */
    private fun read(folder: Folder, cursor: String?, own: String): Polled {
        val numbers = folder as UIDFolder
        val last = cursor?.takeIf { it.substringBefore(':') == numbers.uidValidity.toString() }?.substringAfter(':')?.toLongOrNull()
        if (last == null) return Polled(emptyList(), "${numbers.uidValidity}:${if (folder.messageCount == 0) 0 else numbers.getUID(folder.getMessage(folder.messageCount))}")
        // Pedir de «último + 1» en adelante devuelve siempre al menos el más reciente, aunque ya se haya leído.
        val fresh = numbers.getMessagesByUID(last + 1, UIDFolder.LASTUID).filterNotNull().filter { numbers.getUID(it) > last }.sortedBy { numbers.getUID(it) }.take(BATCH)
        val signals = fresh.flatMap { try { signals(it as MimeMessage, own) } catch (_: MessagingException) { emptyList() } catch (_: IOException) { emptyList() } }
        return Polled(signals, "${numbers.uidValidity}:${fresh.lastOrNull()?.let(numbers::getUID) ?: last}")
    }

    private fun signals(mail: MimeMessage, own: String): List<Signal> {
        val from = mail.from?.firstOrNull() as? InternetAddress ?: return emptyList()
        if (from.address.equals(own, ignoreCase = true)) return emptyList()
        if (mail.isMimeType("multipart/report") || from.address.substringBefore('@').lowercase() in setOf("mailer-daemon", "postmaster")) return listOfNotNull(bounce(mail))
        // Respuestas automáticas y boletines: contestarlas abriría un bucle entre máquinas.
        if (mail.getHeader("Auto-Submitted")?.any { !it.trim().startsWith("no", true) } == true || mail.getHeader("Precedence")?.any { it.trim().lowercase() in setOf("bulk", "list", "junk", "auto_reply") } == true || mail.getHeader("List-Id") != null) return emptyList()
        val parts = Parts().also { collect(mail, it, 0) }
        val body = parts.text ?: parts.html?.let(::plainText)
        return listOf(Signal.Incoming(from.address, from.personal, withoutQuote(body.orEmpty()), mail.subject, mail.messageID ?: "uid-${mail.sentDate?.time}-${from.address}", parts.files))
    }

    private class Parts(var text: String? = null, var html: String? = null, val files: MutableList<IncomingFile> = ArrayList())

    private fun collect(part: Part, into: Parts, depth: Int) {
        if (depth > 6) return
        val content = if (part.isMimeType("multipart/*")) part.content as? Multipart else null
        if (content != null) return repeat(content.count) { collect(content.getBodyPart(it), into, depth + 1) }
        val name = part.fileName?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) }
        val attached = Part.ATTACHMENT.equals(part.disposition, ignoreCase = true)
        when {
            name == null && !attached && part.isMimeType("text/plain") && into.text == null -> into.text = part.content.toString()
            name == null && !attached && part.isMimeType("text/html") && into.html == null -> into.html = part.content.toString()
            // Las imágenes de la firma no son archivos que alguien envíe.
            name != null && (attached || !part.isMimeType("image/*")) && into.files.size < MAX_FILES -> into.files += IncomingFile(name, part.contentType.substringBefore(';').trim().lowercase(), part.inputStream.use { it.readNBytes(FileType.MAX_BYTES + 1) })
        }
    }

    /** Un correo devuelto trae, en algún sitio, el identificador del que enviamos. Los avisos de «se está retrasando» no cuentan. */
    private fun bounce(mail: MimeMessage): Signal? {
        val text = mail.inputStream.use { it.readNBytes(200_000) }.decodeToString()
        if (Regex("(?im)^Action:\\s*(delayed|relayed|delivered|expanded)").containsMatchIn(text)) return null
        val reference = OURS.find(mail.getHeader("In-Reply-To")?.firstOrNull().orEmpty() + "\n" + text)?.groupValues?.get(1) ?: return null
        val reason = Regex("(?im)^Diagnostic-Code:\\s*(?:smtp;\\s*)?(.+)$").find(text)?.groupValues?.get(1)?.trim()
        return Signal.StatusChanged(reference, MessageStatus.FAILED, "El correo fue devuelto" + reason?.let { ": ${it.take(200)}" }.orEmpty())
    }

    private companion object {
        const val FROM = "from"; const val NAME = "fromName"; const val USER = "username"; const val SMTP = "smtpHost"; const val SMTP_PORT = "smtpPort"; const val IMAP = "imapHost"; const val IMAP_PORT = "imapPort"; const val FOLDER = "folder"
        const val PASSWORD = "password"
        const val BATCH = 25
        const val MAX_FILES = 20
        val HOST = Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,250}[A-Za-z0-9])?")
        val ANSWER = Regex("\\b[45][0-9]{2}[ -].+", RegexOption.DOT_MATCHES_ALL)
        val MESSAGE_ID = Regex("<[^<>\\s]{1,900}>")
        val OURS = Regex("<([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})@")
    }
}

/** El texto de un correo que solo viene en HTML. No interpreta nada: quita las etiquetas. */
internal fun plainText(html: String): String = html.replace(Regex("(?is)<(style|script|head)\\b.*?</\\1>"), "").replace(Regex("(?i)<br\\s*/?>|</(p|div|tr|li|h[1-6])>"), "\n").replace(Regex("<[^>]*>"), "")
    .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace(Regex("&([aeiouAEIOU])acute;")) { "áéíóúÁÉÍÓÚ"["aeiouAEIOU".indexOf(it.groupValues[1])].toString() }
    .replace("&ntilde;", "ñ").replace("&Ntilde;", "Ñ").replace("&iquest;", "¿").replace("&iexcl;", "¡").replace(Regex("&#(\\d{1,6});")) { m -> m.groupValues[1].toInt().takeIf(Character::isValidCodePoint)?.let(Character::toString).orEmpty() }.replace("&amp;", "&")
    .lines().joinToString("\n") { it.replace(Regex("[ \\t\\u00A0]+"), " ").trim() }.replace(Regex("\n{3,}"), "\n\n").trim()

/** Quita del final lo citado de mensajes anteriores: ya está en la conversación. Si lo que sigue a la cita no está citado, se deja todo. */
internal fun withoutQuote(text: String): String {
    val lines = text.replace("\r\n", "\n").trim().lines()
    val start = lines.indexOfFirst { QUOTE.containsMatchIn(it) }
    if (start > 0) { val rest = lines.drop(start + 1).dropWhile { it.isBlank() }; if (rest.isNotEmpty() && rest.all { it.isBlank() || it.startsWith(">") }) return lines.take(start).joinToString("\n").trim() }
    return lines.dropLastWhile { it.isBlank() || it.startsWith(">") }.ifEmpty { lines }.joinToString("\n").trim()
}
private val QUOTE = Regex("(?i)^\\s*(El .{5,200} escribió:|On .{5,200} wrote:)\\s*$")
