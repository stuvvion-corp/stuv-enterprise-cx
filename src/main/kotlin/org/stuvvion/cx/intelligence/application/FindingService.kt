package org.stuvvion.cx.intelligence.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.intelligence.domain.Area
import org.stuvvion.cx.intelligence.domain.Finding
import org.stuvvion.cx.intelligence.domain.FindingKind
import org.stuvvion.cx.intelligence.domain.FindingStatus
import org.stuvvion.cx.operations.api.NewTask
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Tarea que se abre al aceptar. */
data class FollowUp(val queueId: UUID, val priority: Priority = Priority.NORMAL)

/** Lo que una persona hace con un hallazgo. Aceptarlo deja constancia y, si se pide, abre una tarea: nada más cambia solo. */
class FindingService(private val findings: FindingRepository, private val tasks: Tasks, private val institutions: Institutions, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock) {
    suspend fun page(caller: Caller, area: Area?, status: FindingStatus?, after: UUID?, limit: Int): List<Finding> = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor ->
        findings.page(caller.tenantId, institutions.scope(caller, actor), kinds(actor).filter { area == null || it.area == area }.toSet(), status, after, limit.coerceIn(1, 200))
    }

    suspend fun find(caller: Caller, id: UUID): Finding = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor -> visible(caller, actor, id) }

    /** Colas donde se puede abrir la tarea. */
    suspend fun queues(caller: Caller): Map<UUID, String> = gate.allow(caller, Permission.INTELLIGENCE_DECIDE) { tasks.queues(caller.tenantId) }

    suspend fun accept(caller: Caller, id: UUID, note: String?, followUp: FollowUp?, version: Long): Finding = decide(caller, id, version, "finding.accepted") { actor, finding ->
        val task = followUp?.let {
            if (it.queueId !in tasks.queues(caller.tenantId)) throw InvalidInputException("No existe esa cola activa.")
            val seen = finding.seen
            tasks.open(caller.tenantId, NewTask(seen.institutionId, it.queueId, seen.title.take(120), "${seen.detail}\n${seen.advice}", it.priority, null, "finding", id, null, actor.email, caller.correlationId))
        }
        finding.close(FindingStatus.ACCEPTED, optionalText(note, "Nota", 500), task, actor.email, clock.instant())
    }

    suspend fun dismiss(caller: Caller, id: UUID, reason: String, version: Long): Finding = decide(caller, id, version, "finding.dismissed") { actor, finding ->
        finding.close(FindingStatus.DISMISSED, requiredText(reason, "Motivo", 500), null, actor.email, clock.instant())
    }

    private suspend fun decide(caller: Caller, id: UUID, version: Long, action: String, step: suspend (Actor, Finding) -> Finding): Finding = gate.allow(caller, Permission.INTELLIGENCE_DECIDE) { actor ->
        val finding = visible(caller, actor, id)
        if (finding.version != version) throw staleVersion()
        val closed = step(actor, finding)
        if (!findings.update(caller.tenantId, closed)) throw staleVersion()
        audit.record(
            AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "finding", id.toString(), after = mapOf("kind" to finding.seen.kind.name, "title" to finding.seen.title, "note" to closed.note, "taskId" to closed.taskId)),
        )
        closed.copy(version = version + 1)
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Finding =
        findings.find(caller.tenantId, id)?.takeIf { it.seen.kind in kinds(actor) && institutions.scope(caller, actor).sees(it.seen.institutionId) } ?: throw NotFoundException("No existe ese hallazgo.")

    private fun kinds(actor: Actor) = FindingKind.entries.filter { it.area.openTo(actor.permissions) }
}
