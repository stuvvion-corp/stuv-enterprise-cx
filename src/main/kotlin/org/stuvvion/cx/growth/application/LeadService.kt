package org.stuvvion.cx.growth.application

import java.math.BigDecimal
import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.configuration.api.ScoringPolicy
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.NewCustomer
import org.stuvvion.cx.customer.api.SimilarCustomer
import org.stuvvion.cx.growth.domain.CampaignStatus
import org.stuvvion.cx.growth.domain.HistoryEntry
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.LeadSource
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** [consentChannels] = canales por los que aceptó recibir comunicaciones comerciales. */
data class LeadData(val name: String, val email: String?, val phone: String?, val company: String?, val interest: String?, val consentChannels: Set<ContactChannel>, val ownerId: UUID?)

/** [customerId] null crea un cliente nuevo. [confirmedNew] = quien convierte ya vio las fichas parecidas y ninguna es la misma persona. */
data class Conversion(val customerId: UUID?, val confirmedNew: Boolean, val opportunityName: String?, val amount: BigDecimal?, val version: Long)

class LeadService(
    private val leads: LeadRepository, private val campaigns: CampaignRepository, private val opportunities: OpportunityOpener, private val customers: Customers,
    private val scoring: ScoringPolicy, private val institutions: Institutions, private val gate: AccessGate, private val journal: GrowthJournal, private val activities: ActivityRepository, private val clock: Clock,
) {
    suspend fun page(caller: Caller, filter: LeadFilter, after: UUID?, limit: Int): List<LeadView> = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        leads.page(caller.tenantId, institutions.scope(caller, actor), filter.copy(search = filter.search?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }), after, limit.coerceIn(1, 200))
    }

    suspend fun history(caller: Caller, id: UUID): List<HistoryEntry> = gate.allow(caller, Permission.GROWTH_READ) { actor -> journal.of(caller, visible(caller, actor, id).id) }

    /** Un lead de campaña pertenece a la institución de su campaña. */
    suspend fun create(caller: Caller, source: LeadSource, campaignId: UUID?, institutionId: UUID?, data: LeadData): LeadView = gate.allow(caller, Permission.LEADS_MANAGE) { actor ->
        if ((source == LeadSource.CAMPAIGN) != (campaignId != null)) throw InvalidInputException("Elige la campaña de la que viene, o cambia el origen.")
        val campaign = campaignId?.let { id ->
            campaigns.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe esa campaña.")
        }
        if (campaign?.status == CampaignStatus.DRAFT) throw ConflictException("La campaña todavía no está activa.")
        val institution = if (campaign == null) institutionId else campaign.institutionId
        institutions.requireUsable(caller, actor, institution)
        val lead = Lead(
            UUID.randomUUID(), institution, "", null, null, null, null, source, campaignId, emptySet(), LeadStatus.NEW, null, 0, emptyList(), null, null, clock.instant(), 1,
        ).with(caller, data).scored(scoring.leadScoring())
        leads.insert(caller.tenantId, lead)
        journal.record(caller, actor, "lead.created", "lead", lead.id, null, snapshot(lead), "Entró por ${label(source)}" + (campaign?.let { " «${it.name}»" } ?: ""))
        reload(caller, lead.id).also { announce(caller, actor, "LeadCreated", it, "por ${label(source)}") }
    }

    suspend fun update(caller: Caller, id: UUID, data: LeadData, version: Long): LeadView = gate.allow(caller, Permission.LEADS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (before.status.closed) throw ConflictException("El lead ya está cerrado.")
        // Lo que aceptó al registrarse solo prueba esos canales, no los que se marquen después.
        val evidence = before.consentEvidence.takeIf { data.consentChannels == before.consentChannels }
        save(caller, actor, before, before.with(caller, data).copy(version = version, consentEvidence = evidence), "lead.updated", "Se editaron sus datos")
    }

    suspend fun changeStatus(caller: Caller, id: UUID, status: LeadStatus, reason: String?, version: Long): LeadView = gate.allow(caller, Permission.LEADS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (!before.status.canBecome(status)) throw ConflictException("El lead no puede pasar a ese estado desde el actual.")
        val discard = if (status == LeadStatus.DISCARDED) requiredText(reason.orEmpty(), "Motivo", 300) else null
        val text = when (status) {
            LeadStatus.CONTACTED -> "Se le contactó"
            LeadStatus.QUALIFIED -> "Se calificó"
            LeadStatus.DISCARDED -> "Se descartó: $discard"
            else -> "Se reabrió"
        }
        val view = save(caller, actor, before, before.copy(status = status, discardReason = discard, duplicateOf = null, version = version), "lead.status_changed", text)
        if (discard != null) closeActivities(caller, actor, id)
        if (status == LeadStatus.QUALIFIED) announce(caller, actor, "LeadQualified", view, text)
        view
    }

    /** Otras entradas que podrían ser de la misma persona. Compartir un teléfono no lo demuestra: decide quien los revisa. */
    suspend fun similarLeads(caller: Caller, id: UUID): List<LeadView> = gate.allow(caller, Permission.GROWTH_READ) { actor -> leads.similar(caller.tenantId, visible(caller, actor, id)) }

    /** Descarta el lead como repetido de [originalId]. Sus datos no se copian; su campaña cuenta como ayuda si el original se convierte. */
    suspend fun markDuplicate(caller: Caller, id: UUID, originalId: UUID, version: Long): LeadView = gate.allow(caller, Permission.LEADS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        val original = visible(caller, actor, originalId)
        if (before.status.closed) throw ConflictException("El lead ya está cerrado.")
        if (original.id == before.id || original.institutionId != before.institutionId) throw InvalidInputException("Elige otro lead de la misma institución.")
        if (original.status == LeadStatus.DISCARDED) throw ConflictException("El otro lead está descartado. Reábrelo o elige uno vigente.")
        leads.moveDuplicates(caller.tenantId, before.id, original.id)
        val after = before.copy(status = LeadStatus.DISCARDED, discardReason = "Repetido de «${original.name}»", duplicateOf = original.id, version = version)
        val view = save(caller, actor, before, after, "lead.marked_duplicate", "Se descartó: repetido de «${original.name}»")
        closeActivities(caller, actor, id)
        journal.note(caller.tenantId, original.id, actor.email, "Volvió a entrar por " + (view.campaignName?.let { "la campaña «$it»" } ?: label(before.source)))
        view
    }

    /** Clientes que podrían ser esta misma persona. Convertir pide elegir entre ellos o confirmar que es nueva. */
    suspend fun similarCustomers(caller: Caller, id: UUID): List<SimilarCustomer> = gate.allow(caller, Permission.LEADS_MANAGE) { actor ->
        val lead = visible(caller, actor, id)
        customers.similar(caller.tenantId, lead.institutionId, lead.email, lead.phone)
    }

    suspend fun convert(caller: Caller, id: UUID, conversion: Conversion): LeadView = gate.allow(caller, Permission.LEADS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (before.status != LeadStatus.QUALIFIED) throw ConflictException("Califica el lead antes de convertirlo.")
        if (conversion.opportunityName != null && Permission.SALES_MANAGE !in actor.permissions) throw ForbiddenOperationException("No puedes abrir oportunidades. Convierte el lead sin oportunidad.")
        val evidence = before.consentEvidence ?: "Aceptado al registrarse como lead por ${label(before.source)}"
        val customer = if (conversion.customerId == null) {
            if (!conversion.confirmedNew && customers.similar(caller.tenantId, before.institutionId, before.email, before.phone).isNotEmpty()) {
                throw ConflictException("Ya hay clientes parecidos. Elige uno o confirma que es una persona nueva.")
            }
            val kind = if (before.company != null && before.company.equals(before.name, ignoreCase = true)) CustomerKind.COMPANY else CustomerKind.PERSON
            customers.register(caller, actor, NewCustomer(before.institutionId, kind, before.name, before.email, before.phone, before.consentChannels, before.createdAt, evidence))
        } else {
            val found = customers.find(caller.tenantId, conversion.customerId)?.takeIf { it.institutionId == before.institutionId } ?: throw InvalidInputException("No existe ese cliente en la misma institución.")
            customers.recordConsents(caller, actor, found.id, before.consentChannels, before.createdAt, evidence)
            found
        }
        val after = before.copy(status = LeadStatus.CONVERTED, customerId = customer.id, version = conversion.version)
        val view = save(caller, actor, before, after, "lead.converted", "Se convirtió en cliente")
        announce(caller, actor, "LeadConverted", view, "por ${label(before.source)}" + (view.campaignName?.let { " «$it»" } ?: ""))
        conversion.opportunityName?.let { opportunities.open(caller, actor, customer, it, conversion.amount ?: BigDecimal.ZERO, null, null, before.ownerId, view.lead) }
        view
    }

    /** Lo pendiente con un lead descartado ya no se hará: si no, seguiría en la agenda y como atrasado. */
    private suspend fun closeActivities(caller: Caller, actor: Actor, leadId: UUID) {
        activities.closeOfLead(caller.tenantId, leadId, "No se hizo: el lead se descartó", clock.instant()).forEach { journal.note(caller.tenantId, it, actor.email, "Se cerró: el lead se descartó") }
    }

    private suspend fun save(caller: Caller, actor: Actor, before: Lead, after: Lead, action: String, text: String): LeadView {
        val scored = after.scored(scoring.leadScoring())
        if (!leads.update(caller.tenantId, scored)) throw staleVersion()
        journal.record(caller, actor, action, "lead", after.id, snapshot(before), snapshot(scored), text)
        return reload(caller, after.id)
    }

    private suspend fun announce(caller: Caller, actor: Actor, type: String, view: LeadView, detail: String) =
        journal.announceLead(caller.tenantId, type, view, actor.email, caller.correlationId, detail)

    private suspend fun reload(caller: Caller, id: UUID) = leads.find(caller.tenantId, id)!!

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Lead =
        leads.find(caller.tenantId, id)?.lead?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese lead.")

    private suspend fun Lead.with(caller: Caller, data: LeadData): Lead {
        val mail = data.email?.takeIf { it.isNotBlank() }?.let(::normalizedEmail)
        val number = data.phone?.takeIf { it.isNotBlank() }?.let(::normalizedPhone)
        if (mail == null && number == null) throw InvalidInputException("Escribe un correo o un teléfono.")
        if (mail == null && ContactChannel.EMAIL in data.consentChannels) throw InvalidInputException("Aceptó recibir correos, pero falta su correo.")
        if (number == null && data.consentChannels.any { it != ContactChannel.EMAIL }) throw InvalidInputException("Aceptó llamadas o mensajes, pero falta su teléfono.")
        if (data.ownerId != null && data.ownerId != ownerId) institutions.requireAssignable(caller.tenantId, data.ownerId, institutionId)
        return copy(
            name = requiredText(data.name, "Nombre", 160), email = mail, phone = number, company = optionalText(data.company, "Empresa", 160),
            interest = optionalText(data.interest, "Interés", 300), consentChannels = data.consentChannels, ownerId = data.ownerId,
        )
    }

    private fun label(source: LeadSource) = when (source) {
        LeadSource.CAMPAIGN -> "la campaña"
        LeadSource.WEB -> "la web"
        LeadSource.REFERRAL -> "un referido"
        LeadSource.CALL -> "una llamada"
        LeadSource.EVENT -> "un evento"
        LeadSource.OTHER -> "otro medio"
    }

    /** Sin correo ni teléfono: la auditoría no es una copia de los datos de contacto. */
    private fun snapshot(l: Lead) = mapOf(
        "name" to l.name, "source" to l.source.name, "campaignId" to l.campaignId, "status" to l.status.name, "score" to l.score, "ownerId" to l.ownerId,
        "customerId" to l.customerId, "discardReason" to l.discardReason, "duplicateOf" to l.duplicateOf, "institutionId" to l.institutionId,
    )
}
