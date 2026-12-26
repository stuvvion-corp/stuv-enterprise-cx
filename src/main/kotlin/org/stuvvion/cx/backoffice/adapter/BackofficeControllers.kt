package org.stuvvion.cx.backoffice.adapter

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
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.backoffice.application.CaseDraft
import org.stuvvion.cx.backoffice.application.CaseFilter
import org.stuvvion.cx.backoffice.application.CaseService
import org.stuvvion.cx.backoffice.application.DeliveryService
import org.stuvvion.cx.backoffice.application.OperationFilter
import org.stuvvion.cx.backoffice.application.OperationService
import org.stuvvion.cx.backoffice.application.ReconciliationService
import org.stuvvion.cx.backoffice.application.StatusService
import org.stuvvion.cx.backoffice.domain.CaseKind
import org.stuvvion.cx.backoffice.domain.DeliveryPlan
import org.stuvvion.cx.backoffice.domain.MatchResult
import org.stuvvion.cx.backoffice.domain.StatusPlan
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.attachment
import org.stuvvion.cx.shared.domain.Caller

data class SaveStatusRequest(val plan: StatusPlan, val version: Long)
data class MapStatusRequest(val statusId: UUID, val version: Long)
data class LinkSaleRequest(val saleId: UUID, val version: Long)
data class SeparateSaleRequest(val reason: String, val version: Long)
data class BulkTasksRequest(val operationIds: Set<UUID>, val queueId: UUID, val title: String, val detail: String? = null, val priority: Priority = Priority.NORMAL)
data class BulkResolutionRequest(val exceptionIds: Set<UUID>, val accept: Boolean, val note: String)
/** `queueId` = la cola que lo atiende esta vez. */
data class ReopenCaseRequest(val reason: String, val queueId: UUID? = null)
data class ResolveExceptionRequest(val accept: Boolean, val note: String)
data class OperationTaskRequest(val queueId: UUID, val title: String, val detail: String? = null, val priority: Priority = Priority.NORMAL)
/** `reason` hace falta si ya había una entrega programada. */
data class ScheduleDeliveryRequest(val plan: DeliveryPlan, val reason: String? = null) { override fun toString() = "ScheduleDeliveryRequest(day=${plan.day})" }
data class DeliveryStepRequest(val version: Long, val text: String = "")
data class OpenCaseRequest(
    val customerId: UUID, val operationId: UUID? = null, val kind: CaseKind, val title: String, val detail: String? = null, val priority: Priority = Priority.NORMAL, val queueId: UUID? = null,
)
data class CaseTextRequest(val text: String)
data class CreateReconciliationRequest(val institutionId: UUID? = null, val firstDay: LocalDate, val lastDay: LocalDate)
data class ExplainRequest(val text: String)
data class CloseReconciliationRequest(val note: String, val version: Long)
data class QueueOption(val id: UUID, val name: String)

@RestController
@RequestMapping("/api/v1/backoffice")
class BackofficeController(private val operations: OperationService, private val statuses: StatusService, private val deliveries: DeliveryService) {
    @GetMapping("/summary") suspend fun summary(caller: Caller) = operations.summary(caller)
    @GetMapping("/queues") suspend fun queues(caller: Caller) = operations.queues(caller).map { (id, name) -> QueueOption(id, name) }.sortedBy { it.name.lowercase() }

    // ---- estados ----
    @GetMapping("/statuses") suspend fun statuses(caller: Caller) = statuses.all(caller)
    @PostMapping("/statuses") @ResponseStatus(HttpStatus.CREATED) suspend fun createStatus(caller: Caller, @RequestBody plan: StatusPlan) = statuses.create(caller, plan)
    @PostMapping("/statuses/suggested") @ResponseStatus(HttpStatus.CREATED) suspend fun suggested(caller: Caller) = statuses.createSuggested(caller)
    @PutMapping("/statuses/{id}") suspend fun updateStatus(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveStatusRequest) = statuses.update(caller, id, b.plan, b.version)
    @GetMapping("/bank-statuses") suspend fun bankStatuses(caller: Caller) = statuses.bankStatuses(caller)
    @PutMapping("/bank-statuses/{id}") suspend fun map(caller: Caller, @PathVariable id: UUID, @RequestBody b: MapStatusRequest) = statuses.map(caller, id, b.statusId, b.version)

