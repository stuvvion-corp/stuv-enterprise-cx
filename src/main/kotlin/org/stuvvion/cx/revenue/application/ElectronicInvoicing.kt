package org.stuvvion.cx.revenue.application

import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.revenue.domain.BatchStatus
import org.stuvvion.cx.revenue.domain.BillingData
import org.stuvvion.cx.revenue.domain.DocumentKind
import org.stuvvion.cx.revenue.domain.ElectronicDocument
import org.stuvvion.cx.revenue.domain.ElectronicStatus
import org.stuvvion.cx.revenue.domain.Emission
import org.stuvvion.cx.revenue.domain.Invoice
import org.stuvvion.cx.revenue.domain.LedgerAccounts
import org.stuvvion.cx.revenue.domain.Payment
import org.stuvvion.cx.revenue.domain.PaymentKind
import org.stuvvion.cx.revenue.domain.SettledRow
import org.stuvvion.cx.revenue.domain.SettlementComparison
import org.stuvvion.cx.revenue.domain.SupportDocument
import org.stuvvion.cx.revenue.domain.compareSettlement
import org.stuvvion.cx.revenue.domain.documentLines
import org.stuvvion.cx.revenue.domain.settlementRows
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.csvLine
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Respuesta del facturador. [final] = no se puede reintentar tal cual. */
sealed interface Issue {
    data class Underway(val externalId: UUID, val number: String, val accessKey: String, val detail: String?) : Issue
    data class Authorized(val externalId: UUID, val number: String, val accessKey: String, val at: Instant, val total: BigDecimal, val test: Boolean) : Issue
    data class Refused(val externalId: UUID?, val reason: String) : Issue
    /** No se sabe qué pasó o está caído: se pregunta otra vez. */
    data class Unknown(val reason: String) : Issue
}
enum class DocumentFile(val extension: String, val contentType: String) { PDF("pdf", "application/pdf"), XML("xml", "application/xml") }

/** El sistema que firma y envía los comprobantes al SRI. Fuera de toda transacción. */
interface ElectronicIssuer {
    /** Con el mismo [ElectronicDocument.id] nunca emite dos veces. */
    suspend fun issue(key: String, document: ElectronicDocument): Issue
    suspend fun check(key: String, document: ElectronicDocument): Issue
    suspend fun download(key: String, externalId: UUID, file: DocumentFile): ByteArray
    /** [to] null = el correo del comprador. */
    suspend fun mail(key: String, externalId: UUID, to: String?)
}

/** [secret] cifrado. [id] identifica la fila al cifrar. */
class InvoicingAccount(val id: UUID, val emissionPointId: UUID?, val secret: ByteArray?, val accounts: LedgerAccounts, val version: Long)
data class InvoicingView(val emissionPointId: UUID?, val hasKey: Boolean, val accounts: LedgerAccounts, val version: Long, val ready: Boolean)
data class ContractBilling(val data: BillingData, val version: Long)
data class StoredSettlement(val rows: List<SettledRow>, val by: String, val at: Instant)
data class SettlementView(val by: String, val at: Instant, val comparison: SettlementComparison)
/** Lo que un comprobante aporta a la contabilidad. [net] sin impuestos; los negativos son notas de crédito. */
data class PostedInvoice(val batchNumber: Long, val customer: String, val invoice: Invoice, val net: BigDecimal)
data class PostedPayment(val batchNumber: Long, val customer: String, val invoiceNumber: String, val credit: Boolean, val payment: Payment)

interface ElectronicRepository {
    suspend fun account(tenantId: UUID): InvoicingAccount?
    suspend fun insert(tenantId: UUID, account: InvoicingAccount)
    suspend fun update(tenantId: UUID, account: InvoicingAccount): Boolean
    suspend fun billing(tenantId: UUID, contractId: UUID): ContractBilling?
    suspend fun saveBilling(tenantId: UUID, contractId: UUID, data: BillingData, version: Long): Boolean

    suspend fun documents(tenantId: UUID, batchId: UUID): List<ElectronicDocument>
    suspend fun document(tenantId: UUID, id: UUID): ElectronicDocument?
    suspend fun underway(tenantId: UUID, batchId: UUID): Boolean
    suspend fun insert(tenantId: UUID, document: ElectronicDocument)
    suspend fun save(tenantId: UUID, document: ElectronicDocument)
    /** El siguiente por enviar o consultar, reservado hasta [lease]. */
    suspend fun take(tenantId: UUID, now: Instant, lease: Instant): ElectronicDocument?
    suspend fun tenantsWithDocuments(): List<UUID>

