package org.stuvvion.cx.growth.application

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.configuration.api.ScoringPolicy
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.growth.domain.CampaignStatus
import org.stuvvion.cx.growth.domain.LandingPage
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.LeadOrigin
import org.stuvvion.cx.growth.domain.LeadSource
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.growth.domain.PageContent
import org.stuvvion.cx.growth.domain.PageImage
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.growth.domain.slugOf
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** [visits] cuenta páginas servidas, también a robots: sirve para comparar, no como cifra exacta. */
data class PageResults(val visits: Long, val leads: Long, val converted: Long)
/** [host] = su dominio propio, si tiene. [home] = es la portada de ese dominio. */
data class PageView(val page: LandingPage, val campaignName: String?, val results: PageResults, val images: List<PageImage> = emptyList(), val host: String? = null, val home: Boolean = false)

/** Lo que ve una visita. [company] = quién recibe los datos: la institución o, si no hay, la empresa del espacio. */
data class PublicPage(val page: LandingPage, val company: String, val images: List<PageImage> = emptyList(), val host: String? = null, val home: Boolean = false)

/** Lo que un buscador puede leer de un dominio. */
data class SitemapEntry(val slug: String, val home: Boolean)

class StoredImage(val contentType: String, val content: ByteArray)

/** Un envío del formulario. [id] lo pone la página: el mismo envío repetido no crea otro lead. */
data class Submission(
    val id: UUID, val name: String, val email: String?, val phone: String?, val company: String?, val interest: String?, val channels: Set<ContactChannel>, val policyAccepted: Boolean,
    val utmSource: String?, val utmMedium: String?, val utmCampaign: String?, val correlationId: String,
)

interface LandingRepository {
    /** Se consulta sin tenant. null si la página no existe o no está publicada. */
    suspend fun tenantOf(slug: String): UUID?
    /** null también si la campaña de la página no está activa. */
    suspend fun published(tenantId: UUID, slug: String): PublicPage?
    /** Como [published], esté como esté la página. */
    suspend fun draft(tenantId: UUID, slug: String): PublicPage?
    suspend fun countVisit(tenantId: UUID, pageId: UUID, day: LocalDate)
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<PageView>
    suspend fun find(tenantId: UUID, id: UUID): LandingPage?
    suspend fun insert(tenantId: UUID, page: LandingPage, at: Instant)
    suspend fun update(tenantId: UUID, page: LandingPage): Boolean

    suspend fun images(tenantId: UUID, pageId: UUID): List<PageImage>
    suspend fun image(tenantId: UUID, pageId: UUID, id: UUID): StoredImage?
    suspend fun addImage(tenantId: UUID, pageId: UUID, image: PageImage, position: Int, content: StoredImage, at: Instant)
    /** Deja solo [images], en ese orden. */
    suspend fun arrange(tenantId: UUID, pageId: UUID, images: List<PageImage>)
}

/** Enlaces para ver una página antes de publicarla. Van firmados y caducan: quien los tenga ve la página, pero no puede enviar el formulario. */
class PreviewLinks(private val box: SecretBox, private val clock: Clock) {
    fun of(tenantId: UUID, slug: String): String {
        if (!box.ready) throw ConflictException("Para la vista previa falta la clave de cifrado del servidor (CX_TELEPHONY_KEY).")
        val until = (clock.instant() + LIFE).epochSecond
        return "$tenantId.$until.${sign(tenantId, slug, until)}"
    }

    /** De qué espacio es la página, o null si el enlace no vale. */
    fun tenantOf(slug: String, token: String): UUID? {
        val parts = token.takeIf { it.length < 200 }?.split('.')?.takeIf { it.size == 3 && box.ready } ?: return null
        val tenant = runCatching { UUID.fromString(parts[0]) }.getOrNull() ?: return null
        val until = parts[1].toLongOrNull()?.takeIf { it > clock.instant().epochSecond } ?: return null
        return tenant.takeIf { MessageDigest.isEqual(sign(tenant, slug, until).encodeToByteArray(), parts[2].encodeToByteArray()) }
    }

