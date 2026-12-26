package org.stuvvion.cx.mail.adapter

import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.io.ByteArrayOutputStream
import java.util.Date
import java.util.Properties
import org.stuvvion.cx.mail.api.MailInbox
import org.stuvvion.cx.mail.application.LetterWriter
import org.stuvvion.cx.mail.application.MailFailure
import org.stuvvion.cx.mail.application.PasswordMail
import org.stuvvion.cx.mail.domain.MailAccount
import org.stuvvion.cx.mail.domain.MailServer
import org.stuvvion.cx.shared.adapter.MailLogin
import org.stuvvion.cx.shared.adapter.MailServerException
import org.stuvvion.cx.shared.adapter.MailServers

/** SMTP e IMAP con usuario y contraseña. */
class PasswordMailServers(private val servers: MailServers) : PasswordMail {
    override suspend fun check(account: MailAccount, password: String) = answering {
        servers.check(account.smtp!!.host, account.smtp.port, MailLogin(account.login, password))
        // Sin haber leído nada, solo dice desde dónde empezar.
        account.imap?.let { servers.read(it.host, it.port, MailLogin(account.login, password), INBOX, null) { } }
        Unit
    }

    override suspend fun send(account: MailAccount, password: String, to: String, mime: ByteArray) = servers.deliver(account.smtp!!, MailLogin(account.login, password), mime)

    override suspend fun read(account: MailAccount, password: String, cursor: String?): MailInbox = servers.fetch(account.imap!!, MailLogin(account.login, password), cursor)
}

private const val INBOX = "INBOX"
/** Un mensaje mayor se entrega sin sus adjuntos. */
private const val MAX_BYTES = 30 * 1024 * 1024

internal inline fun <T> answering(action: () -> T): T = try { action() } catch (e: MailServerException) { throw MailFailure(e.message!!, e.retry, account = e.login) }

internal suspend fun MailServers.deliver(server: MailServer, login: MailLogin, mime: ByteArray) = answering { send(server.host, server.port, login) { MimeMessage(it, mime.inputStream()) } }

internal suspend fun MailServers.fetch(server: MailServer, login: MailLogin, cursor: String?): MailInbox = answering {
    read(server.host, server.port, login, INBOX, cursor) { mail ->
        if (mail.size > MAX_BYTES) withoutFiles(mail.from?.firstOrNull() as? InternetAddress, mail.subject, mail.messageID) else mail.bytes()
    }.let { MailInbox(it.items, it.cursor) }
}

internal fun MimeMessage.bytes(): ByteArray = ByteArrayOutputStream().also(::writeTo).toByteArray()

private val LOCAL: Session = Session.getInstance(Properties())

/** Lo que se cuenta de un correo demasiado grande: que llegó y de quién, para que alguien lo abra en su buzón. */
internal fun withoutFiles(from: InternetAddress?, subject: String?, id: String?): ByteArray = object : MimeMessage(LOCAL) { override fun updateMessageID() { if (id != null) setHeader("Message-ID", id) else super.updateMessageID() } }.apply {
    from?.let(::setFrom)
    setSubject(subject, "UTF-8")
    setText("[Este correo es demasiado grande para mostrarlo aquí. Ábrelo en tu buzón.]", "UTF-8")
    saveChanges()
}.bytes()

/** Un mensaje de texto sencillo, para los avisos y las pruebas. */
object TextLetters : LetterWriter {
    override fun write(from: String, name: String?, to: String, subject: String, text: String): ByteArray = MimeMessage(LOCAL).apply {
        setFrom(InternetAddress(from, name, "UTF-8"))
        setRecipient(Message.RecipientType.TO, InternetAddress(to, true))
        setSubject(subject, "UTF-8")
        setText(text, "UTF-8")
        sentDate = Date()
        // Que nadie conteste solo: abriría un bucle entre máquinas.
        setHeader("Auto-Submitted", "auto-generated")
        saveChanges()
    }.bytes()
}
