package org.stuvvion.cx.growth.application

import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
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
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.growth.domain.slugOf
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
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
data class PageView(val page: LandingPage, val campaignName: String?, val results: PageResults)

/** Lo que ve una visita. [company] = quién recibe los datos: la institución o, si no hay, la empresa del espacio. */
data class PublicPage(val page: LandingPage, val company: String)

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
    suspend fun countVisit(tenantId: UUID, pageId: UUID, day: LocalDate)
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<PageView>
    suspend fun find(tenantId: UUID, id: UUID): LandingPage?
    suspend fun insert(tenantId: UUID, page: LandingPage, at: Instant)
    suspend fun update(tenantId: UUID, page: LandingPage): Boolean
}

/** Páginas web de captación, vistas desde el panel. */
class LandingService(
    private val pages: LandingRepository, private val campaigns: CampaignRepository, private val institutions: Institutions, private val gate: AccessGate, private val journal: GrowthJournal, private val clock: Clock,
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
        "consentChannels" to p.content.consentChannels.map { it.name }.sorted(), "policyUrl" to p.content.policyUrl, "indexable" to p.content.indexable,
    )

    private companion object {
        const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
    }
}

/** Lo que puede hacer una visita, sin sesión: ver una página publicada y dejar sus datos en ella. Nunca lee datos de nadie. */
class PublicLandingService(
    private val pages: LandingRepository, private val leads: LeadRepository, private val scoring: ScoringPolicy, private val region: RegionalPolicy, private val journal: GrowthJournal,
    private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun visit(slug: String): PublicPage? = onPage(slug) { tenant, found ->
        pages.countVisit(tenant, found.page.id, LocalDate.ofInstant(clock.instant(), ZoneId.of(region.timezone())))
        found
    }

    /** null si la página ya no está disponible. No dice si la persona ya estaba registrada. */
    suspend fun submit(slug: String, s: Submission): PublicPage? = onPage(slug) { tenant, found ->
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

    private suspend fun onPage(slug: String, action: suspend (UUID, PublicPage) -> PublicPage): PublicPage? {
        if (slug.length > 80) return null
        val tenant = pages.tenantOf(slug) ?: return null
        return tx.inTenant(tenant) { pages.published(tenant, slug)?.let { action(tenant, it) } }
    }

    /** Viene en el enlace: se recorta en vez de rechazar, para no perder a quien llega por uno mal escrito. */
    private fun tag(value: String?) = value?.filterNot { it.isISOControl() }?.trim()?.take(80)?.takeIf { it.isNotEmpty() }

    private companion object { const val ORIGIN = "página web" }
}
