package org.stuvvion.cx.growth.application

import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.growth.domain.Activity
import org.stuvvion.cx.growth.domain.ActivityType
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.growth.domain.OpportunityStatus
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText

/** Sobre qué trata la actividad: exactamente uno de los tres. */
data class ActivitySubject(val leadId: UUID?, val opportunityId: UUID?, val customerId: UUID?)

class ActivityService(
    private val activities: ActivityRepository, private val leads: LeadRepository, private val sales: SalesRepository, private val customers: Customers,
    private val institutions: Institutions, private val gate: AccessGate, private val journal: GrowthJournal, private val clock: Clock,
) {
    /** Primero las abiertas, por fecha. [mine] limita a las de quien consulta. */
    suspend fun page(caller: Caller, mine: Boolean, leadId: UUID?, customerId: UUID?, open: Boolean?, after: UUID?, limit: Int): List<ActivityView> = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        val filter = ActivityFilter(actor.memberId.takeIf { mine }, leadId, customerId?.let { customers.family(caller.tenantId, it) }, open)
        activities.page(caller.tenantId, institutions.scope(caller, actor), filter, after, limit.coerceIn(1, 200))
    }

    /** [ownerId] null = quien la crea. */
    suspend fun create(caller: Caller, subject: ActivitySubject, type: ActivityType, text: String, dueOn: LocalDate?, ownerId: UUID?): ActivityView = gate.allow(caller, Permission.SALES_MANAGE) { actor ->
        if (listOfNotNull(subject.leadId, subject.opportunityId, subject.customerId).size != 1) throw InvalidInputException("Indica un lead, una oportunidad o un cliente.")
        val scope = institutions.scope(caller, actor)
        val lead = subject.leadId?.let { id -> leads.find(caller.tenantId, id)?.lead?.takeIf { scope.sees(it.institutionId) } ?: throw InvalidInputException("No existe ese lead.") }
        val opportunity = subject.opportunityId?.let { id -> sales.opportunity(caller.tenantId, id)?.opportunity?.takeIf { scope.sees(it.institutionId) } ?: throw InvalidInputException("No existe esa oportunidad.") }
        val customer = subject.customerId?.let { id -> customers.find(caller.tenantId, id)?.takeIf { scope.sees(it.institutionId) } ?: throw InvalidInputException("No existe ese cliente.") }
        val institutionId = if (lead != null) lead.institutionId else if (opportunity != null) opportunity.institutionId else customer?.institutionId
        if (ownerId != null && ownerId != actor.memberId) institutions.requireAssignable(caller.tenantId, ownerId, institutionId)
        val activity = Activity(
            UUID.randomUUID(), institutionId, lead?.id, opportunity?.id, opportunity?.customerId ?: customer?.id, type, requiredText(text, "Asunto", 200),
            dueOn, ownerId ?: actor.memberId, null, clock.instant(), null,
        )
        activities.insert(caller.tenantId, activity)
        journal.record(caller, actor, "activity.created", "activity", activity.id, null, snapshot(activity), "Se programó")
        activities.find(caller.tenantId, activity.id)!!
    }

    suspend fun complete(caller: Caller, id: UUID, outcome: String): ActivityView = gate.allow(caller, Permission.SALES_MANAGE) { actor ->
        val before = activities.find(caller.tenantId, id)?.activity?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa actividad.")
        val result = requiredText(outcome, "Resultado", 500)
        if (!activities.complete(caller.tenantId, id, result, clock.instant())) throw ConflictException("La actividad ya estaba completada.")
        journal.record(caller, actor, "activity.completed", "activity", id, null, mapOf("outcome" to result), "Se completó: $result")
        before.customerId?.let { journal.publish(caller, actor, "ActivityCompleted", id, before.institutionId, it, "${before.subject}. Resultado: $result") }
        activities.find(caller.tenantId, id)!!
    }

    private fun snapshot(a: Activity) = mapOf(
        "type" to a.type.name, "subject" to a.subject, "dueOn" to a.dueOn?.toString(), "ownerId" to a.ownerId, "leadId" to a.leadId, "opportunityId" to a.opportunityId, "customerId" to a.customerId,
    )
}

class SummaryService(
    private val repository: SummaryRepository, private val region: RegionalPolicy, private val institutions: Institutions, private val gate: AccessGate, private val clock: Clock,
) {
    /** [days] null = desde siempre. */
    suspend fun summary(caller: Caller, days: Int?): Summary = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        if (days != null && days !in 1..3650) throw InvalidInputException("El periodo va de 1 a 3650 días.")
        val scope = institutions.scope(caller, actor)
        val since = days?.let { clock.instant() - Duration.ofDays(it.toLong()) }
        val leads = repository.leads(caller.tenantId, scope, since)
        val total = leads.values.sum()
        val closed = repository.closed(caller.tenantId, scope, since)
        val (sales, revenue) = repository.sales(caller.tenantId, scope, since)
        val today = LocalDate.ofInstant(clock.instant(), ZoneId.of(region.timezone()))
        Summary(
            leads, if (total == 0L) null else ((leads[LeadStatus.CONVERTED] ?: 0) * 100 / total).toInt(), repository.pipeline(caller.tenantId, scope),
            closed[OpportunityStatus.WON] ?: 0, closed[OpportunityStatus.LOST] ?: 0, sales, revenue, repository.overdue(caller.tenantId, scope, today),
        )
    }
}