    private fun sign(tenantId: UUID, slug: String, until: Long) = box.sign("landing-preview:$tenantId:$slug:$until")
    private companion object { val LIFE: Duration = Duration.ofHours(1) }
}

/** Páginas web de captación, vistas desde el panel. */
class LandingService(
    private val pages: LandingRepository, private val campaigns: CampaignRepository, private val domains: DomainRepository, private val previews: PreviewLinks, private val institutions: Institutions, private val gate: AccessGate, private val journal: GrowthJournal, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<PageView> = gate.allow(caller, Permission.GROWTH_READ) { actor -> pages.all(caller.tenantId, institutions.scope(caller, actor)) }

    /** Una página de campaña pertenece a la institución de su campaña. */
    suspend fun create(caller: Caller, campaignId: UUID?, institutionId: UUID?, content: PageContent): LandingPage = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val campaign = campaignId?.let { id ->
            campaigns.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe esa campaña.")
        }
        val institution = if (campaign == null) institutionId else campaign.institutionId
        institutions.requireUsable(caller, actor, institution)
        val checked = content.checked()
        val page = LandingPage(UUID.randomUUID(), institution, campaignId, slugOf(checked.title, suffix()), PageStatus.DRAFT, checked, 1)
        pages.insert(caller.tenantId, page, clock.instant())
        journal.record(caller, actor, "landing_page.created", "landing_page", page.id, null, snapshot(page), "Se creó la página")
        page
    }

    suspend fun update(caller: Caller, id: UUID, content: PageContent, version: Long): LandingPage = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (before.status == PageStatus.ARCHIVED) throw ConflictException("La página está archivada.")
        save(caller, actor, before, before.copy(content = content.checked(), version = version), "landing_page.updated", "Se editó la página")
    }

    suspend fun changeStatus(caller: Caller, id: UUID, status: PageStatus, version: Long): LandingPage = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (!before.status.canBecome(status)) throw ConflictException("La página no puede pasar a ese estado desde el actual.")
        if (status == PageStatus.PUBLISHED && before.campaignId != null && campaigns.find(caller.tenantId, before.campaignId)?.status != CampaignStatus.ACTIVE) throw ConflictException("Activa primero su campaña.")
        val text = when (status) { PageStatus.PUBLISHED -> "Se publicó"; PageStatus.DRAFT -> "Se retiró de la web"; PageStatus.ARCHIVED -> "Se archivó" }
        save(caller, actor, before, before.copy(status = status, version = version), "landing_page.status_changed", text)
    }

    /** [domainId] null = vuelve a la dirección común. */
    suspend fun publishOn(caller: Caller, id: UUID, domainId: UUID?, version: Long): LandingPage = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        val domain = domainId?.let { d -> domains.find(caller.tenantId, d)?.takeIf { it.institutionId == before.institutionId } ?: throw InvalidInputException("No existe ese dominio en la institución de la página.") }
        if (domain != null && domain.verifiedAt == null) throw ConflictException("Comprueba primero que el dominio es de la empresa.")
        if (before.domainId != null && before.domainId != domainId) domains.leaveHome(caller.tenantId, before.domainId, id)
        save(caller, actor, before, before.copy(domainId = domainId, version = version), "landing_page.domain_changed", domain?.let { "Se publica en ${it.host}" } ?: "Volvió a la dirección común")
    }

    /** Devuelve lo que se añade a la dirección de la página para verla sin publicar. */
    suspend fun preview(caller: Caller, id: UUID): Pair<LandingPage, String> = gate.allow(caller, Permission.GROWTH_READ) { actor -> visible(caller, actor, id).let { it to previews.of(caller.tenantId, it.slug) } }

    // ---- imágenes ----
    /** La primera es la portada y la que muestran las redes al compartir el enlace. */
    suspend fun addImage(caller: Caller, id: UUID, alt: String, declaredType: String, bytes: ByteArray): List<PageImage> = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val page = editable(caller, actor, id)
        val present = pages.images(caller.tenantId, id)
        if (present.size >= MAX_IMAGES) throw ConflictException("Una página admite $MAX_IMAGES imágenes. Quita una antes.")
        if (bytes.size > MAX_IMAGE_BYTES) throw InvalidInputException("Una imagen pesa como máximo 2 MB. Redúcela: las páginas lentas pierden visitas.")
        val type = FileType.of(declaredType, bytes)
        if (!type.contentType.startsWith("image/")) throw InvalidInputException("Sube una imagen JPG, PNG, WebP o GIF.")
        val image = PageImage(UUID.randomUUID(), requiredText(alt, "Descripción de la imagen", 200))
        pages.addImage(caller.tenantId, id, image, present.size, StoredImage(type.contentType, bytes), clock.instant())
        journal.record(caller, actor, "landing_page.image_added", "landing_page", page.id, null, mapOf("imageId" to image.id, "alt" to image.alt, "bytes" to bytes.size), "Se añadió la imagen «${image.alt}»")
        present + image
    }

    /** [images] son las que quedan, en orden; las que falten se quitan. */
    suspend fun arrangeImages(caller: Caller, id: UUID, images: List<PageImage>): List<PageImage> = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val page = editable(caller, actor, id)
        val present = pages.images(caller.tenantId, id)
        if (images.map { it.id }.toSet().size != images.size || !present.map { it.id }.containsAll(images.map { it.id })) throw ConflictException("Las imágenes cambiaron mientras las ordenabas. Vuelve a cargarlas.")
        val after = images.map { it.copy(alt = requiredText(it.alt, "Descripción de la imagen", 200)) }
        pages.arrange(caller.tenantId, id, after)
        journal.record(caller, actor, "landing_page.images_arranged", "landing_page", page.id, mapOf("images" to present.map { it.alt }), mapOf("images" to after.map { it.alt }), "Se cambiaron las imágenes")
        after
    }

    suspend fun image(caller: Caller, id: UUID, imageId: UUID): StoredImage = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        pages.image(caller.tenantId, visible(caller, actor, id).id, imageId) ?: throw NotFoundException("No existe esa imagen.")
    }

    private suspend fun editable(caller: Caller, actor: Actor, id: UUID) = visible(caller, actor, id).also { if (it.status == PageStatus.ARCHIVED) throw ConflictException("La página está archivada.") }

    private suspend fun save(caller: Caller, actor: Actor, before: LandingPage, after: LandingPage, action: String, text: String): LandingPage {
        if (!pages.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, action, "landing_page", after.id, snapshot(before), snapshot(after), text)
        return after.copy(version = after.version + 1)
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID) =
        pages.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa página.")

    private fun suffix() = String(CharArray(6) { ALPHABET[random.nextInt(ALPHABET.length)] })

    /** Con el texto completo: hay que poder saber qué decía la página cuando alguien aceptó. */
    private fun snapshot(p: LandingPage) = mapOf(
        "slug" to p.slug, "status" to p.status.name, "institutionId" to p.institutionId, "campaignId" to p.campaignId, "title" to p.content.title, "body" to p.content.body,
        "consentChannels" to p.content.consentChannels.map { it.name }.sorted(), "policyUrl" to p.content.policyUrl, "indexable" to p.content.indexable, "domainId" to p.domainId,
    )

    private companion object {
        const val MAX_IMAGES = 6
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
        const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
    }
}

