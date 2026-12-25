package org.stuvvion.cx.revenue.adapter

import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.slf4j.LoggerFactory
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.revenue.application.BillingService
import org.stuvvion.cx.revenue.application.ContractDraft
import org.stuvvion.cx.revenue.application.ContractService
import org.stuvvion.cx.revenue.application.LedgerService
import org.stuvvion.cx.revenue.application.LineFilter
import org.stuvvion.cx.revenue.application.RatingService
import org.stuvvion.cx.revenue.application.SettlementService
import org.stuvvion.cx.revenue.domain.BatchStatus
import org.stuvvion.cx.revenue.domain.ContractPlan
import org.stuvvion.cx.revenue.domain.LineStatus
import org.stuvvion.cx.revenue.domain.Obstacle
import org.stuvvion.cx.revenue.domain.PaymentKind
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.domain.Caller

data class CreateContractRequest(val institutionId: UUID? = null, val code: String, val name: String, val effectiveOn: LocalDate, val plan: ContractPlan)
data class RenameContractRequest(val code: String, val name: String, val version: Long)
data class SaveTermsRequest(val effectiveOn: LocalDate, val plan: ContractPlan, val version: Long)
data class RevenueVersionRequest(val version: Long)
data class CreateBatchRequest(val contractId: UUID, val lastDay: LocalDate)
data class ExcludeLineRequest(val lineId: UUID, val version: Long)
data class RevenueReasonRequest(val reason: String, val version: Long)
data class InvoiceRequest(val number: String, val issuedOn: LocalDate, val total: BigDecimal, val version: Long)
data class PaymentRequest(val kind: PaymentKind = PaymentKind.PAYMENT, val amount: BigDecimal, val receivedOn: LocalDate, val reference: String? = null, val version: Long)
data class ProposeAdjustmentRequest(val contractId: UUID, val operationId: UUID? = null, val amount: BigDecimal, val reason: String)
data class DecideAdjustmentRequest(val accept: Boolean, val note: String? = null)
data class OpenDisputeRequest(val amount: BigDecimal? = null, val reason: String)
data class ResolveDisputeRequest(val credited: BigDecimal, val note: String)
data class StatusOption(val id: UUID, val name: String)

@RestController
@RequestMapping("/api/v1/revenue")
class RevenueController(private val contracts: ContractService, private val ledger: LedgerService, private val billing: BillingService, private val settlement: SettlementService) {
    @GetMapping("/summary") suspend fun summary(caller: Caller, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?) = ledger.summary(caller, from, to)

    // ---- contratos ----
    @GetMapping("/statuses") suspend fun statuses(caller: Caller) = contracts.statuses(caller).map { (id, name) -> StatusOption(id, name) }
    @GetMapping("/contracts") suspend fun contracts(caller: Caller) = contracts.all(caller)
    @GetMapping("/contracts/{id}") suspend fun contract(caller: Caller, @PathVariable id: UUID) = contracts.detail(caller, id)
    @PostMapping("/contracts") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createContract(caller: Caller, @RequestBody b: CreateContractRequest) = contracts.create(caller, b.institutionId, b.code, b.name, ContractDraft(b.effectiveOn, b.plan))
    @PutMapping("/contracts/{id}") suspend fun renameContract(caller: Caller, @PathVariable id: UUID, @RequestBody b: RenameContractRequest) = contracts.rename(caller, id, b.code, b.name, b.version)
    @PutMapping("/contracts/{id}/draft") suspend fun saveTerms(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveTermsRequest) = contracts.save(caller, id, ContractDraft(b.effectiveOn, b.plan), b.version)
    @PostMapping("/contracts/{id}/draft/discard") suspend fun discardTerms(caller: Caller, @PathVariable id: UUID, @RequestBody b: RevenueVersionRequest) = contracts.discard(caller, id, b.version)
    @PostMapping("/contracts/{id}/draft/preview") suspend fun previewTerms(caller: Caller, @PathVariable id: UUID) = contracts.preview(caller, id)
    @PostMapping("/contracts/{id}/draft/publication") suspend fun publishTerms(caller: Caller, @PathVariable id: UUID, @RequestBody b: RevenueVersionRequest) = contracts.publish(caller, id, b.version)

