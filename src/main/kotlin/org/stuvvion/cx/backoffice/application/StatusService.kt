package org.stuvvion.cx.backoffice.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.backoffice.domain.Commercial
import org.stuvvion.cx.backoffice.domain.Milestone
import org.stuvvion.cx.backoffice.domain.OperationStatus
import org.stuvvion.cx.backoffice.domain.StatusPlan
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** Los estados de cada espacio y a cuál de ellos equivale lo que escribe cada banco. */
class StatusService(
    private val statuses: StatusRepository, private val institutions: Institutions, private val approvals: ApprovalPolicy, private val gate: AccessGate, private val journal: BackofficeJournal, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<OperationStatus> = gate.allowAny(caller, Reach.STAFF) { statuses.all(caller.tenantId) }

    /** Un punto de partida que después se ajusta. Solo si el espacio no tiene ningún estado. */
    suspend fun createSuggested(caller: Caller): List<OperationStatus> = gate.allow(caller, Permission.BACKOFFICE_STATUSES) { actor ->
        if (statuses.all(caller.tenantId).isNotEmpty()) throw ConflictException("Ya hay estados de operación.")
        listOf(
            StatusPlan("Ingresada"), StatusPlan("Aprobada", Milestone.APPROVED), StatusPlan("Entregada", Milestone.DELIVERED), StatusPlan("Devuelta", Milestone.RETURNED),
            StatusPlan("Activada", Milestone.ACTIVATED, Commercial.WON), StatusPlan("Rechazada", Milestone.REJECTED, Commercial.LOST, closes = true), StatusPlan("Cancelada", Milestone.CANCELLED, Commercial.LOST, closes = true),
        ).forEachIndexed { i, plan -> insert(caller, actor, plan.copy(position = i + 1)) }
        statuses.all(caller.tenantId)
    }

    suspend fun create(caller: Caller, plan: StatusPlan): OperationStatus = gate.allow(caller, Permission.BACKOFFICE_STATUSES) { actor -> insert(caller, actor, plan) }

    /** Vale desde ahora: lo ya registrado no se vuelve a calcular. */
    suspend fun update(caller: Caller, id: UUID, plan: StatusPlan, version: Long): OperationStatus = gate.allow(caller, Permission.BACKOFFICE_STATUSES) { actor ->
        val all = statuses.all(caller.tenantId)
        val before = all.find { it.id == id } ?: throw NotFoundException("No existe ese estado.")
        val after = OperationStatus(id, unique(plan, all - before).checked(all.map { it.id }.toSet()), version)
        if (!statuses.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "operation_status.updated", "operation_status", id, snapshot(before.plan), snapshot(after.plan))
        after.copy(version = version + 1)
    }

    /** Cómo llama cada banco a sus estados. Primero, los que esperan una decisión. */
    suspend fun bankStatuses(caller: Caller): List<BankStatusView> = gate.allowAny(caller, Reach.STAFF) { actor -> statuses.bankStatuses(caller.tenantId, institutions.scope(caller, actor)) }

    /** Dice a qué estado equivale. Si el espacio exige una segunda persona, queda propuesto hasta que otra elija el mismo. */
    suspend fun map(caller: Caller, id: UUID, statusId: UUID, version: Long): BankStatusView = gate.allow(caller, Permission.BACKOFFICE_STATUSES) { actor ->
        val scope = institutions.scope(caller, actor)
        val before = statuses.bankStatus(caller.tenantId, id)?.takeIf { scope.sees(it.institutionId) } ?: throw NotFoundException("No existe ese estado del banco.")
        val chosen = statuses.all(caller.tenantId).find { it.id == statusId && it.plan.active } ?: throw InvalidInputException("El estado no existe o está inactivo.")
        val confirmed = !approvals.secondPersonRequired() || (before.proposedId == statusId && before.proposedBy != actor.memberId)
        if (!confirmed && before.proposedId == statusId) throw ConflictException("Ya lo propusiste. Falta que lo confirme otra persona.")
        val after = if (confirmed) before.copy(statusId = statusId, proposedId = null, proposedBy = null, proposedEmail = null, decidedEmail = actor.email, decidedAt = clock.instant(), version = version)
        else before.copy(proposedId = statusId, proposedBy = actor.memberId, proposedEmail = actor.email, version = version)
        if (!statuses.update(caller.tenantId, after)) throw staleVersion()
        journal.record(
            caller, actor, if (confirmed) "bank_status.mapped" else "bank_status.proposed", "bank_status", id, mapOf("bankStatus" to before.original, "statusId" to before.statusId),
            mapOf("statusId" to statusId, "status" to chosen.plan.name, "proposedBy" to before.proposedEmail),
        )
        statuses.bankStatuses(caller.tenantId, scope).first { it.status.id == id }
    }

    private suspend fun insert(caller: Caller, actor: Actor, plan: StatusPlan): OperationStatus {
        val all = statuses.all(caller.tenantId)
        if (all.size >= 100) throw ConflictException("Máximo 100 estados.")
        val status = OperationStatus(UUID.randomUUID(), unique(plan, all).checked(all.map { it.id }.toSet()), 1)
        statuses.insert(caller.tenantId, status)
        journal.record(caller, actor, "operation_status.created", "operation_status", status.id, null, snapshot(status.plan))
        return status
    }

    private fun unique(plan: StatusPlan, others: List<OperationStatus>) = plan.also { if (others.any { it.plan.name.equals(plan.name.trim(), ignoreCase = true) }) throw ConflictException("Ya hay un estado con ese nombre.") }

    private fun snapshot(p: StatusPlan) =
        mapOf("name" to p.name, "milestone" to p.milestone.name, "commercial" to p.commercial.name, "position" to p.position, "closes" to p.closes, "next" to p.next.map { it.toString() }.sorted(), "active" to p.active)
}
