package org.stuvvion.cx.contactcenter.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.Campaign
import org.stuvvion.cx.contactcenter.domain.CampaignContact
import org.stuvvion.cx.contactcenter.domain.CampaignStatus
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.Interaction
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.contactcenter.domain.linesToDial
import org.stuvvion.cx.contactcenter.domain.mayCall
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.telecom.api.CallDesk
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.api.DialRequest
import org.stuvvion.cx.telecom.api.IncomingCall
import org.stuvvion.cx.telecom.api.Telephony

data class DialTarget(val customerId: UUID, val phone: String)

/** Decide si a un contacto de la base se le puede llamar ahora y a qué número. */
class ContactPicker(private val desk: DeskRepository, private val customers: Customers) {
    /** null = ya no se le puede llamar, y queda excluido con el motivo. */
    suspend fun target(tenantId: UUID, campaign: Campaign, contact: CampaignContact): DialTarget? {
        // La base se cargó antes: el consentimiento y los teléfonos que valen son los de ahora.
        val reach = customers.reach(tenantId, contact.customerId, campaign.plan.purpose)!!
        val excluded = when {
            reach.customer.id != contact.customerId && desk.lockContact(tenantId, campaign.id, reach.customer.id) != null -> "Su ficha se unió a otra que ya está en la base"
            reach.phones.isEmpty() -> "Ya no tiene teléfono"
            !mayCall(campaign.plan.purpose, reach.consent) -> "No autoriza llamadas para esta finalidad"
            else -> return DialTarget(reach.customer.id, reach.phones[contact.attempts % reach.phones.size])
        }
        desk.update(tenantId, contact.copy(status = ContactStatus.EXCLUDED, callback = false, agentId = null, note = excluded))
        return null
    }
}

