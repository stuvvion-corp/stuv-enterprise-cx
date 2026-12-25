package org.stuvvion.cx.growth.application

import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.customer.api.CustomerRef
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.growth.api.SaleRef
import org.stuvvion.cx.growth.api.Sales
import org.stuvvion.cx.growth.domain.HistoryEntry
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.Opportunity
import org.stuvvion.cx.growth.domain.OpportunityStatus
import org.stuvvion.cx.growth.domain.Sale
import org.stuvvion.cx.growth.domain.SaleStatus
import org.stuvvion.cx.growth.domain.Stage
import org.stuvvion.cx.growth.domain.money
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class SaleData(val product: String, val amount: BigDecimal, val externalReference: String?)

/** Abre oportunidades dentro de una transacción ya autorizada. */
fun interface OpportunityOpener {
    suspend fun open(caller: Caller, actor: Actor, customer: CustomerRef, name: String, amount: BigDecimal, expectedClose: LocalDate?, stageId: UUID?, ownerId: UUID?, lead: Lead?): UUID
}

class SalesService(
    private val sales: SalesRepository, private val customers: Customers, private val institutions: Institutions,
    private val gate: AccessGate, private val journal: GrowthJournal, private val clock: Clock,
) : OpportunityOpener, Sales {
    // ---- etapas ----
    suspend fun stages(caller: Caller): List<Stage> = gate.allow(caller, Permission.GROWTH_READ) { sales.stages(caller.tenantId) }

    /** Un embudo de partida que después se ajusta. Solo si el espacio no tiene ninguna etapa. */
    suspend fun createSuggestedStages(caller: Caller): List<Stage> = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        sales.lockStages(caller.tenantId)
        if (sales.stages(caller.tenantId).isNotEmpty()) throw ConflictException("Ya hay etapas de venta.")
        listOf("Contacto inicial" to 10, "Propuesta" to 40, "Negociación" to 70, "Cierre" to 90).forEachIndexed { i, (name, probability) -> insert(caller, actor, Stage(UUID.randomUUID(), name, i + 1, probability, true, 1)) }
        sales.stages(caller.tenantId)
    }

    suspend fun createStage(caller: Caller, name: String, position: Int, probability: Int): Stage = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        insert(caller, actor, stage(Stage(UUID.randomUUID(), name, position, probability, true, 1)))
    }

    suspend fun updateStage(caller: Caller, id: UUID, name: String, position: Int, probability: Int, active: Boolean, version: Long): Stage = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        sales.lockStages(caller.tenantId)
        val before = sales.stages(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa etapa.")
        val after = stage(Stage(id, name, position, probability, active, version))
        if (before.active && !active && sales.openInStage(caller.tenantId, id) > 0) throw ConflictException("Hay oportunidades abiertas en esta etapa. Muévelas antes de desactivarla.")
        if (!sales.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "pipeline_stage.updated", "pipeline_stage", id, snapshot(before), snapshot(after), "Se editó la etapa")
        after.copy(version = version + 1)
    }

    private suspend fun insert(caller: Caller, actor: Actor, stage: Stage): Stage {
        sales.insert(caller.tenantId, stage)
        journal.record(caller, actor, "pipeline_stage.created", "pipeline_stage", stage.id, null, snapshot(stage), "Se creó la etapa")
        return stage
    }

    private fun stage(s: Stage): Stage {
        if (s.position !in 1..100) throw InvalidInputException("La posición va de 1 a 100.")
        if (s.probability !in 0..100) throw InvalidInputException("La probabilidad va de 0 a 100.")
        return s.copy(name = requiredText(s.name, "Nombre", 60))
    }

    // ---- oportunidades ----
    suspend fun opportunities(caller: Caller, status: OpportunityStatus?, stageId: UUID?, ownerId: UUID?, customerId: UUID?, after: UUID?, limit: Int): List<OpportunityView> =
        gate.allow(caller, Permission.GROWTH_READ) { actor ->
            val family = customerId?.let { customers.family(caller.tenantId, it) }
            sales.opportunities(caller.tenantId, institutions.scope(caller, actor), OpportunityFilter(status, stageId, ownerId, family), after, limit.coerceIn(1, 200))
        }

    suspend fun opportunityHistory(caller: Caller, id: UUID): List<HistoryEntry> = gate.allow(caller, Permission.GROWTH_READ) { actor -> journal.of(caller, visible(caller, actor, id).id) }

    suspend fun createOpportunity(caller: Caller, customerId: UUID, name: String, amount: BigDecimal, expectedClose: LocalDate?, stageId: UUID?, ownerId: UUID?): OpportunityView =
        gate.allow(caller, Permission.SALES_MANAGE) { actor -> reload(caller, open(caller, actor, customer(caller, actor, customerId), name, amount, expectedClose, stageId, ownerId, null)) }

    override suspend fun open(caller: Caller, actor: Actor, customer: CustomerRef, name: String, amount: BigDecimal, expectedClose: LocalDate?, stageId: UUID?, ownerId: UUID?, lead: Lead?): UUID {
        sales.lockStages(caller.tenantId)
        val active = sales.stages(caller.tenantId).filter { it.active }
        if (active.isEmpty()) throw ConflictException("Primero hay que definir las etapas de venta.")
        val stage = if (stageId == null) active.first() else active.find { it.id == stageId } ?: throw InvalidInputException("No existe esa etapa activa.")
        if (ownerId != null && ownerId != lead?.ownerId) institutions.requireAssignable(caller.tenantId, ownerId, customer.institutionId)
        val opportunity = Opportunity(
            UUID.randomUUID(), customer.institutionId, customer.id, lead?.id, lead?.campaignId, requiredText(name, "Nombre", 160), stage.id, money(amount, "Monto"),
            expectedClose, ownerId, OpportunityStatus.OPEN, null, clock.instant(), null, 1,
        )
        sales.insert(caller.tenantId, opportunity)
        journal.record(caller, actor, "opportunity.created", "opportunity", opportunity.id, null, snapshot(opportunity), "Se abrió en «${stage.name}»")
        journal.publish(caller, actor, "OpportunityOpened", opportunity.id, customer.institutionId, customer.id, opportunity.name, facts(opportunity))
        return opportunity.id
    }

    /** Edita los datos y, si [stageId] cambia, la mueve de etapa. */
    suspend fun updateOpportunity(caller: Caller, id: UUID, name: String, amount: BigDecimal, expectedClose: LocalDate?, stageId: UUID, ownerId: UUID?, version: Long): OpportunityView =
        gate.allow(caller, Permission.SALES_MANAGE) { actor ->
            sales.lockStages(caller.tenantId)
            val before = openOne(caller, actor, id)
            val stages = sales.stages(caller.tenantId)
            val stage = stages.find { it.id == stageId && it.active } ?: throw InvalidInputException("No existe esa etapa activa.")
            if (ownerId != null && ownerId != before.ownerId) institutions.requireAssignable(caller.tenantId, ownerId, before.institutionId)
            val after = before.copy(name = requiredText(name, "Nombre", 160), amount = money(amount, "Monto"), expectedClose = expectedClose, stageId = stageId, ownerId = ownerId, version = version)
            val text = if (stageId == before.stageId) "Se editaron sus datos" else "Pasó de «${stages.first { it.id == before.stageId }.name}» a «${stage.name}»"
            save(caller, actor, before, after, "opportunity.updated", text)
        }

    /** Ganar una oportunidad registra su venta en el mismo paso. */
    suspend fun win(caller: Caller, id: UUID, data: SaleData, version: Long): OpportunityView = gate.allow(caller, Permission.SALES_MANAGE) { actor ->
        val before = openOne(caller, actor, id)
        val view = save(caller, actor, before, before.copy(status = OpportunityStatus.WON, closedAt = clock.instant(), version = version), "opportunity.won", "Se ganó")
        journal.publish(caller, actor, "OpportunityWon", id, before.institutionId, before.customerId, before.name, facts(before))
        sell(caller, actor, before.institutionId, before.customerId, id, before.campaignId, data)
        view
    }

    suspend fun lose(caller: Caller, id: UUID, reason: String, version: Long): OpportunityView = gate.allow(caller, Permission.SALES_MANAGE) { actor ->
        val before = openOne(caller, actor, id)
        val why = requiredText(reason, "Motivo", 300)
        val view = save(caller, actor, before, before.copy(status = OpportunityStatus.LOST, lostReason = why, closedAt = clock.instant(), version = version), "opportunity.lost", "Se perdió: $why")
        journal.publish(caller, actor, "OpportunityLost", id, before.institutionId, before.customerId, "${before.name}. Motivo: $why", facts(before) + ("reason" to why))
        view
    }

    // ---- ventas ----
    suspend fun sales(caller: Caller, customerId: UUID?, after: UUID?, limit: Int): List<SaleView> = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        sales.sales(caller.tenantId, institutions.scope(caller, actor), customerId?.let { customers.family(caller.tenantId, it) }, after, limit.coerceIn(1, 200))
    }

    suspend fun registerSale(caller: Caller, customerId: UUID, data: SaleData): SaleView = gate.allow(caller, Permission.SALES_MANAGE) { actor ->
        val customer = customer(caller, actor, customerId)
        sales.sale(caller.tenantId, sell(caller, actor, customer.institutionId, customer.id, null, null, data))!!
    }

    /** La venta no se borra ni se corrige: se anula con su motivo y, si hace falta, se registra otra. */
    suspend fun cancelSale(caller: Caller, id: UUID, reason: String, version: Long): SaleView = gate.allow(caller, Permission.SALES_MANAGE) { actor ->
        val before = sales.sale(caller.tenantId, id)?.sale?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa venta.")
        if (before.status == SaleStatus.CANCELLED) throw ConflictException("La venta ya está anulada.")
        val why = requiredText(reason, "Motivo", 300)
        val after = before.copy(status = SaleStatus.CANCELLED, cancelReason = why, version = version)
        if (!sales.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "sale.cancelled", "sale", id, snapshot(before), snapshot(after), "Se anuló: $why")
        journal.publish(caller, actor, "SaleCancelled", id, before.institutionId, before.customerId, "${before.product}. Motivo: $why", facts(before) + ("reason" to why))
        sales.sale(caller.tenantId, id)!!
    }

    private suspend fun sell(caller: Caller, actor: Actor, institutionId: UUID?, customerId: UUID, opportunityId: UUID?, campaignId: UUID?, data: SaleData): UUID {
        val sale = Sale(
            UUID.randomUUID(), institutionId, customerId, opportunityId, campaignId, requiredText(data.product, "Producto", 160), money(data.amount, "Monto"),
            optionalText(data.externalReference, "Referencia", 60), SaleStatus.REGISTERED, null, clock.instant(), actor.email, 1,
        )
        sales.insert(caller.tenantId, sale)
        journal.record(caller, actor, "sale.registered", "sale", sale.id, null, snapshot(sale), "Se registró la venta")
        journal.publish(caller, actor, "SaleRegistered", sale.id, institutionId, customerId, "${sale.product} por USD ${sale.amount.toPlainString()}", facts(sale))
        return sale.id
    }

    // ---- para otros contextos ----
    override suspend fun find(tenantId: UUID, id: UUID): SaleRef? = sales.sale(tenantId, id)?.sale?.ref()
    override suspend fun byReference(tenantId: UUID, institutionId: UUID?, reference: String): SaleRef? = sales.saleByReference(tenantId, institutionId, reference)?.ref()
    override suspend fun between(tenantId: UUID, institutionId: UUID?, from: Instant, to: Instant, limit: Int): List<SaleRef> = sales.salesBetween(tenantId, institutionId, from, to, limit).map { it.ref() }
    private fun Sale.ref() = SaleRef(id, institutionId, customerId, externalReference, product, amount, status == SaleStatus.CANCELLED, soldAt)

    // ---- interno ----
    private suspend fun save(caller: Caller, actor: Actor, before: Opportunity, after: Opportunity, action: String, text: String): OpportunityView {
        if (!sales.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, action, "opportunity", after.id, snapshot(before), snapshot(after), text)
        return reload(caller, after.id)
    }

    private suspend fun reload(caller: Caller, id: UUID) = sales.opportunity(caller.tenantId, id)!!

    private suspend fun customer(caller: Caller, actor: Actor, id: UUID): CustomerRef =
        customers.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe ese cliente.")

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Opportunity =
        sales.opportunity(caller.tenantId, id)?.opportunity?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa oportunidad.")

    private suspend fun openOne(caller: Caller, actor: Actor, id: UUID) =
        visible(caller, actor, id).also { if (it.status != OpportunityStatus.OPEN) throw ConflictException("La oportunidad ya está cerrada.") }

    private fun facts(o: Opportunity) = mapOf("name" to o.name, "amount" to o.amount.toPlainString())
    private fun facts(s: Sale) = mapOf("product" to s.product, "amount" to s.amount.toPlainString(), "reference" to s.externalReference)

    private fun snapshot(s: Stage) = mapOf("name" to s.name, "position" to s.position, "probability" to s.probability, "active" to s.active)
    private fun snapshot(o: Opportunity) = mapOf(
        "name" to o.name, "customerId" to o.customerId, "stageId" to o.stageId, "amount" to o.amount.toPlainString(), "expectedClose" to o.expectedClose?.toString(),
        "ownerId" to o.ownerId, "status" to o.status.name, "lostReason" to o.lostReason, "campaignId" to o.campaignId,
    )
    private fun snapshot(s: Sale) = mapOf(
        "customerId" to s.customerId, "opportunityId" to s.opportunityId, "product" to s.product, "amount" to s.amount.toPlainString(),
        "externalReference" to s.externalReference, "status" to s.status.name, "cancelReason" to s.cancelReason,
    )
}
