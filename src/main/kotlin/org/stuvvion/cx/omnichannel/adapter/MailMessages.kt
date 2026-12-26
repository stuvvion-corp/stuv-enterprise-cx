package org.stuvvion.cx.omnichannel.adapter

import jakarta.activation.DataHandler
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.internet.MimeUtility
import jakarta.mail.util.ByteArrayDataSource
import java.io.IOException
import java.util.Date
import org.stuvvion.cx.omnichannel.application.IncomingFile
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.Signal
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.shared.domain.FileType

// Lo común de los correos de una conversación, salgan por donde salgan.

internal fun messageId(message: Outgoing, from: String) = "<${message.reference}@${from.substringAfter('@')}>"

/** [id] va también en una cabecera propia: hay servidores que cambian el Message-ID al enviar, y un correo devuelto solo se reconoce por él. */
internal fun compose(session: Session, message: Outgoing, id: String, from: String, name: String?): MimeMessage {
    val mail = object : MimeMessage(session) { override fun updateMessageID() = setHeader("Message-ID", id) }
    mail.setFrom(InternetAddress(from, name, "UTF-8"))
    mail.setRecipient(Message.RecipientType.TO, InternetAddress(message.to, true))
    mail.setSubject((message.subject ?: "Mensaje de ${name ?: from}").let { if (message.replyTo != null && !it.startsWith("Re:", true)) "Re: $it" else it }, "UTF-8")
    mail.sentDate = Date()
    mail.setHeader("X-Cx-Message", id)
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

/** Lo que dice un correo recibido en [own]; nada si no se puede leer. */
internal fun readable(mail: MimeMessage, own: String): List<Signal> = try { signals(mail, own) } catch (_: MessagingException) { emptyList() } catch (_: IOException) { emptyList() }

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

private const val MAX_FILES = 20
private val MESSAGE_ID = Regex("<[^<>\\s]{1,900}>")
private val OURS = Regex("<([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})@")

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
