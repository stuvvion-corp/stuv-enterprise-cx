package org.stuvvion.cx.mail.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.optionalText

/** MICROSOFT = cuenta de una organización en Microsoft 365. OUTLOOK = cuenta personal (outlook.com, hotmail.com, live.com). SMTP = cualquier otro proveedor, con usuario y contraseña. */
enum class MailKind { MICROSOFT, OUTLOOK, SMTP }

data class MailServer(val host: String, val port: Int) {
    fun checked(ports: Set<Int>, insecure: Boolean): MailServer {
        val name = host.trim().lowercase()
        if (!HOST.matches(name)) throw InvalidInputException("Escribe el servidor sin https:// ni barras, como smtp.ejemplo.com.")
        // Solo puertos de correo cifrado: CX no sirve para tantear otros servicios.
        if (!insecure && port !in ports) throw InvalidInputException("El puerto de ${name.take(80)} debe ser ${ports.joinToString(" o ")}.")
        return MailServer(name, port)
    }

    companion object {
        val OUT = setOf(465, 587, 2525)
        val IN = setOf(993)
        private val HOST = Regex("[a-z0-9]([a-z0-9.-]{0,250}[a-z0-9])?")
    }
}

/** Una cuenta por SMTP. [username] null = la dirección. [imap] null = solo envía. */
data class SmtpPlan(val address: String, val name: String?, val username: String?, val smtp: MailServer, val imap: MailServer?) {
    fun checked(insecure: Boolean) = SmtpPlan(
        normalizedEmail(address), optionalText(name, "Nombre", 80), optionalText(username, "Usuario", 254)?.takeIf { !it.equals(address.trim(), ignoreCase = true) },
        smtp.checked(MailServer.OUT, insecure), imap?.checked(MailServer.IN, insecure),
    )
}

/**
 * [institutionId] null = de todo el espacio; no cambia después. [main] = por ella salen las invitaciones y los avisos al equipo.
 * [expired] = Microsoft ya no acepta la clave guardada y hay que volver a entrar. [problem] y [failingSince]: por qué y desde cuándo falla.
 */
data class MailAccount(
    val id: UUID, val kind: MailKind, val address: String, val name: String?, val institutionId: UUID?, val username: String?, val smtp: MailServer?, val imap: MailServer?, val reads: Boolean, val main: Boolean,
    val expired: Boolean = false, val problem: String? = null, val failingSince: Instant? = null, val lastOkAt: Instant? = null, val createdBy: String, val version: Long = 1,
) {
    val login: String get() = username ?: address
}

/** Conexión con Microsoft a medias. [address], [name] y [codeHash] solo existen cuando la persona ya entró. */
data class MailLink(
    val id: UUID, val memberId: UUID, val kind: MailKind, val institutionId: UUID?, val reads: Boolean, val main: Boolean, val accountId: UUID?, val verifier: String, val expiresAt: Instant,
    val address: String? = null, val name: String? = null, val codeHash: String? = null, val attempts: Int = 0,
)
