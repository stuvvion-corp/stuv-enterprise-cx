package org.stuvvion.cx.growth.application

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.growth.domain.Campaign
import org.stuvvion.cx.growth.domain.CampaignChannel
import org.stuvvion.cx.growth.domain.CampaignStatus
import org.stuvvion.cx.growth.domain.money
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class CampaignPlan(val name: String, val channel: CampaignChannel, val startsOn: LocalDate?, val endsOn: LocalDate?, val budget: BigDecimal)

/** Campañas de adquisición: de dónde vienen los leads y qué producen. La marcación y las colas llegan con el Contact Center. */
class CampaignService(private val campaigns: CampaignRepository, private val institutions: Institutions, private val locks: Locks, private val gate: AccessGate, private val journal: GrowthJournal) : LockTarget {
    suspend fun all(caller: Caller): List<CampaignView> = gate.allow(caller, Permission.GROWTH_READ) { actor -> campaigns.all(caller.tenantId, institutions.scope(caller, actor)) }

    /** El código no cambia: es la referencia para atribuir leads. */
    suspend fun create(caller: Caller, code: String, institutionId: UUID?, plan: CampaignPlan): Campaign = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val normalized = code.trim().uppercase()
        if (!CODE.matches(normalized)) throw InvalidInputException("El código admite de 2 a 30 letras, números, guion o guion bajo.")
        val campaign = Campaign(UUID.randomUUID(), institutionId, normalized, "", plan.channel, CampaignStatus.DRAFT, null, null, BigDecimal.ZERO, 1).with(plan)
        campaigns.insert(caller.tenantId, campaign)
        journal.record(caller, actor, "campaign.created", "campaign", campaign.id, null, snapshot(campaign), "Se creó la campaña")
        campaign
    }

    suspend fun update(caller: Caller, id: UUID, plan: CampaignPlan, version: Long): Campaign = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (before.status == CampaignStatus.FINISHED) throw ConflictException("La campaña ya terminó.")
        save(caller, actor, before, before.with(plan).copy(version = version), "campaign.updated", "Se editó la campaña")
    }

    suspend fun changeStatus(caller: Caller, id: UUID, status: CampaignStatus, version: Long): Campaign = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (!before.status.canBecome(status)) throw ConflictException("La campaña no puede pasar a ese estado desde el actual.")
        save(caller, actor, before, before.copy(status = status, version = version), "campaign.status_changed", "Pasó de ${before.status} a $status")
    }

    private suspend fun save(caller: Caller, actor: Actor, before: Campaign, after: Campaign, action: String, text: String): Campaign {
        locks.requireFree(caller, actor, lockType, before.id)
        if (!campaigns.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, action, "campaign", after.id, snapshot(before), snapshot(after), text)
        return after.copy(version = after.version + 1)
    }

    override val lockKind get() = LockKind.CAMPAIGN
    override val lockType get() = "campaign"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.CAMPAIGNS_MANAGE)
        return visible(caller, actor, lockId(id)).let { Lockable(it.id.toString(), it.name) }
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID) =
        campaigns.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa campaña.")

    private fun Campaign.with(plan: CampaignPlan): Campaign {
        if (plan.startsOn != null && plan.endsOn != null && plan.endsOn < plan.startsOn) throw InvalidInputException("La fecha de fin es anterior a la de inicio.")
        return copy(name = requiredText(plan.name, "Nombre"), channel = plan.channel, startsOn = plan.startsOn, endsOn = plan.endsOn, budget = money(plan.budget, "Presupuesto"))
    }

    private fun snapshot(c: Campaign) = mapOf(
        "code" to c.code, "name" to c.name, "channel" to c.channel.name, "status" to c.status.name, "institutionId" to c.institutionId,
        "startsOn" to c.startsOn?.toString(), "endsOn" to c.endsOn?.toString(), "budget" to c.budget.toPlainString(),
    )

    private companion object { val CODE = Regex("[A-Z0-9_-]{2,30}") }
}
