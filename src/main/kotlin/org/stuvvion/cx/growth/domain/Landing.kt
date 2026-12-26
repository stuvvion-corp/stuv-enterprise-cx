package org.stuvvion.cx.growth.domain

import java.net.IDN
import java.net.URI
import java.text.Normalizer
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

enum class PageStatus {
    DRAFT, PUBLISHED, ARCHIVED;

    fun canBecome(next: PageStatus) = when (this) {
        DRAFT -> next == PUBLISHED || next == ARCHIVED
        PUBLISHED -> next == DRAFT || next == ARCHIVED
        ARCHIVED -> false
    }
}

/** Lo que se escribe de una página. [consentChannels] = canales que ofrece aceptar; [indexable] = puede aparecer en buscadores. */
data class PageContent(
    val title: String, val body: String, val button: String, val thanks: String, val seoTitle: String?, val seoDescription: String?, val indexable: Boolean,
    val askCompany: Boolean, val askInterest: Boolean, val consentChannels: Set<ContactChannel>, val policyUrl: String,
) {
    fun checked() = copy(
        title = requiredText(title, "Título"), body = paragraphs(body), button = requiredText(button, "Botón", 40), thanks = requiredText(thanks, "Mensaje de gracias", 300),
        seoTitle = optionalText(seoTitle, "Título para buscadores", 70), seoDescription = optionalText(seoDescription, "Descripción para buscadores", 160), policyUrl = webAddress(policyUrl),
    )
}

/** Página pública con formulario. [slug] es su dirección y no cambia: los enlaces ya repartidos dependen de ella. [domainId] = dominio propio donde se publica. */
data class LandingPage(val id: UUID, val institutionId: UUID?, val campaignId: UUID?, val slug: String, val status: PageStatus, val content: PageContent, val version: Long, val domainId: UUID? = null)

/** Imagen de una página. [alt] la describe para quien no la ve y para los buscadores. */
data class PageImage(val id: UUID, val alt: String)

/** Dominio de la empresa donde se publican sus páginas. [proof] es el texto que demuestra que es suyo. [homePageId] se ve al entrar sin más dirección. */
data class LandingDomain(val id: UUID, val institutionId: UUID?, val host: String, val proof: String, val homePageId: UUID?, val verifiedAt: Instant?, val version: Long) {
    /** Nombre del registro TXT donde se escribe [proof]. */
    val proofName get() = "_stuvcx.$host"
}

/** "https://Creditos.Andino.ec/" → "creditos.andino.ec". */
fun hostName(value: String): String {
    val name = value.trim().removePrefix("https://").removePrefix("http://").trimEnd('/', '.')
    val host = runCatching { IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES).lowercase() }.getOrNull()
    if (host == null || host.length > 253 || !HOST.matches(host)) throw InvalidInputException("Dominio: escribe solo su nombre, por ejemplo creditos.miempresa.com.")
    return host
}
private val HOST = Regex("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]")

/** "Crédito de Navidad" → "credito-de-navidad-k3f9x2". [suffix] la hace única sin revelar si otra empresa usa el mismo nombre. */
fun slugOf(name: String, suffix: String): String {
    val base = Normalizer.normalize(name.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).trim('-')
    return if (base.isEmpty()) suffix else "$base-$suffix"
}

private fun paragraphs(value: String): String {
    val text = value.replace("\r\n", "\n").trim()
    if (text.isEmpty() || text.length > 4000 || text.any { it.isISOControl() && it != '\n' }) throw InvalidInputException("Texto: escribe entre 1 y 4000 caracteres.")
    return text
}

/** Solo https: el enlace se publica tal cual en una página abierta. */
private fun webAddress(value: String): String {
    val uri = runCatching { URI(value.trim()) }.getOrNull()
    if (uri == null || uri.scheme != "https" || uri.host.isNullOrEmpty() || uri.userInfo != null || value.length > 300) {
        throw InvalidInputException("Política de privacidad: escribe su dirección completa, que empiece por https://.")
    }
    return uri.toASCIIString()
}