    // ---- libro ----
    @GetMapping("/lines")
    suspend fun lines(
        caller: Caller, @RequestParam(required = false) status: LineStatus?, @RequestParam(required = false) contractId: UUID?, @RequestParam(required = false) batchId: UUID?, @RequestParam(required = false) operationId: UUID?,
        @RequestParam(required = false) search: String?, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?, @RequestParam(required = false) before: Long?, @RequestParam(defaultValue = "50") limit: Int,
    ) = ledger.page(caller, LineFilter(status, contractId, batchId, operationId, search, from, to), before, limit)
    @GetMapping("/lines/report")
    suspend fun report(
        caller: Caller, @RequestParam(required = false) status: LineStatus?, @RequestParam(required = false) contractId: UUID?, @RequestParam(required = false) batchId: UUID?, @RequestParam(required = false) from: LocalDate?,
        @RequestParam(required = false) to: LocalDate?,
    ): ResponseEntity<Flow<ByteArray>> = ledger.report(caller, LineFilter(status, contractId, batchId, from = from, to = to)).let { (name, content) ->
        ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).body(content.map { it.encodeToByteArray() })
    }
    @GetMapping("/unbilled")
    suspend fun unbilled(caller: Caller, @RequestParam(required = false) obstacle: Obstacle?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int) = ledger.unbilled(caller, obstacle, after, limit)

    // ---- lotes ----
    @GetMapping("/batches")
    suspend fun batches(caller: Caller, @RequestParam(required = false) contractId: UUID?, @RequestParam(required = false) status: BatchStatus?, @RequestParam(required = false) before: Long?, @RequestParam(defaultValue = "50") limit: Int) =
        billing.page(caller, contractId, status, before, limit)
    @GetMapping("/batches/{id}") suspend fun batch(caller: Caller, @PathVariable id: UUID) = billing.detail(caller, id)
    @PostMapping("/batches") @ResponseStatus(HttpStatus.CREATED) suspend fun createBatch(caller: Caller, @RequestBody b: CreateBatchRequest) = billing.create(caller, b.contractId, b.lastDay)
    @PostMapping("/batches/{id}/exclusions") suspend fun exclude(caller: Caller, @PathVariable id: UUID, @RequestBody b: ExcludeLineRequest) = billing.exclude(caller, id, b.lineId, b.version)
    @PostMapping("/batches/{id}/approval") suspend fun approve(caller: Caller, @PathVariable id: UUID, @RequestBody b: RevenueVersionRequest) = billing.approve(caller, id, b.version)
    @PostMapping("/batches/{id}/cancellation") suspend fun cancel(caller: Caller, @PathVariable id: UUID, @RequestBody b: RevenueReasonRequest) = billing.cancel(caller, id, b.reason, b.version)
    @PostMapping("/batches/{id}/invoice") suspend fun invoice(caller: Caller, @PathVariable id: UUID, @RequestBody b: InvoiceRequest) = billing.invoice(caller, id, b.number, b.issuedOn, b.total, b.version)
    @PostMapping("/batches/{id}/invoice/void") suspend fun voidInvoice(caller: Caller, @PathVariable id: UUID, @RequestBody b: RevenueReasonRequest) = billing.voidInvoice(caller, id, b.reason, b.version)
    @PostMapping("/batches/{id}/payments") @ResponseStatus(HttpStatus.CREATED)
    suspend fun pay(caller: Caller, @PathVariable id: UUID, @RequestBody b: PaymentRequest) = billing.pay(caller, id, b.kind, b.amount, b.receivedOn, b.reference, b.version)
    @PostMapping("/batches/{id}/payments/{paymentId}/void")
    suspend fun voidPayment(caller: Caller, @PathVariable id: UUID, @PathVariable paymentId: UUID, @RequestBody b: RevenueReasonRequest) = billing.voidPayment(caller, id, paymentId, b.reason, b.version)

    // ---- ajustes y objeciones ----
    @GetMapping("/adjustments") suspend fun adjustments(caller: Caller, @RequestParam(required = false) open: Boolean?) = settlement.adjustments(caller, open)
    @PostMapping("/adjustments") @ResponseStatus(HttpStatus.CREATED)
    suspend fun propose(caller: Caller, @RequestBody b: ProposeAdjustmentRequest) = settlement.propose(caller, b.contractId, b.operationId, b.amount, b.reason)
    @PostMapping("/adjustments/{id}/decision") suspend fun decide(caller: Caller, @PathVariable id: UUID, @RequestBody b: DecideAdjustmentRequest) = settlement.decide(caller, id, b.accept, b.note)
    @GetMapping("/disputes") suspend fun disputes(caller: Caller, @RequestParam(required = false) open: Boolean?, @RequestParam(required = false) batchId: UUID?) = settlement.disputes(caller, open, batchId)
    @PostMapping("/lines/{id}/disputes") @ResponseStatus(HttpStatus.CREATED) suspend fun dispute(caller: Caller, @PathVariable id: UUID, @RequestBody b: OpenDisputeRequest) = settlement.dispute(caller, id, b.amount, b.reason)
    @PostMapping("/disputes/{id}/resolution") suspend fun resolve(caller: Caller, @PathVariable id: UUID, @RequestBody b: ResolveDisputeRequest) = settlement.resolve(caller, id, b.credited, b.note)
}

@Component
@RunsIn(ProcessRole.JOBS)
class RevenueSchedule(private val rating: RatingService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.revenue.interval}")
    suspend fun drain() {
        try { rating.drain() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("revenue step failed: {}", e.javaClass.name) }
    }
}
