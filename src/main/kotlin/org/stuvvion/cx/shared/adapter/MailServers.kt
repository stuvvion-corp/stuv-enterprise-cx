package org.stuvvion.cx.shared.adapter

import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Authenticator
import jakarta.mail.Folder
import jakarta.mail.FolderNotFoundException
import jakarta.mail.MessagingException
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.UIDFolder
import jakarta.mail.internet.MimeMessage
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Properties
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [token] = [secret] es un token de acceso de OAuth y no una contraseña. */
class MailLogin(val user: String, val secret: String, val token: Boolean = false)

/** [login] = no aceptó el usuario o la clave. [answer] = lo que contestó el servidor, si contestó. El mensaje se puede mostrar. */
class MailServerException(message: String, val login: Boolean, val answer: String?) : Exception(message) {
    /** 5xx = no lo aceptará nunca; 4xx o sin conexión = puede funcionar más tarde. */
    val retry get() = !login && answer?.startsWith('5') != true
}

/** [cursor] = hasta dónde se leyó. */
class Fetched<T>(val items: List<T>, val cursor: String)

/** Conversación con servidores SMTP e IMAP que escribió una persona: siempre cifrada y nunca con la red propia. [insecure] permite lo contrario: solo para desarrollo y pruebas. */
class MailServers(private val insecure: Boolean) {
    /** [compose] null = entra y sale, sin enviar nada. */
    suspend fun send(host: String, port: Int, login: MailLogin, compose: ((Session) -> MimeMessage)?) = withContext(Dispatchers.IO) {
        val protocol = if (port == 465) "smtps" else "smtp"
        answering("No se pudo conectar con el servidor de correo") {
            val session = session(protocol, host, login, mapOf("mail.$protocol.auth" to "true", "mail.smtp.starttls.enable" to (!insecure).toString(), "mail.smtp.starttls.required" to (!insecure).toString()))
            val mail = compose?.invoke(session)
            session.getTransport(protocol).use { it.connect(host, port, login.user, login.secret); if (mail != null) it.sendMessage(mail, mail.allRecipients) }
        }
    }

    suspend fun check(host: String, port: Int, login: MailLogin) = send(host, port, login, null)

    /** Lo nuevo de [folder], hasta [limit]. La primera vez ([cursor] null) empieza desde ahora. [use] se llama con la carpeta abierta: el mensaje se lee del servidor a medida que se usa. */
    suspend fun <T> read(host: String, port: Int, login: MailLogin, folder: String, cursor: String?, limit: Int = 25, use: (MimeMessage) -> T): Fetched<T> = withContext(Dispatchers.IO) {
        val protocol = if (insecure && port != 993) "imap" else "imaps"
        answering("No se pudo leer el buzón") {
            session(protocol, host, login, mapOf("mail.$protocol.partialfetch" to "true")).getStore(protocol).use { store ->
                store.connect(host, port, login.user, login.secret)
                store.getFolder(folder).use { it.open(Folder.READ_ONLY); fresh(it, cursor, limit, use) }
            }
        }
    }

    /** cursor = «validez:último»: el servidor cambia la validez cuando renumera la carpeta, y entonces se empieza otra vez desde ahora. */
    private fun <T> fresh(folder: Folder, cursor: String?, limit: Int, use: (MimeMessage) -> T): Fetched<T> {
        val numbers = folder as UIDFolder
        val last = cursor?.takeIf { it.substringBefore(':') == numbers.uidValidity.toString() }?.substringAfter(':')?.toLongOrNull()
        if (last == null) return Fetched(emptyList(), "${numbers.uidValidity}:${if (folder.messageCount == 0) 0 else numbers.getUID(folder.getMessage(folder.messageCount))}")
        // Pedir de «último + 1» en adelante devuelve siempre al menos el más reciente, aunque ya se haya leído.
        val fresh = numbers.getMessagesByUID(last + 1, UIDFolder.LASTUID).filterNotNull().filter { numbers.getUID(it) > last }.sortedBy { numbers.getUID(it) }.take(limit)
        return Fetched(fresh.map { use(it as MimeMessage) }, "${numbers.uidValidity}:${fresh.lastOrNull()?.let(numbers::getUID) ?: last}")
    }

    private fun session(protocol: String, host: String, login: MailLogin, extra: Map<String, String>): Session {
        val found = try { InetAddress.getAllByName(host) } catch (_: UnknownHostException) { throw MailServerException("No se encuentra el servidor de correo $host", false, null) }
        if (!insecure && found.any { it.internal() }) throw MailServerException("El servidor de correo no puede estar en una dirección interna.", false, null)
        val properties = Properties().apply {
            put("mail.$protocol.ssl.checkserveridentity", "true")
            for (limit in listOf("connectiontimeout", "timeout", "writetimeout")) put("mail.$protocol.$limit", "15000")
            if (login.token) put("mail.$protocol.auth.mechanisms", "XOAUTH2")
            putAll(extra)
        }
        return Session.getInstance(properties, object : Authenticator() { override fun getPasswordAuthentication() = PasswordAuthentication(login.user, login.secret) })
    }

    private fun <T> answering(otherwise: String, action: () -> T): T = try { action() } catch (_: AuthenticationFailedException) {
        throw MailServerException("El servidor de correo no acepta el usuario o la contraseña", true, null)
    } catch (_: FolderNotFoundException) { throw MailServerException("El buzón no tiene la carpeta indicada.", false, null) } catch (e: MessagingException) {
        val causes = generateSequence<Throwable>(e) { (it as? MessagingException)?.nextException ?: it.cause.takeIf { c -> c !== it } }.take(5).toList()
        val answer = causes.firstNotNullOfOrNull { ANSWER.find(it.message.orEmpty())?.value }?.replace(Regex("\\s+"), " ")?.trim()?.take(200)
        throw MailServerException(answer?.let { "El servidor de correo respondió: $it" } ?: if (causes.any { it is SSLException }) "El certificado del servidor de correo no es de confianza o no admite conexiones cifradas" else otherwise, false, answer)
    }

    private companion object { val ANSWER = Regex("\\b[45][0-9]{2}[ -].+", RegexOption.DOT_MATCHES_ALL) }
}
