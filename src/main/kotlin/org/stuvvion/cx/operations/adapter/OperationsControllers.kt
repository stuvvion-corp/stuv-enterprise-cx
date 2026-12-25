package org.stuvvion.cx.operations.adapter

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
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
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.application.ItemFilter
import org.stuvvion.cx.operations.application.QueueService
import org.stuvvion.cx.operations.application.TaskChange
import org.stuvvion.cx.operations.application.TaskDraft
import org.stuvvion.cx.operations.application.TaskService
import org.stuvvion.cx.operations.application.WorkItemDetail
import org.stuvvion.cx.operations.domain.QueuePlan
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.domain.Caller

data class SaveWorkQueueRequest(val plan: QueuePlan, val version: Long)
data class HolidayRequest(val day: LocalDate, val name: String)
data class CreateTaskRequest(
    val queueId: UUID, val title: String, val detail: String? = null, val priority: Priority = Priority.NORMAL, val customerId: UUID? = null, val institutionId: UUID? = null, val assigneeId: UUID? = null,
    val dueAt: Instant? = null,
)
data class ChangeTaskRequest(val queueId: UUID, val priority: Priority, val assigneeId: UUID? = null, val version: Long)
data class TaskTextRequest(val text: String)
data class TaskNoteRequest(val text: String, val evidence: Boolean = false)

@RestController
@RequestMapping("/api/v1/operations")
class WorkQueueController(private val queues: QueueService) {
    @GetMapping("/queues") suspend fun all(caller: Caller) = queues.all(caller)
    @PostMapping("/queues") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody plan: QueuePlan) = queues.create(caller, plan)
    @PutMapping("/queues/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveWorkQueueRequest) = queues.update(caller, id, b.plan, b.version)
    @GetMapping("/queues/{id}/versions") suspend fun versions(caller: Caller, @PathVariable id: UUID) = queues.versions(caller, id)
    @GetMapping("/people") suspend fun people(caller: Caller) = queues.people(caller)
    @GetMapping("/holidays") suspend fun holidays(caller: Caller) = queues.holidays(caller)
    @PostMapping("/holidays") @ResponseStatus(HttpStatus.CREATED) suspend fun addHoliday(caller: Caller, @RequestBody b: HolidayRequest) = queues.addHoliday(caller, b.day, b.name)
    @DeleteMapping("/holidays/{day}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun removeHoliday(caller: Caller, @PathVariable day: LocalDate) = queues.removeHoliday(caller, day)
}

@RestController
@RequestMapping("/api/v1/tasks")
class TaskController(private val tasks: TaskService) {
    @GetMapping
    suspend fun page(
        caller: Caller, @RequestParam(defaultValue = "false") mine: Boolean, @RequestParam(required = false) open: Boolean?, @RequestParam(required = false) queueId: UUID?,
        @RequestParam(required = false) assigneeId: UUID?, @RequestParam(defaultValue = "false") unassigned: Boolean, @RequestParam(defaultValue = "false") overdue: Boolean,
        @RequestParam(required = false) customerId: UUID?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = tasks.page(caller, ItemFilter(open, queueId, assigneeId, unassigned, overdue), mine, customerId, after, limit)

    @GetMapping("/summary") suspend fun summary(caller: Caller, @RequestParam(defaultValue = "30") days: Int) = tasks.summary(caller, days)
    @GetMapping("/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = tasks.detail(caller, id)

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody b: CreateTaskRequest) = tasks.create(caller, TaskDraft(b.queueId, b.title, b.detail, b.priority, b.customerId, b.institutionId, b.assigneeId, b.dueAt))

    /** 204 si no hay ninguna libre. */
    @PostMapping("/next") suspend fun next(caller: Caller): ResponseEntity<WorkItemDetail> = tasks.takeNext(caller)?.let { ResponseEntity.ok(it) } ?: ResponseEntity.noContent().build()

    @PutMapping("/{id}") suspend fun change(caller: Caller, @PathVariable id: UUID, @RequestBody b: ChangeTaskRequest) = tasks.change(caller, id, TaskChange(b.queueId, b.priority, b.assigneeId, b.version))
    @PostMapping("/{id}/take") suspend fun take(caller: Caller, @PathVariable id: UUID) = tasks.take(caller, id)
    @PostMapping("/{id}/start") suspend fun start(caller: Caller, @PathVariable id: UUID) = tasks.start(caller, id)
    @PostMapping("/{id}/wait") suspend fun wait(caller: Caller, @PathVariable id: UUID, @RequestBody b: TaskTextRequest) = tasks.wait(caller, id, b.text)
    @PostMapping("/{id}/completion") suspend fun complete(caller: Caller, @PathVariable id: UUID, @RequestBody b: TaskTextRequest) = tasks.complete(caller, id, b.text)
    @PostMapping("/{id}/cancellation") suspend fun cancel(caller: Caller, @PathVariable id: UUID, @RequestBody b: TaskTextRequest) = tasks.cancel(caller, id, b.text)
    @PostMapping("/{id}/notes") suspend fun annotate(caller: Caller, @PathVariable id: UUID, @RequestBody b: TaskNoteRequest) = tasks.annotate(caller, id, b.evidence, b.text)
}

@Component
@RunsIn(ProcessRole.JOBS)
class OperationsSchedule(private val tasks: TaskService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.operations.sweep-interval}")
    suspend fun sweep() {
        try { tasks.sweep() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("operations sweep failed: {}", e.javaClass.name) }
    }
}