    suspend fun settlement(tenantId: UUID, batchId: UUID): StoredSettlement?
    suspend fun saveSettlement(tenantId: UUID, batchId: UUID, settlement: StoredSettlement)
    /** Lo que se cobra en el lote por el número de cada operación; bajo null, lo que no es de ninguna. */
    suspend fun chargedByOperation(tenantId: UUID, batchId: UUID): Map<String?, BigDecimal>

    suspend fun invoices(tenantId: UUID, scope: InstitutionScope, from: LocalDate, to: LocalDate): List<PostedInvoice>
    suspend fun payments(tenantId: UUID, scope: InstitutionScope, from: LocalDate, to: LocalDate): List<PostedPayment>

    suspend fun tenantsWithOverdue(): List<UUID>
    /** Las facturas vencidas de las que aún no se avisó. */
    suspend fun takeOverdue(tenantId: UUID, today: LocalDate): List<UUID>
}

/** Emisión de facturas y notas de crédito electrónicas, comparación con el banco y asientos contables. */
class ElectronicInvoicingService(
    private val electronic: ElectronicRepository, private val billing: BillingRepository, private val ledger: LedgerRepository, private val contracts: ContractRepository, private val issuer: ElectronicIssuer, private val rating: RatingService,
    private val institutions: Institutions, private val box: SecretBox, private val gate: AccessGate, private val journal: RevenueJournal, private val tx: TenantTransaction, private val clock: Clock,
) {
    // ---- configuración ----
    suspend fun account(caller: Caller): InvoicingView = gate.allowAny(caller, Reach.STAFF) { electronic.account(caller.tenantId).view() }

    /** [apiKey] null = la que había. */
    suspend fun saveAccount(caller: Caller, emissionPointId: UUID?, apiKey: String?, accounts: LedgerAccounts, version: Long): InvoicingView = gate.allow(caller, Permission.REVENUE_CONTRACTS) { actor ->
        val before = electronic.account(caller.tenantId)
        val id = before?.id ?: UUID.randomUUID()
        val secret = apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { key ->
            if (!box.ready) throw ConflictException("El servidor no tiene configurada la clave con que se cifran las contraseñas.")
            if (key.length !in 10..300 || key.any { it.isWhitespace() || it.isISOControl() }) throw InvalidInputException("La clave de API no parece válida.")
            box.seal(key, id)
        } ?: before?.secret
        val after = InvoicingAccount(id, emissionPointId, secret, accounts.checked(), version)
        if (before == null) electronic.insert(caller.tenantId, after) else if (!electronic.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "invoicing_account.updated", "invoicing_account", id, null, mapOf("emissionPointId" to emissionPointId, "keyChanged" to (apiKey != null), "accounts" to after.accounts))
        electronic.account(caller.tenantId).view()
    }

    private fun InvoicingAccount?.view() = InvoicingView(this?.emissionPointId, this?.secret != null, this?.accounts ?: LedgerAccounts(), this?.version ?: 0, this?.emissionPointId != null && secret != null && box.ready)

    suspend fun billingData(caller: Caller, contractId: UUID): ContractBilling? = gate.allowAny(caller, Reach.STAFF) { actor -> contract(caller, actor, contractId); electronic.billing(caller.tenantId, contractId) }

    /** [version] 0 = aún no había. */
    suspend fun saveBillingData(caller: Caller, contractId: UUID, data: BillingData, version: Long): ContractBilling = gate.allow(caller, Permission.REVENUE_CONTRACTS) { actor ->
        contract(caller, actor, contractId)
        val checked = data.checked()
        if (!electronic.saveBilling(caller.tenantId, contractId, checked, version)) throw staleVersion()
        journal.record(caller, actor, "contract.billing_data_updated", "contract", contractId, null, mapOf("number" to checked.number, "name" to checked.name, "vat" to checked.vat.name))
        electronic.billing(caller.tenantId, contractId)!!
    }

    // ---- comprobantes ----
    suspend fun documents(caller: Caller, batchId: UUID): List<ElectronicDocument> = gate.allowAny(caller, Reach.STAFF) { actor -> batch(caller, actor, batchId); electronic.documents(caller.tenantId, batchId) }

    /** Lo deja en cola: el SRI responde después. [supportBatchId] = la factura que corrige una nota de crédito. */
    suspend fun emit(caller: Caller, batchId: UUID, supportBatchId: UUID?, reason: String?): ElectronicDocument = gate.allow(caller, Permission.REVENUE_BILL) { actor ->
        ledger.lock(caller.tenantId)
        val view = batch(caller, actor, batchId)
        if (view.batch.status != BatchStatus.APPROVED) throw ConflictException("Solo se factura un lote aprobado que todavía no tenga factura.")
        if (view.openDisputes > 0) throw ConflictException("Hay ${view.openDisputes} objeción(es) sin resolver en el lote.")
        if (view.total.signum() == 0) throw ConflictException("El lote suma cero: no hay nada que facturar.")
        if (electronic.underway(caller.tenantId, batchId)) throw ConflictException("Ya se está emitiendo un comprobante de este lote.")
        val account = electronic.account(caller.tenantId)
        val point = account?.emissionPointId
        if (point == null || account.secret == null || !box.ready) throw ConflictException("Falta configurar la facturación electrónica: el punto de emisión y la clave de API.")
        val buyer = electronic.billing(caller.tenantId, view.batch.contractId)?.data ?: throw ConflictException("Faltan los datos de facturación del contrato: a nombre de quién se factura.")
        val credit = view.total.signum() < 0
        val support = if (!credit) null else {
            val invoiced = supportBatchId?.let { billing.find(caller.tenantId, it) }?.takeIf { it.batch.contractId == view.batch.contractId }?.batch?.invoice ?: throw InvalidInputException("Este lote es a favor del cliente. Elige la factura del mismo contrato que corrige la nota de crédito.")
            if (invoiced.total.signum() <= 0 || !NUMBER.matches(invoiced.number)) throw InvalidInputException("La factura que se corrige tiene que llevar un número como 001-001-000000123.")
            SupportDocument(invoiced.number, invoiced.issuedOn)
        }
        val terms = contracts.published(caller.tenantId).first { it.contractId == view.batch.contractId }.versions.let { v -> v.lastOrNull { it.effectiveOn <= view.batch.lastDay } ?: v.first() }
        val concepts = billing.concepts(caller.tenantId, batchId).map { (if (it.count > 1) "${it.concept} (${it.count})" else it.concept) to it.amount }
        val emission = Emission(
            point, rating.today(), buyer, documentLines(concepts, credit), terms.plan.paymentDays, mapOf("Contrato" to view.contractCode, "Lote" to view.batch.number.toString()), support,
            if (credit) requiredText(reason ?: "Ajuste de cobros", "Motivo", 300) else null,
        )
        val document = ElectronicDocument(UUID.randomUUID(), batchId, if (credit) DocumentKind.CREDIT_NOTE else DocumentKind.INVOICE, ElectronicStatus.PENDING, emission, actor.memberId, actor.email, clock.instant(), nextAttemptAt = clock.instant())
        electronic.insert(caller.tenantId, document)
        journal.record(caller, actor, "billing_batch.electronic_document_requested", "billing_batch", batchId, null, mapOf("documentId" to document.id, "kind" to document.kind.name, "total" to emission.total.toPlainString(), "buyer" to buyer.number))
        document
    }

    suspend fun download(caller: Caller, batchId: UUID, id: UUID, file: DocumentFile): Pair<String, ByteArray> = authorized(caller, batchId, id, Reach.READERS).let { (key, document) -> "${document.number}.${file.extension}" to issuer.download(key, document.externalId!!, file) }

    suspend fun mail(caller: Caller, batchId: UUID, id: UUID, to: String?) = authorized(caller, batchId, id, setOf(Permission.REVENUE_BILL)).let { (key, document) -> issuer.mail(key, document.externalId!!, to?.takeIf { it.isNotBlank() }?.let(::normalizedEmail)) }

    private suspend fun authorized(caller: Caller, batchId: UUID, id: UUID, readers: Set<Permission>): Pair<String, ElectronicDocument> = gate.allowAny(caller, readers) { actor ->
        batch(caller, actor, batchId)
        val document = electronic.document(caller.tenantId, id)?.takeIf { it.batchId == batchId } ?: throw NotFoundException("No existe ese comprobante.")
        if (document.status != ElectronicStatus.AUTHORIZED) throw ConflictException("El SRI todavía no autoriza este comprobante.")
        val account = electronic.account(caller.tenantId)!!
        if (!box.ready || account.secret == null) throw ConflictException("Falta la clave de API de la facturación electrónica.")
        box.open(account.secret, account.id) to document
    }

    // ---- liquidación del banco ----
    suspend fun settle(caller: Caller, batchId: UUID, text: String): SettlementView = gate.allow(caller, Permission.REVENUE_BILL) { actor ->
        batch(caller, actor, batchId)
        val rows = settlementRows(text)
        electronic.saveSettlement(caller.tenantId, batchId, StoredSettlement(rows, actor.email, clock.instant()))
        journal.record(caller, actor, "billing_batch.settlement_uploaded", "billing_batch", batchId, null, mapOf("rows" to rows.size, "total" to rows.sumOf { it.amount }.toPlainString()))
        compared(caller, batchId)!!
    }

    suspend fun settlement(caller: Caller, batchId: UUID): SettlementView? = gate.allowAny(caller, Reach.STAFF) { actor -> batch(caller, actor, batchId); compared(caller, batchId) }

    private suspend fun compared(caller: Caller, batchId: UUID): SettlementView? = electronic.settlement(caller.tenantId, batchId)?.let { stored ->
        val charged = electronic.chargedByOperation(caller.tenantId, batchId)
        SettlementView(stored.by, stored.at, compareSettlement(charged.entries.mapNotNull { (key, value) -> key?.let { it to value } }.toMap(), charged[null] ?: BigDecimal.ZERO, stored.rows))
    }

    // ---- contabilidad ----
    /** Asientos de lo facturado y lo cobrado en el periodo, por partida doble. */
    suspend fun entries(caller: Caller, from: LocalDate, to: LocalDate): Pair<String, String> = gate.allowAny(caller, Reach.STAFF) { actor ->
        if (to < from || from.plusYears(1) < to) throw InvalidInputException("Elige un periodo de un año como mucho.")
        val a = electronic.account(caller.tenantId)?.accounts?.takeIf { it.complete } ?: throw ConflictException("Falta escribir las cuentas contables en la configuración de facturación.")
        val scope = institutions.scope(caller, actor)
        val out = StringBuilder("\uFEFF").append(csvLine(listOf("Fecha", "Asiento", "Cuenta", "Detalle", "Debe", "Haber")))
        fun entry(on: LocalDate, name: String, detail: String, vararg moves: Pair<String, BigDecimal>) {
            for ((account, amount) in moves) if (amount.signum() != 0) out.append(csvLine(listOf(on, name, account, detail, if (amount.signum() > 0) amount.toPlainString() else "", if (amount.signum() < 0) amount.negate().toPlainString() else "")))
        }
        electronic.invoices(caller.tenantId, scope, from, to).forEach { i ->
            val title = if (i.invoice.total.signum() < 0) "Nota de crédito" else "Factura"
            entry(i.invoice.issuedOn, "F-${i.invoice.number}", "$title ${i.invoice.number}, ${i.customer}, lote ${i.batchNumber}", a.receivable to i.invoice.total, a.income to i.net.negate(), a.vat to (i.net - i.invoice.total))
        }
        electronic.payments(caller.tenantId, scope, from, to).forEach { p ->
            val amount = if (p.credit) p.payment.amount.negate() else p.payment.amount
            val withheld = p.payment.kind == PaymentKind.WITHHOLDING
            entry(p.payment.receivedOn, "P-${p.payment.id.toString().take(8)}", "${if (withheld) "Retención" else "Pago"} de ${p.invoiceNumber}, ${p.customer}${p.payment.reference?.let { ", $it" }.orEmpty()}", (if (withheld) a.withholding else a.bank) to amount, a.receivable to amount.negate())
        }
        "asientos-$from-$to.csv" to out.toString()
    }

    // ---- interno ----
    private suspend fun contract(caller: Caller, actor: Actor, id: UUID) = contracts.find(caller.tenantId, id)?.takeIf { Reach.of(actor, institutions.scope(caller, actor)).sees(it.institutionId) } ?: throw NotFoundException("No existe ese contrato.")
    private suspend fun batch(caller: Caller, actor: Actor, id: UUID): BatchView = Reach.of(actor, institutions.scope(caller, actor)).let { reach ->
        billing.find(caller.tenantId, id)?.takeIf { reach.sees(billing.institutionOf(caller.tenantId, it.batch.contractId)) && (reach.staff || it.batch.invoice != null) } ?: throw NotFoundException("No existe ese lote.")
    }

    private companion object { val NUMBER = Regex("\\d{3}-\\d{3}-\\d{9}") }
}

