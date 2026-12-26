package org.stuvvion.cx.notifications.adapter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Value
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSenderImpl
import org.springframework.stereotype.Component
import org.stuvvion.cx.notifications.application.SharedMailer

/** El correo común del servidor (Resend en producción). */
@Component
class SmtpMailer(
    @Value("\${cx.mail.host:}") host: String, @Value("\${cx.mail.port:587}") port: Int,
    @Value("\${cx.mail.username:}") username: String, @Value("\${cx.mail.password:}") password: String,
    @Value("\${cx.mail.from:}") private val from: String, @Value("\${cx.mail.starttls:true}") starttls: Boolean,
) : SharedMailer {
    override val enabled = host.isNotBlank()

    private val sender = JavaMailSenderImpl().also {
        it.host = host
        it.port = port
        it.defaultEncoding = "UTF-8"
        if (username.isNotBlank()) {
            it.username = username
            it.password = password
        }
        it.javaMailProperties.putAll(
            mapOf(
                "mail.smtp.auth" to username.isNotBlank().toString(), "mail.smtp.starttls.enable" to starttls.toString(),
                "mail.smtp.starttls.required" to starttls.toString(), "mail.smtp.ssl.checkserveridentity" to "true",
                // El envío ocurre dentro de una transacción: sin plazos retendría una conexión indefinidamente.
                "mail.smtp.connectiontimeout" to "5000", "mail.smtp.timeout" to "5000", "mail.smtp.writetimeout" to "5000",
            ),
        )
    }

    init { require(!enabled || from.isNotBlank()) { "Con CX_MAIL_HOST hay que definir CX_MAIL_FROM." } }

    override suspend fun send(to: String, subject: String, text: String) = withContext(Dispatchers.IO) {
        sender.send(SimpleMailMessage().also { it.from = from; it.setTo(to); it.subject = subject; it.text = text })
    }
}
