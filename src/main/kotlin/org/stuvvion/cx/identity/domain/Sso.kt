package org.stuvvion.cx.identity.domain

import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/**
 * [domains]: correos que puede afirmar este proveedor; sin ese límite, quien lo administra podría entrar como cualquier persona del espacio.
 * [required]: quien tiene un correo de esos dominios ya no puede entrar de otra forma. [trustSecondStep]: si el proveedor dice que pidió un segundo paso, CX no lo repite.
 */
data class SsoPlan(val issuer: String = "", val clientId: String = "", val domains: Set<String> = emptySet(), val required: Boolean = false, val trustSecondStep: Boolean = false) {
    fun checked(insecure: Boolean): SsoPlan {
        val address = runCatching { URI(issuer.trim()) }.getOrNull()
        if (address?.host == null || address.userInfo != null || address.query != null || address.fragment != null || (address.scheme != "https" && !(insecure && address.scheme == "http"))) {
            throw InvalidInputException("La dirección del proveedor debe empezar por https://.")
        }
        if (domains.isEmpty() || domains.size > 50) throw InvalidInputException("Escribe de 1 a 50 dominios de correo de tu empresa.")
        val clean = domains.map { it.trim().lowercase() }.onEach { if (!DOMAIN.matches(it)) throw InvalidInputException("Hay un dominio que no es válido.") }.toSet()
        return copy(issuer = issuer.trim(), clientId = requiredText(clientId, "Identificador del cliente", 300), domains = clean)
    }

    fun covers(email: String) = email.substringAfterLast('@').lowercase() in domains

    private companion object { val DOMAIN = Regex("(?=.{3,253}$)([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}") }
}

class SsoProvider(val code: String, val plan: SsoPlan, val secret: ByteArray, val active: Boolean, val version: Long)

/** Lo que afirma el proveedor de quien acaba de entrar, ya comprobada su firma. [verified] null = no lo dice. [hosted] = dominio de la organización, que solo informa Google. */
data class CompanyIdentity(val issuer: String, val subject: String, val email: String?, val verified: Boolean?, val name: String?, val hosted: String?, val methods: Set<String>) {
    /** Google es el mismo emisor para cualquier persona del mundo: además del correo, exige la organización. */
    fun belongsTo(plan: SsoPlan) = email != null && verified != false && plan.covers(email) && (issuer.trimEnd('/') != GOOGLE || hosted?.lowercase() in plan.domains)

    /** Los valores de amr (RFC 8176) que prueban algo más que una contraseña. */
    val strong get() = methods.any { it in setOf("mfa", "otp", "hwk", "swk", "sc", "fido") }

    private companion object { const val GOOGLE = "https://accounts.google.com" }
}

/** Entrada en curso. [challenge] lo pone la aplicación: solo quien la empezó puede terminarla. */
data class SsoLogin(val tenantId: UUID, val nonce: String, val verifier: String, val challenge: String, val returnTo: String, val expiresAt: Instant, val memberId: UUID? = null, val strong: Boolean = false)

data class SsoSession(val id: UUID, val memberId: UUID, val strong: Boolean, val createdAt: Instant, val expiresAt: Instant, val revokedAt: Instant? = null) {
    fun alive(now: Instant) = revokedAt == null && expiresAt.isAfter(now)

    companion object { val LENGTH: Duration = Duration.ofHours(12) }
}
