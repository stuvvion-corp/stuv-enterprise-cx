package org.stuvvion.cx.revenue.application

import java.math.BigDecimal
import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.revenue.domain.Adjustment
import org.stuvvion.cx.revenue.domain.BatchStatus
import org.stuvvion.cx.revenue.domain.Dispute
import org.stuvvion.cx.revenue.domain.LineKind
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.revenue.domain.positiveMoney
import org.stuvvion.cx.revenue.domain.signedMoney
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText

/** Lo que cambia el importe por decisión de una persona: ajustes y objeciones. Nada se corrige: cada decisión añade su movimiento. */
class SettlementService(
    private val billing: BillingRepository, private val ledger: LedgerRepository, private val contracts: ContractRepository, private val rating: RatingService, private val institutions: Institutions, private val approvals: ApprovalPolicy,
    private val gate: AccessGate, private val journal: RevenueJournal, private val clock: Clock,
) {
    // ---- ajustes ----
    suspend fun adjustments(caller: Caller, open: Boolean?): List<AdjustmentView> = gate.allowAny(caller, Reach.STAFF) { actor -> billing.adjustments(caller.tenantId, institutions.scope(caller, actor), open, 200) }

    /** [amount] positivo = se cobra; negativo = se descuenta. No cuenta hasta que alguien lo apruebe. */
    suspend fun propose(caller: Caller, contractId: UUID, operationId: UUID?, amount: BigDecimal, reason: String): AdjustmentView = gate.allow(caller, Permission.REVENUE_BILL) { actor ->
        val contract = contracts.find(caller.tenantId, contractId)?.takeIf { reach(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe ese contrato.")
        if (contracts.published(caller.tenantId).none { it.contractId == contractId }) throw ConflictException("El contrato todavía no tiene condiciones publicadas.")
        if (operationId != null && !ledger.belongs(caller.tenantId, operationId, contract.institutionId)) throw InvalidInputException("No existe esa operación en la institución del contrato.")
        val adjustment = Adjustment(UUID.randomUUID(), contractId, operationId, signedMoney(amount, "Monto"), requiredText(reason, "Motivo", 200), actor.memberId, actor.email, clock.instant())
        billing.insert(caller.tenantId, adjustment)
        journal.record(caller, actor, "revenue_adjustment.proposed", ADJUSTMENT, adjustment.id, null, mapOf("contract" to contract.code, "operationId" to operationId, "amount" to adjustment.amount.toPlainString(), "reason" to adjustment.reason))
        reload(caller, actor, adjustment.id)
    }

    suspend fun decide(caller: Caller, id: UUID, accept: Boolean, note: String?): AdjustmentView = gate.allow(caller, Permission.REVENUE_APPROVE) { actor ->
        ledger.lock(caller.tenantId)
        val before = billing.adjustment(caller.tenantId, id)?.takeIf { reach(caller, actor).sees(billing.institutionOf(caller.tenantId, it.contractId)) } ?: throw NotFoundException("No existe ese ajuste.")
        if (before.closedAt != null) throw ConflictException("El ajuste ya está decidido.")
        if (accept && approvals.secondPersonRequired() && before.createdBy == actor.memberId) throw ForbiddenOperationException("Otra persona tiene que aprobar el ajuste que propusiste.")
        val why = if (accept) note?.takeIf { it.isNotBlank() }?.let { requiredText(it, "Nota", 300) } else requiredText(note.orEmpty(), "Motivo", 300)
        billing.close(caller.tenantId, before.copy(accepted = accept, note = why, closedAt = clock.instant(), closedBy = actor.email))
        if (accept) {
            val terms = contracts.published(caller.tenantId).first { it.contractId == before.contractId }.versions.last()
            ledger.append(caller.tenantId, listOf(RevenueLine(UUID.randomUUID(), before.contractId, terms.number, null, before.operationId, LineKind.ADJUSTMENT, before.reason, before.amount, rating.today(), null, clock.instant(), actor.email)))
        }
        journal.record(caller, actor, if (accept) "revenue_adjustment.approved" else "revenue_adjustment.rejected", ADJUSTMENT, id, mapOf("amount" to before.amount.toPlainString(), "proposedBy" to before.createdEmail), mapOf("note" to why))
        reload(caller, actor, id)
    }

    // ---- objeciones ----
    suspend fun disputes(caller: Caller, open: Boolean?, batchId: UUID?): List<DisputeView> = gate.allowAny(caller, Reach.READERS) { actor ->
        val reach = reach(caller, actor)
        billing.disputes(caller.tenantId, reach, open, batchId, 200).map { it.shownTo(reach) }
    }

    /** La abre el banco desde su portal, o alguien del equipo por él. [amount] null = todo el cobro. */
    suspend fun dispute(caller: Caller, lineId: UUID, amount: BigDecimal?, reason: String): DisputeView = gate.allowAny(caller, setOf(Permission.REVENUE_BILL, Permission.BANK_BILLING)) { actor ->
        ledger.lock(caller.tenantId)
        val reach = reach(caller, actor)
        val line = ledger.find(caller.tenantId, lineId)?.line
        val batch = line?.batchId?.let { billing.find(caller.tenantId, it) }?.batch
        if (line == null || !reach.sees(billing.institutionOf(caller.tenantId, line.contractId)) || (!reach.staff && (batch == null || batch.status !in OPEN_TO_DISPUTE))) throw NotFoundException("No existe ese cobro.")
        if (batch == null || batch.status !in OPEN_TO_DISPUTE) throw ConflictException("Solo se objeta lo que ya está en un lote aprobado. Antes, quítalo del lote.")
        if (line.amount.signum() < 0) throw InvalidInputException("Un descuento no se objeta: propón un ajuste.")
        if (billing.disputes(caller.tenantId, reach, true, batch.id, Int.MAX_VALUE).any { it.dispute.lineId == lineId }) throw ConflictException("Ese cobro ya tiene una objeción abierta.")
        val left = line.amount + ledger.credited(caller.tenantId, lineId)
        if (left.signum() <= 0) throw ConflictException("Ese cobro ya se reconoció entero.")
        val value = amount?.let { positiveMoney(it, "Monto objetado") } ?: left
        if (value > left) throw InvalidInputException("Se puede objetar hasta ${left.toPlainString()}.")
        val dispute = Dispute(UUID.randomUUID(), lineId, value, requiredText(reason, "Motivo", 300), !reach.staff, actor.email, clock.instant())
        billing.insert(caller.tenantId, dispute)
        journal.record(caller, actor, "revenue_dispute.opened", DISPUTE, dispute.id, null, mapOf("lineId" to lineId, "amount" to value.toPlainString(), "reason" to dispute.reason))
        val view = billing.disputes(caller.tenantId, reach, true, batch.id, Int.MAX_VALUE).first { it.dispute.id == dispute.id }
        journal.publish(
            caller.tenantId, "RevenueDisputeOpened", dispute.id, billing.institutionOf(caller.tenantId, line.contractId), null, actor.email, caller.correlationId,
            mapOf("reference" to view.reference, "concept" to line.concept, "amount" to value.toPlainString(), "reason" to dispute.reason, "batch" to batch.number),
        )
        view.shownTo(reach)
    }

    /** [credited] es lo que se reconoce, de cero a todo lo objetado. Si el lote no está facturado se descuenta en él; si ya lo está, en el siguiente. */
    suspend fun resolve(caller: Caller, id: UUID, credited: BigDecimal, note: String): DisputeView = gate.allow(caller, Permission.REVENUE_APPROVE) { actor ->
        ledger.lock(caller.tenantId)
        val before = billing.dispute(caller.tenantId, id) ?: throw notFound()
        val line = ledger.find(caller.tenantId, before.lineId)!!.line
        if (!reach(caller, actor).sees(billing.institutionOf(caller.tenantId, line.contractId))) throw notFound()
        if (before.closedAt != null) throw ConflictException("La objeción ya está resuelta.")
        val value = if (credited.signum() == 0) BigDecimal.ZERO.setScale(2) else positiveMoney(credited, "Monto reconocido")
        if (value > before.amount) throw InvalidInputException("Se reconoce como mucho lo objetado: ${before.amount.toPlainString()}.")
        val why = requiredText(note, "Respuesta", 300)
        billing.close(caller.tenantId, before.copy(credited = value, note = why, closedAt = clock.instant(), closedBy = actor.email))
        if (value.signum() > 0) {
            val batch = billing.find(caller.tenantId, line.batchId!!)!!.batch
            ledger.append(
                caller.tenantId,
                listOf(RevenueLine(
                    UUID.randomUUID(), line.contractId, line.contractVersion, line.ruleKey, line.operationId, LineKind.CREDIT, line.concept, value.negate(), rating.today(), null, clock.instant(), actor.email,
                    batch.id.takeIf { batch.status == BatchStatus.APPROVED }, line.id,
                )),
            )
            // Cambió el total: quien iba a facturarlo tiene que volver a mirarlo.
            if (batch.status == BatchStatus.APPROVED) billing.update(caller.tenantId, batch)
        }
        journal.record(caller, actor, "revenue_dispute.resolved", DISPUTE, id, mapOf("amount" to before.amount.toPlainString(), "reason" to before.reason), mapOf("credited" to value.toPlainString(), "note" to why))
        billing.disputes(caller.tenantId, Reach.of(actor, institutions.scope(caller, actor)), false, line.batchId, Int.MAX_VALUE).first { it.dispute.id == id }
    }

    // ---- interno ----
    private suspend fun reload(caller: Caller, actor: Actor, id: UUID) = billing.adjustments(caller.tenantId, institutions.scope(caller, actor), null, Int.MAX_VALUE).first { it.adjustment.id == id }
    private suspend fun reach(caller: Caller, actor: Actor) = Reach.of(actor, institutions.scope(caller, actor))

    private companion object {
        const val ADJUSTMENT = "revenue_adjustment"
        const val DISPUTE = "revenue_dispute"
        val OPEN_TO_DISPUTE = setOf(BatchStatus.APPROVED, BatchStatus.INVOICED, BatchStatus.PAID)
        fun notFound() = NotFoundException("No existe esa objeción.")
        /** Al banco no se le dice quién del equipo respondió. */
        fun DisputeView.shownTo(reach: Reach) = if (reach.staff) this else copy(dispute = dispute.copy(openedBy = "", closedBy = null))
    }
}
