package org.stuvvion.cx.growth.application

import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException

enum class JourneyKind { ENTRY, CONTACTED, QUALIFIED, CONVERTED, DISCARDED, ACTIVITY, OPPORTUNITY, WON, LOST, SALE, SALE_CANCELLED }

/** Un paso del recorrido. [title] y [detail] son datos (la campaña, el asunto, el producto); qué pasó lo dice [kind]. [id] = de qué registro sale. */
data class JourneyStep(val at: Instant, val kind: JourneyKind, val id: UUID, val title: String?, val detail: String?, val amount: BigDecimal?)
/** [customerId] null = todavía no es cliente. [total] = ventas vigentes. */
data class Journey(val customerId: UUID?, val leadIds: List<UUID>, val steps: List<JourneyStep>, val total: BigDecimal)

enum class FunnelStage { ENTERED, CONTACTED, QUALIFIED, CONVERTED, BOUGHT }
/** [count] = cuántos llegaron a este paso o más allá. [medianHours] = lo que tardó la mitad desde que entró; null si nadie llegó o no quedó registrado cuándo. */
data class FunnelStep(val stage: FunnelStage, val count: Long, val medianHours: BigDecimal?)

enum class AttributionBy { SOURCE, CAMPAIGN, PAGE, UTM_SOURCE, UTM_MEDIUM, UTM_CAMPAIGN }
/** A qué entrada se le reconoce una venta cuando la persona llegó varias veces. */
enum class AttributionModel { FIRST, LAST, LINEAR }
/** [key] null = ventas de clientes que no entraron por ningún lead, o leads sin ese dato. [sales] puede tener decimales: LINEAR reparte. [budget] solo en campañas, y es el total de la campaña. */
data class AttributionRow(val key: String?, val name: String?, val leads: Long, val converted: Long, val sales: BigDecimal, val revenue: BigDecimal, val budget: BigDecimal?)

interface JourneyRepository {
    /** El lead y las demás entradas de la misma persona; con cliente, todas las suyas. */
    suspend fun leadsOf(tenantId: UUID, leadId: UUID): List<UUID>
    suspend fun leadsOf(tenantId: UUID, customers: Set<UUID>): List<UUID>
    suspend fun steps(tenantId: UUID, leads: List<UUID>, customers: Set<UUID>): List<JourneyStep>
    suspend fun funnel(tenantId: UUID, scope: InstitutionScope, since: Instant?, campaignId: UUID?): List<FunnelStep>
    suspend fun attribution(tenantId: UUID, scope: InstitutionScope, by: AttributionBy, model: AttributionModel, since: Instant?): List<AttributionRow>
}

/** Por dónde llegó cada persona, qué pasó después y qué ventas trajo cada entrada. */
class JourneyService(private val journeys: JourneyRepository, private val leads: LeadRepository, private val customers: Customers, private val institutions: Institutions, private val gate: AccessGate, private val clock: Clock) {
    suspend fun ofLead(caller: Caller, id: UUID): Journey = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        val lead = leads.find(caller.tenantId, id)?.lead?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese lead.")
        val customer = (lead.customerId ?: lead.duplicateOf?.let { leads.find(caller.tenantId, it)?.lead?.customerId })?.let { customers.find(caller.tenantId, it) }
        if (customer != null) ofFamily(caller, customer.id) else journey(caller, null, journeys.leadsOf(caller.tenantId, lead.duplicateOf ?: id), emptySet())
    }

    suspend fun ofCustomer(caller: Caller, id: UUID): Journey = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        val customer = customers.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese cliente.")
        ofFamily(caller, customer.id)
    }

    /** Leads que entraron en los últimos [days] días, sin contar repetidos. */
    suspend fun funnel(caller: Caller, days: Int?, campaignId: UUID?): List<FunnelStep> = gate.allow(caller, Permission.GROWTH_READ) { actor -> journeys.funnel(caller.tenantId, institutions.scope(caller, actor), since(days), campaignId) }

    /** Cuenta los leads que entraron y las ventas hechas en los últimos [days] días. */
    suspend fun attribution(caller: Caller, by: AttributionBy, model: AttributionModel, days: Int?): List<AttributionRow> =
        gate.allow(caller, Permission.GROWTH_READ) { actor -> journeys.attribution(caller.tenantId, institutions.scope(caller, actor), by, model, since(days)) }

    private suspend fun ofFamily(caller: Caller, customerId: UUID): Journey {
        val family = customers.family(caller.tenantId, customerId)
        return journey(caller, customerId, journeys.leadsOf(caller.tenantId, family), family)
    }

    private suspend fun journey(caller: Caller, customerId: UUID?, leads: List<UUID>, family: Set<UUID>): Journey {
        val steps = journeys.steps(caller.tenantId, leads, family)
        val cancelled = steps.filter { it.kind == JourneyKind.SALE_CANCELLED }.map { it.id }.toSet()
        return Journey(customerId, leads, steps, steps.filter { it.kind == JourneyKind.SALE && it.id !in cancelled }.sumOf { it.amount ?: BigDecimal.ZERO })
    }

    private fun since(days: Int?): Instant? {
        if (days != null && days !in 1..3650) throw InvalidInputException("El periodo va de 1 a 3650 días.")
        return days?.let { clock.instant() - Duration.ofDays(it.toLong()) }
    }
}
