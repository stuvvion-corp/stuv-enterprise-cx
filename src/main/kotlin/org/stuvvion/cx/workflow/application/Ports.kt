package org.stuvvion.cx.workflow.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.workflow.domain.Approval
import org.stuvvion.cx.workflow.domain.ApprovalStatus
import org.stuvvion.cx.workflow.domain.PublishedVersion
import org.stuvvion.cx.workflow.domain.Run
import org.stuvvion.cx.workflow.domain.RunEntry
import org.stuvvion.cx.workflow.domain.RunStatus
import org.stuvvion.cx.workflow.domain.Workflow
import org.stuvvion.cx.workflow.domain.WorkflowPlan

data class RunView(val run: Run, val workflowName: String, val customerName: String?)
data class RunDetail(val view: RunView, val plan: WorkflowPlan, val entries: List<RunEntry>)
data class ApprovalView(val approval: Approval, val workflowName: String, val customerName: String?, val startedBy: String, val facts: Map<String, String>)
/** Lo que rige de un flujo activo. */
data class LiveWorkflow(val id: UUID, val institutionId: UUID?, val name: String, val number: Int, val plan: WorkflowPlan)

interface WorkflowRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<Workflow>
    suspend fun find(tenantId: UUID, id: UUID): Workflow?
    suspend fun insert(tenantId: UUID, workflow: Workflow)
    /** false si cambió desde que se leyó. */
    suspend fun update(tenantId: UUID, workflow: Workflow): Boolean
    suspend fun append(tenantId: UUID, id: UUID, version: PublishedVersion)
    suspend fun versions(tenantId: UUID, id: UUID): List<PublishedVersion>
    suspend fun version(tenantId: UUID, id: UUID, number: Int): PublishedVersion?
    /** Flujos activos que inicia ese hecho en esa institución, con la versión que regía en [at]: un evento se procesa un poco después de ocurrir. */
    suspend fun live(tenantId: UUID, trigger: String, institutionId: UUID?, at: Instant): List<LiveWorkflow>

    /** Próximo inicio por calendario; null = ninguno. */
    suspend fun setTimer(tenantId: UUID, id: UUID, at: Instant?)
    /** El siguiente que ya toca, bloqueado para que otra réplica no lo tome. */
    suspend fun dueTimer(tenantId: UUID, now: Instant): UUID?
    /** Espacios con inicios que ya tocan. Se consulta fuera de un tenant. */
    suspend fun tenantsWithDueTimers(): List<UUID>
}

interface RunRepository {
    suspend fun page(tenantId: UUID, scope: InstitutionScope, workflowId: UUID?, status: RunStatus?, after: UUID?, limit: Int): List<RunView>
    suspend fun find(tenantId: UUID, id: UUID): RunView?
    suspend fun lock(tenantId: UUID, id: UUID): Run?
    /** false si ese evento ya había iniciado el flujo. */
    suspend fun insert(tenantId: UUID, run: Run): Boolean
    /** Se llama con la fila bloqueada. */
    suspend fun update(tenantId: UUID, run: Run)
    suspend fun append(tenantId: UUID, runId: UUID, step: String?, text: String, at: Instant, actor: String)
    suspend fun entries(tenantId: UUID, runId: UUID): List<RunEntry>

    /** La siguiente que debe avanzar, bloqueada para que otra réplica no la tome. */
    suspend fun lockDue(tenantId: UUID, now: Instant): Run?
    suspend fun lockWaitingFor(tenantId: UUID, workItemId: UUID): Run?
    /** Espacios con ejecuciones por avanzar. Se consulta fuera de un tenant. */
    suspend fun tenantsWithDueRuns(): List<UUID>

    suspend fun insert(tenantId: UUID, approval: Approval)
    /** Resuelve la aprobación pendiente de la ejecución, si la hay. */
    suspend fun closeApproval(tenantId: UUID, runId: UUID, status: ApprovalStatus, at: Instant)
    /** false si ya estaba resuelta. */
    suspend fun decide(tenantId: UUID, approval: Approval): Boolean
    suspend fun approval(tenantId: UUID, id: UUID): Approval?
    /** Las que puede decidir [memberId]. Pendientes, las más antiguas primero; resueltas, las más recientes primero. */
    suspend fun approvals(tenantId: UUID, scope: InstitutionScope, memberId: UUID, pending: Boolean, limit: Int): List<ApprovalView>
}