/** Une lo que pasa en la central con el reparto: llamadas que entran, que contestan y que terminan, y el marcador automático. */
class CallDeskService(
    private val desk: DeskRepository, private val campaigns: ContactCampaignRepository, private val picker: ContactPicker, private val customers: Customers, private val region: RegionalPolicy,
    private val institutions: Institutions, private val telephony: Telephony, private val team: Teamwork, private val clock: Clock,
) : CallDesk {
    override suspend fun institutionOf(tenantId: UUID, campaignId: UUID): UUID? = campaigns.find(tenantId, campaignId)?.institutionId

    override suspend fun lineLost(tenantId: UUID, memberId: UUID) { team.part(tenantId, memberId, clock.instant()) }

    override suspend fun whyNotInbound(tenantId: UUID, campaignId: UUID): String? = when (campaigns.find(tenantId, campaignId)?.plan?.direction) {
        null -> "No existe esa campaña."
        Direction.OUTBOUND -> "Un número solo se conecta a una campaña de entrada."
        Direction.INBOUND -> null
    }

    override suspend fun arrived(tenantId: UUID, call: IncomingCall): UUID? {
        val now = clock.instant()
        val campaign = campaigns.find(tenantId, call.campaignId)?.takeIf { it.status == CampaignStatus.ACTIVE && it.plan.direction == Direction.INBOUND && it.plan.opensOn(local(now)) } ?: return null
        val interaction = Interaction(
            UUID.randomUUID(), campaign.institutionId, campaign.id, campaign.plan.queueId, Direction.INBOUND, null, null, call.phone ?: HIDDEN, InteractionStatus.WAITING, null, now, queued = true, node = call.node,
        )
        desk.insert(tenantId, interaction)
        return interaction.id
    }

    override suspend fun answered(tenantId: UUID, interactionId: UUID) { attend(tenantId, interactionId) }

    /** Le da la llamada ya contestada a quien lleva más tiempo disponible. false = no hay nadie. */
    private suspend fun attend(tenantId: UUID, interactionId: UUID): Boolean {
        val seen = desk.find(tenantId, interactionId)?.interaction?.takeIf { it.status == InteractionStatus.DIALING } ?: return true
        val campaign = campaigns.find(tenantId, seen.campaignId)!!
        val now = clock.instant()
        val candidates = reachable(tenantId, campaign, now).filterValues { it == seen.node }.keys.toList()
        // Quien está bloqueado se salta: si varias llamadas contestan a la vez, no hacen cola por la misma persona. Solo se espera si no queda nadie más.
        val agent = desk.lockFirstFree(tenantId, candidates) ?: candidates.firstNotNullOfOrNull { id -> desk.lockAgent(tenantId, id, now).takeIf { it.state == AgentState.AVAILABLE } } ?: return false
        val work = desk.lock(tenantId, interactionId)!!
        if (work.status != InteractionStatus.DIALING) return true
        desk.update(tenantId, work.copy(status = InteractionStatus.ACTIVE, agentId = agent.memberId, startedAt = now))
        desk.saveState(tenantId, agent.become(AgentState.ON_CALL, null, now), SYSTEM)
        telephony.connect(tenantId, interactionId, agent.memberId, campaign.plan.recorded)
        return true
    }

    override suspend fun ended(tenantId: UUID, interactionId: UUID, outcome: CallOutcome, spoke: Boolean) {
        val seen = desk.find(tenantId, interactionId)?.interaction ?: return
        val now = clock.instant()
        val agent = seen.agentId?.let { desk.lockAgent(tenantId, it, now) }
        if (agent != null) team.freeHelper(tenantId, agent.memberId, now)
        val work = desk.lock(tenantId, interactionId)!!
        // Cambió de manos entre las dos lecturas: la central repite el aviso.
        check(work.agentId == seen.agentId) { "interaction changed hands" }
        when (work.status) {
            InteractionStatus.DIALING -> {
                val abandoned = spoke && outcome != CallOutcome.MACHINE
                val status = if (abandoned) InteractionStatus.ABANDONED else InteractionStatus.CANCELLED
                desk.update(tenantId, work.copy(status = status, closedAt = now, endReason = if (abandoned) "Contestó y no había nadie disponible" else outcome.reason()))
                work.contactId?.let { desk.lockContact(tenantId, it) }?.let { desk.update(tenantId, afterDialing(tenantId, it, outcome, now)) }
            }
            InteractionStatus.WAITING -> desk.update(tenantId, work.copy(status = InteractionStatus.ABANDONED, closedAt = now, endReason = HUNG_UP))
            InteractionStatus.OFFERED -> {
                desk.update(tenantId, work.copy(status = InteractionStatus.ABANDONED, closedAt = now, endReason = HUNG_UP))
                if (agent?.state == AgentState.RINGING) desk.saveState(tenantId, agent.become(AgentState.AVAILABLE, null, now), SYSTEM)
            }
            InteractionStatus.ACTIVE -> {
                desk.update(tenantId, work.copy(status = InteractionStatus.WRAP_UP, endedAt = now))
                if (agent?.state == AgentState.ON_CALL) desk.saveState(tenantId, agent.become(AgentState.WRAP_UP, null, now), SYSTEM)
            }
            InteractionStatus.WRAP_UP, InteractionStatus.CLOSED, InteractionStatus.ABANDONED, InteractionStatus.CANCELLED -> Unit
        }
    }

    private suspend fun afterDialing(tenantId: UUID, contact: CampaignContact, outcome: CallOutcome, now: Instant): CampaignContact {
        val campaign = campaigns.find(tenantId, contact.campaignId)!!.plan
        // Si falló la telefonía, a la persona no se la llegó a llamar: no gasta intento.
        if (outcome == CallOutcome.NO_LINES) return contact.copy(status = ContactStatus.PENDING, attempts = contact.attempts - 1, nextAttemptAt = now + LINES_BACK)
        val onlyPhone = outcome == CallOutcome.INVALID_NUMBER && customers.reach(tenantId, contact.customerId, campaign.purpose)!!.phones.size == 1
        return contact.after(if (onlyPhone) DispositionResult.WRONG_NUMBER else DispositionResult.NOT_REACHED, campaign.retryMinutes, campaign.maxAttempts, now, null)
    }

    // ---- marcador ----
    override suspend fun unattended(tenantId: UUID): List<UUID> = telephony.unattended(tenantId).map { it.interactionId }

    override suspend fun retry(tenantId: UUID, interactionId: UUID) {
        val call = telephony.unattended(tenantId).find { it.interactionId == interactionId } ?: return
        if (!attend(tenantId, interactionId) && call.answeredAt < clock.instant() - PATIENCE) telephony.hangup(tenantId, interactionId)
    }

    override suspend fun pace(tenantId: UUID) {
        if (!desk.lockDialer(tenantId)) return
        val now = clock.instant()
        val local = local(now)
        val taken = mutableSetOf<UUID>()
        for (campaign in campaigns.dialers(tenantId)) {
            if (!campaign.plan.opensOn(local)) continue
            val free = reachable(tenantId, campaign, now).filterKeys { it !in taken }
            if (free.isEmpty()) continue
            val inFlight = desk.dialing(tenantId, campaign.id)
            var launched = 0
            val wanted = campaign.plan.linesToDial(free.size, inFlight, desk.dialStats(tenantId, campaign.id, now - RECENT), if (campaign.plan.hourlyLimit == null) 0 else desk.dialedSince(tenantId, campaign.id, now - RECENT))
            while (launched < wanted && launch(tenantId, campaign, free.entries.elementAt(launched % free.size).toPair(), now)) launched++
            // Una persona cuenta para una sola campaña: la que de verdad le está buscando cliente.
            if (launched + inFlight > 0) taken += free.keys
        }
    }

    /** false = no queda a quién llamar o no hay por dónde. */
    private suspend fun launch(tenantId: UUID, campaign: Campaign, near: Pair<UUID, String>, now: Instant): Boolean {
        repeat(MAX_DISCARDS) {
            val contact = desk.nextContact(tenantId, campaign.id, now) ?: return false
            val target = picker.target(tenantId, campaign, contact) ?: return@repeat
            val id = UUID.randomUUID()
            val node = telephony.dial(tenantId, DialRequest(id, campaign.id, target.phone, campaign.plan.recorded, near.first, null, campaign.plan.detectMachines)) ?: return false
            desk.update(tenantId, contact.copy(status = ContactStatus.TAKEN, attempts = contact.attempts + 1))
            desk.insert(
                tenantId,
                Interaction(id, campaign.institutionId, campaign.id, campaign.plan.queueId, Direction.OUTBOUND, contact.id, target.customerId, target.phone, InteractionStatus.DIALING, null, now, queued = false, node = node),
            )
            return true
        }
        return false
    }

    /** Disponibles de la cola con su teléfono conectado y acceso a la institución, y el nodo de cada persona. */
    private suspend fun reachable(tenantId: UUID, campaign: Campaign, now: Instant): Map<UUID, String> {
        val lines = telephony.lines(tenantId)
        if (lines.isEmpty()) return emptyMap()
        val allowed = institutions.seenBy(tenantId, campaign.institutionId)
        return desk.available(tenantId, campaign.plan.queueId, now - PRESENT).filter { it in lines && it in allowed }.associateWith { lines.getValue(it).node }
    }

    private suspend fun local(at: Instant): LocalDateTime = LocalDateTime.ofInstant(at, ZoneId.of(region.timezone()))

    private fun CallOutcome.reason() = when (this) {
        CallOutcome.BUSY -> "Ocupado"
        CallOutcome.NO_ANSWER -> "No contestó"
        CallOutcome.INVALID_NUMBER -> "El número no existe"
        CallOutcome.REJECTED -> "Rechazó la llamada"
        CallOutcome.MACHINE -> "Contestó un contestador automático"
        CallOutcome.NO_LINES -> "No se pudo llamar: falló la telefonía"
        else -> "Terminó antes de contestar"
    }

    private companion object {
        const val SYSTEM = "sistema"
        const val HIDDEN = "Número oculto"
        const val HUNG_UP = "Colgó antes de que le atendieran"
        const val MAX_DISCARDS = 20
        /** Cuánto espera quien contestó una llamada automática antes de colgarle. */
        val PATIENCE: Duration = Duration.ofSeconds(2)
        /** Solo cuenta quien dio señal hace un momento: a quien cerró el escritorio no se le puede dar una llamada ya contestada. */
        val PRESENT: Duration = Duration.ofSeconds(15)
        val RECENT: Duration = Duration.ofHours(1)
        val LINES_BACK: Duration = Duration.ofMinutes(2)
    }
}