/** Lo que puede hacer una visita, sin sesión: ver una página publicada y dejar sus datos en ella. Nunca lee datos de nadie. */
class PublicLandingService(
    private val pages: LandingRepository, private val leads: LeadRepository, private val domains: DomainRepository, private val previews: PreviewLinks, private val scoring: ScoringPolicy, private val region: RegionalPolicy, private val journal: GrowthJournal,
    private val tx: TenantTransaction, private val clock: Clock,
) {
    /** [host] = nombre por el que entró la visita: en el dominio de una empresa solo se ven sus páginas. */
    suspend fun visit(slug: String, host: String): PublicPage? = onPage(slug, host) { tenant, found ->
        pages.countVisit(tenant, found.page.id, LocalDate.ofInstant(clock.instant(), ZoneId.of(region.timezone())))
        found
    }

    /** La página que se ve al entrar en un dominio propio sin más dirección. */
    suspend fun home(host: String): PublicPage? {
        val tenant = domains.tenantOf(host) ?: return null
        val slug = tx.inTenant(tenant) { domains.homeOf(tenant, host) } ?: return null
        return visit(slug, host)
    }

    /** Sin contar la visita y esté como esté la página. */
    suspend fun preview(slug: String, token: String): PublicPage? = previews.tenantOf(slug, token)?.let { tenant -> tx.inTenant(tenant) { pages.draft(tenant, slug) } }

    suspend fun image(slug: String, host: String, id: UUID, token: String?): StoredImage? =
        if (token != null) previews.tenantOf(slug, token)?.let { tenant -> tx.inTenant(tenant) { pages.draft(tenant, slug)?.let { pages.image(tenant, it.page.id, id) } } }
        else onPage(slug, host) { tenant, found -> pages.image(tenant, found.page.id, id) }

    /** null si [host] no es de nadie. Solo páginas publicadas que admiten buscadores. */
    suspend fun sitemap(host: String): List<SitemapEntry>? = domains.tenantOf(host)?.let { tenant -> tx.inTenant(tenant) { domains.sitemap(tenant, host) } }

    /** Para que el proxy sepa si puede pedir un certificado para ese nombre. */
    suspend fun serves(host: String): Boolean = domains.tenantOf(host.lowercase()) != null

    /** null si la página ya no está disponible. No dice si la persona ya estaba registrada. */
    suspend fun submit(slug: String, host: String, s: Submission): PublicPage? = onPage(slug, host) { tenant, found ->
        val page = found.page
        if (!s.policyAccepted) throw InvalidInputException("Para enviar tus datos, acepta la política de privacidad.")
        val email = s.email?.takeIf { it.isNotBlank() }?.let(::normalizedEmail)
        val phone = s.phone?.takeIf { it.isNotBlank() }?.let(::normalizedPhone)
        if (email == null && phone == null) throw InvalidInputException("Escribe un correo o un teléfono.")
        val channels = s.channels intersect page.content.consentChannels
        if (email == null && ContactChannel.EMAIL in channels) throw InvalidInputException("Para recibir correos, escribe tu correo.")
        if (phone == null && channels.any { it != ContactChannel.EMAIL }) throw InvalidInputException("Para recibir llamadas o mensajes, escribe tu teléfono.")
        val evidence = "Marcado en la página «${page.content.title}» (/p/${page.slug}, versión ${page.version}). Política de privacidad: ${page.content.policyUrl}"
        val lead = Lead(
            s.id, page.institutionId, requiredText(s.name, "Nombre", 160), email, phone, optionalText(s.company, "Empresa", 160).takeIf { page.content.askCompany },
            optionalText(s.interest, "Qué te interesa", 300).takeIf { page.content.askInterest }, if (page.campaignId == null) LeadSource.WEB else LeadSource.CAMPAIGN, page.campaignId, channels,
            LeadStatus.NEW, null, 0, emptyList(), null, null, clock.instant(), 1, LeadOrigin(page.id, tag(s.utmSource), tag(s.utmMedium), tag(s.utmCampaign)), evidence,
        ).scored(scoring.leadScoring())
        if (leads.insert(tenant, lead)) {
            journal.note(tenant, lead.id, ORIGIN, "Entró por la página «${page.content.title}»")
            journal.announceLead(tenant, "LeadCreated", leads.find(tenant, lead.id)!!, ORIGIN, s.correlationId, "por la página «${page.content.title}»")
        }
        found
    }

    private suspend fun <T : Any> onPage(slug: String, host: String, action: suspend (UUID, PublicPage) -> T?): T? {
        if (slug.length > 80) return null
        val tenant = pages.tenantOf(slug) ?: return null
        // En el dominio de una empresa no se enseña la página de otra: parecería suya.
        return tx.inTenant(tenant) { pages.published(tenant, slug)?.takeIf { it.host == host || domains.tenantOf(host) == null }?.let { action(tenant, it) } }
    }

    /** Viene en el enlace: se recorta en vez de rechazar, para no perder a quien llega por uno mal escrito. */
    private fun tag(value: String?) = value?.filterNot { it.isISOControl() }?.trim()?.take(80)?.takeIf { it.isNotEmpty() }

    private companion object { const val ORIGIN = "página web" }
}
