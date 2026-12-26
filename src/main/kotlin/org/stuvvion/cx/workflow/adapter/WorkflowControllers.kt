package org.stuvvion.cx.workflow.adapter

import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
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
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.workflow.application.RunService
import org.stuvvion.cx.workflow.application.WorkflowRunner
import org.stuvvion.cx.workflow.application.WorkflowService
import org.stuvvion.cx.workflow.domain.Outcome
import org.stuvvion.cx.workflow.domain.RunStatus
import org.stuvvion.cx.workflow.domain.WorkflowPlan

data class CreateWorkflowRequest(val name: String, val institutionId: UUID? = null, val plan: WorkflowPlan)
data class SaveWorkflowRequest(val name: String, val plan: WorkflowPlan, val version: Long)
data class PublishWorkflowRequest(val note: String, val version: Long)
data class ActivateWorkflowRequest(val active: Boolean, val version: Long)
data class RestoreWorkflowRequest(val number: Int, val version: Long)
data class SimulateRequest(val plan: WorkflowPlan, val facts: Map<String, String> = emptyMap(), val outcomes: Map<String, Outcome> = emptyMap())
data class StartWorkflowRequest(val customerId: UUID, val reason: String)
data class StartedRun(val runId: UUID)
data class StopRunRequest(val reason: String)
data class DecisionRequest(val approve: Boolean, val note: String? = null)

@RestController
@RequestMapping("/api/v1/workflows")
class WorkflowController(private val workflows: WorkflowService) {
    @GetMapping suspend fun all(caller: Caller) = workflows.all(caller)
    @GetMapping("/options") suspend fun options(caller: Caller) = workflows.options(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: CreateWorkflowRequest) = workflows.create(caller, b.name, b.institutionId, b.plan)
    @PostMapping("/simulation") suspend fun simulate(caller: Caller, @RequestBody b: SimulateRequest) = workflows.simulate(caller, b.plan, b.facts, b.outcomes)

    /** Los que una persona puede iniciar para ese cliente. */
    @GetMapping("/startable") suspend fun startable(caller: Caller, @RequestParam customerId: UUID) = workflows.startable(caller, customerId)

    @PutMapping("/{id}") suspend fun save(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveWorkflowRequest) = workflows.save(caller, id, b.name, b.plan, b.version)
    @GetMapping("/{id}/versions") suspend fun versions(caller: Caller, @PathVariable id: UUID) = workflows.versions(caller, id)
    @PostMapping("/{id}/publication") suspend fun publish(caller: Caller, @PathVariable id: UUID, @RequestBody b: PublishWorkflowRequest) = workflows.publish(caller, id, b.note, b.version)
    @PostMapping("/{id}/activation") suspend fun activate(caller: Caller, @PathVariable id: UUID, @RequestBody b: ActivateWorkflowRequest) = workflows.activate(caller, id, b.active, b.version)
    @PostMapping("/{id}/restoration") suspend fun restore(caller: Caller, @PathVariable id: UUID, @RequestBody b: RestoreWorkflowRequest) = workflows.restore(caller, id, b.number, b.version)

    @PostMapping("/{id}/runs") @ResponseStatus(HttpStatus.CREATED)
    suspend fun start(caller: Caller, @PathVariable id: UUID, @RequestBody b: StartWorkflowRequest) = StartedRun(workflows.start(caller, id, b.customerId, b.reason))
}

@RestController
@RequestMapping("/api/v1")
class WorkflowRunController(private val runs: RunService) {
    @GetMapping("/workflow-runs")
    suspend fun page(
        caller: Caller, @RequestParam(required = false) workflowId: UUID?, @RequestParam(required = false) status: RunStatus?, @RequestParam(required = false) after: UUID?,
        @RequestParam(defaultValue = "50") limit: Int,
    ) = runs.page(caller, workflowId, status, after, limit)

    @GetMapping("/workflow-runs/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = runs.detail(caller, id)
    @PostMapping("/workflow-runs/{id}/cancellation") suspend fun cancel(caller: Caller, @PathVariable id: UUID, @RequestBody b: StopRunRequest) = runs.cancel(caller, id, b.reason)
    @PostMapping("/workflow-runs/{id}/retry") suspend fun retry(caller: Caller, @PathVariable id: UUID) = runs.retry(caller, id)

    @GetMapping("/approvals") suspend fun approvals(caller: Caller, @RequestParam(defaultValue = "true") pending: Boolean) = runs.approvals(caller, pending)
    @PostMapping("/approvals/{id}/decision") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun decide(caller: Caller, @PathVariable id: UUID, @RequestBody b: DecisionRequest) = runs.decide(caller, id, b.approve, b.note)
}

@Component
@RunsIn(ProcessRole.JOBS)
class WorkflowSchedule(private val runner: WorkflowRunner) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.workflow.interval}")
    suspend fun advance() {
        try { runner.drain() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("workflow advance failed: {}", e.javaClass.name) }
    }
}