/** Lleva cada comprobante hasta la respuesta del SRI y avisa de las facturas vencidas. */
class ElectronicCourier(
    private val electronic: ElectronicRepository, private val billing: BillingRepository, private val ledger: LedgerRepository, private val issuer: ElectronicIssuer, private val rating: RatingService, private val box: SecretBox, private val journal: RevenueJournal,
    private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun round() {
        for (tenant in electronic.tenantsWithDocuments()) repeat(BATCH) { if (!advance(tenant)) return@repeat }
        for (tenant in electronic.tenantsWithOverdue()) tx.inTenant(tenant) { electronic.takeOverdue(tenant, rating.today()).forEach { tell(tenant, "BillingBatchOverdue", billing.find(tenant, it)!!, it) } }
    }

    private suspend fun advance(tenantId: UUID): Boolean {
        val (document, key) = tx.inTenant(tenantId) {
            val now = clock.instant()
            val document = electronic.take(tenantId, now, now + Duration.ofMinutes(3)) ?: return@inTenant null
            document to electronic.account(tenantId)?.let { a -> a.secret?.takeIf { box.ready }?.let { box.open(it, a.id) } }
        } ?: return false
        val issue = when {
            key == null -> Issue.Unknown("Falta la clave de API de la facturación electrónica")
            document.externalId == null -> issuer.issue(key, document)
            else -> issuer.check(key, document)
        }
        tx.inTenant(tenantId) { settle(tenantId, document, issue) }
        return true
    }

    private suspend fun settle(tenantId: UUID, d: ElectronicDocument, issue: Issue) {
        val next = clock.instant() + Duration.ofSeconds(minOf(2L shl (d.attempts - 1).coerceIn(0, 9), 900L))
        when (issue) {
            is Issue.Unknown -> electronic.save(tenantId, d.copy(error = issue.reason.take(500), nextAttemptAt = next))
            is Issue.Underway -> electronic.save(tenantId, d.copy(status = ElectronicStatus.SENT, externalId = issue.externalId, number = issue.number, accessKey = issue.accessKey, error = issue.detail?.take(500), nextAttemptAt = next))
            is Issue.Refused -> {
                electronic.save(tenantId, d.copy(status = ElectronicStatus.REJECTED, externalId = issue.externalId ?: d.externalId, error = issue.reason.take(500), nextAttemptAt = null))
                tell(tenantId, "ElectronicDocumentRejected", billing.find(tenantId, d.batchId)!!, d.batchId, "reason" to issue.reason.take(300))
            }
            is Issue.Authorized -> {
                electronic.save(tenantId, d.copy(status = ElectronicStatus.AUTHORIZED, externalId = issue.externalId, number = issue.number, accessKey = issue.accessKey, authorizedAt = issue.at, total = issue.total, test = issue.test, error = null, nextAttemptAt = null))
                if (!issue.test) invoiced(tenantId, d, issue)
            }
        }
    }

    /** El lote queda facturado con lo que autorizó el SRI. */
    private suspend fun invoiced(tenantId: UUID, d: ElectronicDocument, issue: Issue.Authorized) {
        ledger.lock(tenantId)
        val batch = billing.find(tenantId, d.batchId)!!.batch
        check(batch.status == BatchStatus.APPROVED) { "Batch changed while its document was underway" }
        val total = if (d.kind == DocumentKind.CREDIT_NOTE) issue.total.negate() else issue.total
        check(billing.update(tenantId, batch.copy(status = BatchStatus.INVOICED, invoice = Invoice(issue.number, d.emission.issuedOn, total.setScale(2), d.emission.issuedOn.plusDays(d.emission.termDays.toLong()), d.createdBy)))) { "Batch changed" }
        journal.recordSystem(tenantId, d.createdById, d.createdBy, d.id.toString(), "billing_batch.invoiced", "billing_batch", d.batchId, mapOf("invoice" to issue.number, "accessKey" to issue.accessKey, "total" to total.toPlainString()))
        tell(tenantId, "BillingBatchInvoiced", billing.find(tenantId, d.batchId)!!, d.batchId)
    }

    private suspend fun tell(tenantId: UUID, type: String, view: BatchView, id: UUID, vararg extra: Pair<String, Any?>) = journal.publish(
        tenantId, type, id, billing.institutionOf(tenantId, view.batch.contractId), null, SYSTEM, UUID.randomUUID().toString(),
        mapOf("batch" to view.batch.number, "contract" to view.contractCode, "amount" to (view.batch.invoice?.total ?: view.total).toPlainString(), "invoice" to view.batch.invoice?.number) + extra,
    )

    private companion object { const val BATCH = 20 }
}
