package org.stuvvion.cx.revenue.application

import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.math.abs
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.revenue.domain.Batch
import org.stuvvion.cx.revenue.domain.BatchStatus
import org.stuvvion.cx.revenue.domain.Bonus
import org.stuvvion.cx.revenue.domain.ContractVersion
import org.stuvvion.cx.revenue.domain.Invoice
import org.stuvvion.cx.revenue.domain.LineKind
import org.stuvvion.cx.revenue.domain.Payment
import org.stuvvion.cx.revenue.domain.PaymentKind
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.revenue.domain.bonuses
import org.stuvvion.cx.revenue.domain.positiveMoney
import org.stuvvion.cx.revenue.domain.signedMoney
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Lotes de facturación. La factura se emite en el sistema contable; aquí se registra cuál fue y cómo se pagó. */
class BillingService(
    private val billing: BillingRepository, private val electronic: ElectronicRepository, private val ledger: LedgerRepository, private val contracts: ContractRepository, private val rating: RatingService, private val institutions: Institutions, private val approvals: ApprovalPolicy,
    private val gate: AccessGate, private val journal: RevenueJournal, private val clock: Clock,
) {
    /** El banco los ve desde que se aprueban. */
    suspend fun page(caller: Caller, contractId: UUID?, status: BatchStatus?, before: Long?, limit: Int): List<BatchView> =
        viewing(caller) { reach -> billing.page(caller.tenantId, reach, contractId, status, before, limit.coerceIn(1, 200)).map { it.shownTo(reach) } }

    suspend fun detail(caller: Caller, id: UUID): BatchDetail = viewing(caller) { reach -> detail(caller, reach, id) }

    /** Reúne lo que se puede cobrar de un contrato hasta [lastDay]. Lo que falta conciliar espera al siguiente. */
    suspend fun create(caller: Caller, contractId: UUID, lastDay: LocalDate): BatchDetail = gate.allow(caller, Permission.REVENUE_BILL) { actor ->
        ledger.lock(caller.tenantId)
        val contract = contracts.find(caller.tenantId, contractId)?.takeIf { reach(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe ese contrato.")
        if (lastDay > rating.today()) throw InvalidInputException("El último día no puede estar en el futuro.")
        if (billing.hasDraft(caller.tenantId, contractId)) throw ConflictException("El contrato ya tiene un lote sin aprobar. Termínalo o anúlalo primero.")
        val batch = Batch(UUID.randomUUID(), contractId, billing.nextNumber(caller.tenantId), lastDay, BatchStatus.DRAFT, actor.memberId, actor.email, clock.instant())
        billing.insert(caller.tenantId, batch)
        val count = ledger.claim(caller.tenantId, contractId, batch.id, lastDay)
        if (count == 0L) throw ConflictException("No hay nada por facturar hasta ese día.")
        journal.record(caller, actor, "billing_batch.created", TYPE, batch.id, null, mapOf("number" to batch.number, "contract" to contract.code, "lastDay" to lastDay.toString(), "lines" to count))
        detail(caller, reach(caller, actor), batch.id)
    }

    /** Deja para otro lote un movimiento, con los demás de su operación. */
    suspend fun exclude(caller: Caller, id: UUID, lineId: UUID, version: Long): BatchDetail = changing(caller, id, version, Permission.REVENUE_BILL, setOf(BatchStatus.DRAFT)) { actor, view ->
        val count = ledger.release(caller.tenantId, id, lineId)
        if (count == 0L) throw NotFoundException("Ese cobro no está en el lote.")
        journal.record(caller, actor, "billing_batch.line_excluded", TYPE, id, null, mapOf("lineId" to lineId, "lines" to count))
        view.batch
    }

    /** Añade las bonificaciones y lo deja listo para facturar. El banco puede verlo y objetarlo. */
    suspend fun approve(caller: Caller, id: UUID, version: Long): BatchDetail = changing(caller, id, version, Permission.REVENUE_APPROVE, setOf(BatchStatus.DRAFT)) { actor, view ->
        val batch = view.batch
        if (approvals.secondPersonRequired() && batch.createdBy == actor.memberId) throw ForbiddenOperationException("Otra persona tiene que aprobar el lote que preparaste.")
        if (view.lines == 0L) throw ConflictException("El lote está vacío.")
        val terms = terms(caller, batch)
        ledger.append(caller.tenantId, bonuses(caller, batch, terms).map { b ->
            RevenueLine(UUID.randomUUID(), batch.contractId, terms.number, b.rule.key, null, LineKind.BONUS, "${b.rule.name} (${b.operations} operaciones)", b.amount, batch.lastDay, null, clock.instant(), SYSTEM, id)
        })
        val total = billing.find(caller.tenantId, id)!!.total
        journal.record(caller, actor, "billing_batch.approved", TYPE, id, null, mapOf("total" to total.toPlainString(), "preparedBy" to batch.createdEmail))
        tell(caller, actor, "BillingBatchApproved", view, total)
        batch.copy(status = BatchStatus.APPROVED, approvedEmail = actor.email, approvedAt = clock.instant())
    }

    /** Lo cobrable vuelve al libro. Una factura registrada se anula antes. */
    suspend fun cancel(caller: Caller, id: UUID, reason: String, version: Long): BatchDetail = changing(caller, id, version, Permission.REVENUE_BILL, setOf(BatchStatus.DRAFT, BatchStatus.APPROVED)) { actor, view ->
        val why = requiredText(reason, "Motivo", 300)
        if (view.batch.status == BatchStatus.APPROVED && Permission.REVENUE_APPROVE !in actor.permissions) throw ForbiddenOperationException("Anular un lote aprobado le toca a quien aprueba.")
        requireSettled(view)
        requireNoneUnderway(caller, id)
        ledger.release(caller.tenantId, id, null)
        journal.record(caller, actor, "billing_batch.cancelled", TYPE, id, mapOf("status" to view.batch.status.name, "total" to view.total.toPlainString()), mapOf("reason" to why))
        view.batch.copy(status = BatchStatus.CANCELLED, closedReason = why, closedAt = clock.instant())
    }

    /** [total] incluye impuestos. Un lote negativo se documenta con una nota de crédito, también con total negativo. */
    suspend fun invoice(caller: Caller, id: UUID, number: String, issuedOn: LocalDate, total: BigDecimal, version: Long): BatchDetail = changing(caller, id, version, Permission.REVENUE_BILL, setOf(BatchStatus.APPROVED)) { actor, view ->
        val document = requiredText(number, "Número de factura", 60)
        requireSettled(view)
        requireNoneUnderway(caller, id)
        if (view.total.signum() == 0) throw ConflictException("El lote suma cero: no hay nada que facturar. Anúlalo y junta sus cobros con los siguientes.")
        val amount = signedMoney(total, "Total de la factura")
        if (amount.signum() != view.total.signum()) throw InvalidInputException(if (view.total.signum() < 0) "El lote es a favor del cliente: registra la nota de crédito con total negativo." else "El total de la factura tiene que ser mayor que cero.")
        if (issuedOn > rating.today()) throw InvalidInputException("La fecha de la factura no puede estar en el futuro.")
        if (issuedOn < view.batch.lastDay.minusYears(1)) throw InvalidInputException("La fecha de la factura es muy anterior al lote.")
        if (billing.invoiceTaken(caller.tenantId, document)) throw ConflictException("Ya hay un lote con esa factura.")
        val invoice = Invoice(document, issuedOn, amount, issuedOn.plusDays(terms(caller, view.batch).plan.paymentDays.toLong()), actor.email)
        journal.record(caller, actor, "billing_batch.invoiced", TYPE, id, null, mapOf("invoice" to document, "issuedOn" to issuedOn.toString(), "total" to amount.toPlainString(), "dueOn" to invoice.dueOn.toString()))
        tell(caller, actor, "BillingBatchInvoiced", view, amount, document)
        view.batch.copy(status = BatchStatus.INVOICED, invoice = invoice)
    }

    /** Se anuló en el sistema contable, o se registró mal. El lote vuelve a quedar aprobado. */
    suspend fun voidInvoice(caller: Caller, id: UUID, reason: String, version: Long): BatchDetail = changing(caller, id, version, Permission.REVENUE_BILL, setOf(BatchStatus.INVOICED)) { actor, view ->
        val why = requiredText(reason, "Motivo", 300)
        if (view.paid.signum() != 0) throw ConflictException("La factura ya tiene pagos. Anúlalos primero.")
        val invoice = view.batch.invoice!!
        journal.record(caller, actor, "billing_batch.invoice_voided", TYPE, id, mapOf("invoice" to invoice.number, "issuedOn" to invoice.issuedOn.toString(), "total" to invoice.total.toPlainString()), mapOf("reason" to why))
        view.batch.copy(status = BatchStatus.APPROVED, invoice = null)
    }

    /** El lote queda pagado cuando lo recibido y lo retenido suman el total de la factura. */
    suspend fun pay(caller: Caller, id: UUID, kind: PaymentKind, amount: BigDecimal, receivedOn: LocalDate, reference: String?, version: Long): BatchDetail =
        changing(caller, id, version, Permission.REVENUE_BILL, setOf(BatchStatus.INVOICED)) { actor, view ->
            val invoice = view.batch.invoice!!
            val value = positiveMoney(amount, "Monto")
            val left = invoice.total.abs() - view.paid
            if (value > left) throw InvalidInputException("Solo faltan ${left.toPlainString()} por pagar.")
            if (receivedOn < invoice.issuedOn || receivedOn > rating.today()) throw InvalidInputException("La fecha del pago va desde la de la factura hasta hoy.")
            val payment = Payment(UUID.randomUUID(), id, kind, value, receivedOn, optionalText(reference, "Referencia", 120), clock.instant(), actor.email)
            billing.insert(caller.tenantId, payment)
            journal.record(caller, actor, "billing_payment.recorded", TYPE, id, null, mapOf("paymentId" to payment.id, "kind" to kind.name, "amount" to value.toPlainString(), "receivedOn" to receivedOn.toString(), "reference" to payment.reference))
            if (value.compareTo(left) != 0) return@changing view.batch
            tell(caller, actor, "BillingBatchPaid", view, invoice.total, invoice.number)
            view.batch.copy(status = BatchStatus.PAID)
        }

    suspend fun voidPayment(caller: Caller, id: UUID, paymentId: UUID, reason: String, version: Long): BatchDetail = changing(caller, id, version, Permission.REVENUE_BILL, setOf(BatchStatus.INVOICED, BatchStatus.PAID)) { actor, view ->
        val payment = billing.payments(caller.tenantId, id).find { it.id == paymentId } ?: throw NotFoundException("No existe ese pago.")
        if (payment.voidedAt != null) throw ConflictException("El pago ya está anulado.")
        val why = requiredText(reason, "Motivo", 300)
        billing.void(caller.tenantId, payment.copy(voidedReason = why, voidedAt = clock.instant(), voidedBy = actor.email))
        journal.record(caller, actor, "billing_payment.voided", TYPE, id, mapOf("paymentId" to paymentId, "amount" to payment.amount.toPlainString()), mapOf("reason" to why))
        view.batch.copy(status = BatchStatus.INVOICED)
    }

    // ---- interno ----
    /** Las condiciones que regían el último día del lote; si el contrato ya había terminado, las últimas. */
    private suspend fun terms(caller: Caller, batch: Batch): ContractVersion {
        val published = contracts.published(caller.tenantId).first { it.contractId == batch.contractId }
        return published.versions.lastOrNull { it.effectiveOn <= batch.lastDay } ?: published.versions.first()
    }

    private suspend fun bonuses(caller: Caller, batch: Batch, terms: ContractVersion): List<Bonus> = bonuses(terms.plan, ledger.netCharges(caller.tenantId, batch.id))

    private fun requireSettled(view: BatchView) {
        if (view.openDisputes > 0) throw ConflictException("Hay ${view.openDisputes} objeción(es) sin resolver en el lote.")
    }

    private suspend fun requireNoneUnderway(caller: Caller, id: UUID) {
        if (electronic.underway(caller.tenantId, id)) throw ConflictException("El SRI está autorizando un comprobante de este lote. Espera su respuesta.")
    }

    private suspend fun tell(caller: Caller, actor: Actor, type: String, view: BatchView, total: BigDecimal, invoice: String? = null) = journal.publish(
        caller.tenantId, type, view.batch.id, billing.institutionOf(caller.tenantId, view.batch.contractId), null, actor.email, caller.correlationId,
        mapOf("batch" to view.batch.number, "contract" to view.contractCode, "amount" to total.toPlainString(), "invoice" to invoice),
    )

    private suspend fun changing(caller: Caller, id: UUID, version: Long, permission: Permission, from: Set<BatchStatus>, change: suspend (Actor, BatchView) -> Batch): BatchDetail = gate.allow(caller, permission) { actor ->
        ledger.lock(caller.tenantId)
        val reach = reach(caller, actor)
        val view = visible(caller, reach, id)
        if (view.batch.version != version) throw staleVersion()
        if (view.batch.status !in from) throw ConflictException(
            when (view.batch.status) {
                BatchStatus.DRAFT -> "El lote todavía no está aprobado."; BatchStatus.APPROVED -> "El lote ya está aprobado."; BatchStatus.INVOICED -> "El lote ya está facturado."; BatchStatus.PAID -> "El lote ya está pagado."
                BatchStatus.CANCELLED -> "El lote está anulado."
            },
        )
        if (!billing.update(caller.tenantId, change(actor, view))) throw staleVersion()
        detail(caller, reach, id)
    }

    private suspend fun detail(caller: Caller, reach: Reach, id: UUID): BatchDetail {
        val view = visible(caller, reach, id)
        val preview = if (view.batch.status == BatchStatus.DRAFT) bonuses(caller, view.batch, terms(caller, view.batch)) else emptyList()
        return BatchDetail(view.shownTo(reach), billing.concepts(caller.tenantId, id), preview, billing.payments(caller.tenantId, id).filter { reach.staff || it.voidedAt == null }.map { if (reach.staff) it else it.copy(by = "") })
    }

    private suspend fun visible(caller: Caller, reach: Reach, id: UUID): BatchView = billing.find(caller.tenantId, id)
        ?.takeIf { reach.sees(billing.institutionOf(caller.tenantId, it.batch.contractId)) && (reach.staff || it.batch.status in SHARED) } ?: throw NotFoundException("No existe ese lote.")

    private suspend fun reach(caller: Caller, actor: Actor) = Reach.of(actor, institutions.scope(caller, actor))
    private suspend fun <T> viewing(caller: Caller, action: suspend (Reach) -> T): T = gate.allowAny(caller, Reach.READERS) { actor -> action(reach(caller, actor)) }

    private companion object {
        const val TYPE = "billing_batch"
        val SHARED = setOf(BatchStatus.APPROVED, BatchStatus.INVOICED, BatchStatus.PAID)
        fun BatchView.shownTo(reach: Reach) = if (reach.staff) this else copy(batch = batch.copy(createdBy = null, createdEmail = "", approvedEmail = null, invoice = batch.invoice?.copy(by = "")))
    }
}