    // ---- operaciones ----
    @GetMapping("/operations")
    suspend fun page(
        caller: Caller, @RequestParam(required = false) search: String?, @RequestParam(required = false) statusId: UUID?, @RequestParam(required = false) institutionId: UUID?, @RequestParam(required = false) customerId: UUID?,
        @RequestParam(defaultValue = "false") waiting: Boolean, @RequestParam(defaultValue = "false") exceptions: Boolean, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = operations.page(caller, OperationFilter(search, statusId, institutionId, null, waiting, exceptions), customerId, after, limit)
    @GetMapping("/operations/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = operations.detail(caller, id)
    @PostMapping("/operations/{id}/sale") suspend fun link(caller: Caller, @PathVariable id: UUID, @RequestBody b: LinkSaleRequest) = operations.linkSale(caller, id, b.saleId, b.version)
    @PostMapping("/operations/{id}/sale/separation") suspend fun separate(caller: Caller, @PathVariable id: UUID, @RequestBody b: SeparateSaleRequest) = operations.separateSale(caller, id, b.reason, b.version)
    @PostMapping("/operations/tasks") suspend fun tasks(caller: Caller, @RequestBody b: BulkTasksRequest) = operations.createTasks(caller, b.operationIds, b.queueId, b.title, b.detail, b.priority)
    @PostMapping("/exceptions/resolution") suspend fun resolveAll(caller: Caller, @RequestBody b: BulkResolutionRequest) = operations.resolveAll(caller, b.exceptionIds, b.accept, b.note)
    @PostMapping("/operations/{id}/tasks") @ResponseStatus(HttpStatus.CREATED)
    suspend fun task(caller: Caller, @PathVariable id: UUID, @RequestBody b: OperationTaskRequest) = operations.createTask(caller, id, b.queueId, b.title, b.detail, b.priority)
    @GetMapping("/exceptions") suspend fun exceptions(caller: Caller) = operations.exceptions(caller)
    @PostMapping("/exceptions/{id}/resolution") suspend fun resolve(caller: Caller, @PathVariable id: UUID, @RequestBody b: ResolveExceptionRequest) = operations.resolve(caller, id, b.accept, b.note)

    // ---- entregas ----
    @GetMapping("/deliveries")
    suspend fun agenda(caller: Caller, @RequestParam(defaultValue = "true") open: Boolean, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?) = deliveries.agenda(caller, open, from, to)
    @PostMapping("/operations/{id}/deliveries") @ResponseStatus(HttpStatus.CREATED)
    suspend fun schedule(caller: Caller, @PathVariable id: UUID, @RequestBody b: ScheduleDeliveryRequest) = deliveries.schedule(caller, id, b.plan, b.reason)
    @PostMapping("/deliveries/{id}/dispatch") suspend fun dispatch(caller: Caller, @PathVariable id: UUID, @RequestBody b: DeliveryStepRequest) = deliveries.dispatch(caller, id, b.version)
    @PostMapping("/deliveries/{id}/completion") suspend fun complete(caller: Caller, @PathVariable id: UUID, @RequestBody b: DeliveryStepRequest) = deliveries.complete(caller, id, b.text, b.version)
    @PostMapping("/deliveries/{id}/failure") suspend fun fail(caller: Caller, @PathVariable id: UUID, @RequestBody b: DeliveryStepRequest) = deliveries.fail(caller, id, b.text, b.version)
    @PostMapping("/deliveries/{id}/cancellation") suspend fun cancel(caller: Caller, @PathVariable id: UUID, @RequestBody b: DeliveryStepRequest) = deliveries.cancel(caller, id, b.text, b.version)
}

@RestController
@RequestMapping("/api/v1/cases")
class CaseController(private val cases: CaseService) {
    @GetMapping
    suspend fun page(
        caller: Caller, @RequestParam(required = false) open: Boolean?, @RequestParam(required = false) customerId: UUID?, @RequestParam(required = false) operationId: UUID?, @RequestParam(required = false) search: String?,
        @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = cases.page(caller, CaseFilter(open, null, operationId, search), customerId, after, limit)
    @GetMapping("/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = cases.detail(caller, id)
    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun open(caller: Caller, @RequestBody b: OpenCaseRequest) = cases.open(caller, CaseDraft(b.customerId, b.operationId, b.kind, b.title, b.detail, b.priority, b.queueId))
    @PostMapping("/{id}/notes") suspend fun note(caller: Caller, @PathVariable id: UUID, @RequestBody b: CaseTextRequest) = cases.note(caller, id, b.text)
    @PostMapping("/{id}/resolution") suspend fun resolve(caller: Caller, @PathVariable id: UUID, @RequestBody b: CaseTextRequest) = cases.resolve(caller, id, b.text)
    @PostMapping("/{id}/reopening") suspend fun reopen(caller: Caller, @PathVariable id: UUID, @RequestBody b: ReopenCaseRequest) = cases.reopen(caller, id, b.reason, b.queueId)
}

@RestController
@RequestMapping("/api/v1/reconciliations")
class ReconciliationController(private val reconciliations: ReconciliationService) {
    @GetMapping suspend fun all(caller: Caller) = reconciliations.all(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: CreateReconciliationRequest) = reconciliations.create(caller, b.institutionId, b.firstDay, b.lastDay)
    @GetMapping("/{id}/items")
    suspend fun items(caller: Caller, @PathVariable id: UUID, @RequestParam(required = false) result: MatchResult?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "100") limit: Int) =
        reconciliations.items(caller, id, result, after, limit)
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun discard(caller: Caller, @PathVariable id: UUID) = reconciliations.discard(caller, id)
    @PostMapping("/{id}/calculation") suspend fun recalculate(caller: Caller, @PathVariable id: UUID) = reconciliations.recalculate(caller, id)
    @PutMapping("/{id}/items/{key}/explanation") suspend fun explain(caller: Caller, @PathVariable id: UUID, @PathVariable key: UUID, @RequestBody b: ExplainRequest) = reconciliations.explain(caller, id, key, b.text)
    @PostMapping("/{id}/closing") suspend fun close(caller: Caller, @PathVariable id: UUID, @RequestBody b: CloseReconciliationRequest) = reconciliations.close(caller, id, b.note, b.version)
    @GetMapping("/{id}/report")
    suspend fun report(caller: Caller, @PathVariable id: UUID): ResponseEntity<Flow<ByteArray>> = reconciliations.report(caller, id).let { (name, content) ->
        ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).body(content.map { it.encodeToByteArray() })
    }
}

@Component
@RunsIn(ProcessRole.JOBS)
class BackofficeSchedule(private val operations: OperationService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.backoffice.interval}")
    suspend fun drain() {
        try { operations.drain() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("back office step failed: {}", e.javaClass.name) }
    }
}
