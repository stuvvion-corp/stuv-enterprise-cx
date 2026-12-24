package org.stuvvion.cx.workflow.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.workflow.domain.ApprovalStatus
import org.stuvvion.cx.workflow.domain.Outcome
import org.stuvvion.cx.workflow.domain.Run
import org.stuvvion.cx.workflow.domain.RunStatus

/** Ejecuciones y aprobaciones. */
class RunService(
    private val workflows: WorkflowRepository, private val runs: RunRepository, private val tasks: Tasks, private val institutions: Institutions, private val gate: AccessGate, private val audit: AuditTrail,
    private val clock: Clock,
) {
    suspend fun page(caller: Caller, workflowId: UUID?, status: RunStatus?, after: UUID?, limit: Int): List<RunView> = gate.allow(caller, Permission.WORKFLOWS_READ) { actor ->
        runs.page(caller.tenantId, institutions.scope(caller, actor), workflowId, status, after, limit.coerceIn(1, 200))
    }

    suspend fun detail(caller: Caller, id: UUID): RunDetail = gate.allow(caller, Permission.WORKFLOWS_READ) { actor -> load(caller, actor, id) }

    /** Detiene la ejecución y retira lo que tenía pedido. Lo ya hecho no se deshace. */
    suspend fun cancel(caller: Caller, id: UUID, reason: String): RunDetail = gate.allow(caller, Permission.WORKFLOWS_MANAGE) { actor ->
        val run = locked(caller, actor, id)
        if (run.status != RunStatus.RUNNING) throw ConflictException("La ejecución ya terminó.")
        val now = clock.instant()
        val why = requiredText(reason, "Motivo", 300)
        runs.closeApproval(caller.tenantId, id, ApprovalStatus.CANCELLED, now)
        run.workItemId?.let { tasks.withdraw(caller.tenantId, it, "Se detuvo el flujo que la pidió: $why", actor.email, caller.correlationId) }
        runs.update(caller.tenantId, run.copy(status = RunStatus.CANCELLED, wakeAt = null, endedAt = now))
        note(caller, actor, run, "workflow_run.cancelled", "Se detuvo: $why")
        load(caller, actor, id)
    }

    /** Repite el paso que falló, una vez corregida su causa. */
    suspend fun retry(caller: Caller, id: UUID): RunDetail = gate.allow(caller, Permission.WORKFLOWS_MANAGE) { actor ->
        val run = locked(caller, actor, id)
        if (run.status != RunStatus.FAILED) throw ConflictException("Solo se reintenta una ejecución que falló.")
        runs.update(caller.tenantId, run.copy(status = RunStatus.RUNNING, attempts = 0, error = null, wakeAt = clock.instant(), endedAt = null))
        note(caller, actor, run, "workflow_run.retried", "Se reintentó")
        load(caller, actor, id)
    }

    // ---- aprobaciones ----
    /** Pendientes o resueltas. Cada persona ve las que puede decidir. */
    suspend fun approvals(caller: Caller, pending: Boolean): List<ApprovalView> = gate.allow(caller, Permission.APPROVALS_DECIDE) { actor ->
        runs.approvals(caller.tenantId, institutions.scope(caller, actor), actor.memberId, pending, 200)
    }

    /** Nadie decide sobre lo que él mismo originó. */
    suspend fun decide(caller: Caller, id: UUID, approve: Boolean, note: String?) = gate.allow(caller, Permission.APPROVALS_DECIDE) { actor ->
        val found = runs.approval(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa aprobación.")
        if (found.approverIds.isNotEmpty() && actor.memberId !in found.approverIds) throw ForbiddenOperationException("Esta aprobación le corresponde a otra persona.")
        // Primero la ejecución, en el mismo orden que el motor.
        val run = runs.lock(caller.tenantId, found.runId)!!
        if (run.startedBy == actor.email) throw ForbiddenOperationException("No puedes decidir sobre algo que iniciaste tú.")
        val now = clock.instant()
        val text = if (approve) optionalText(note, "Nota", 300) else requiredText(note.orEmpty(), "Motivo", 300)
        val expired = found.dueAt != null && found.dueAt <= now
        val decided = found.copy(status = if (approve) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED, decidedAt = now, decidedBy = actor.email, note = text)
        if (expired || run.status != RunStatus.RUNNING || !runs.decide(caller.tenantId, decided)) throw ConflictException("La aprobación ya se resolvió o venció.")
        runs.update(caller.tenantId, run.copy(signal = if (approve) Outcome.NEXT else Outcome.OTHERWISE, wakeAt = now))
        note(caller, actor, run, if (approve) "workflow_approval.approved" else "workflow_approval.rejected", "${found.title}: " + (if (approve) "aprobado" else "rechazado") + (text?.let { ". $it" } ?: ""))
    }

    // ---- interno ----
    private suspend fun load(caller: Caller, actor: Actor, id: UUID): RunDetail {
        val view = runs.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.run.institutionId) } ?: throw NotFoundException("No existe esa ejecución.")
        return RunDetail(view, workflows.version(caller.tenantId, view.run.workflowId, view.run.number)!!.plan, runs.entries(caller.tenantId, id))
    }

    private suspend fun locked(caller: Caller, actor: Actor, id: UUID): Run =
        runs.lock(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa ejecución.")

    private suspend fun note(caller: Caller, actor: Actor, run: Run, action: String, text: String) {
        runs.append(caller.tenantId, run.id, run.step, text, clock.instant(), actor.email)
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "workflow_run", run.id.toString(), null, mapOf("workflowId" to run.workflowId, "text" to text)))
    }
}
