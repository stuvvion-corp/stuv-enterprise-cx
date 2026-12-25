package org.stuvvion.cx.backoffice.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.backoffice.domain.CaseKind
import org.stuvvion.cx.backoffice.domain.ServiceCase
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.operations.api.NewTask
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

const val CASE = "service_case"

/** [queueId] = la cola que lo atiende: se crea una tarea con el responsable y el plazo de esa cola. */
data class CaseDraft(val customerId: UUID, val operationId: UUID?, val kind: CaseKind, val title: String, val detail: String?, val priority: Priority, val queueId: UUID?)

/** Reclamos y pedidos de los clientes, hasta su solución. */
class CaseService(
    private val cases: CaseRepository, private val operations: OperationRepository, private val customers: Customers, private val tasks: Tasks, private val institutions: Institutions,
    private val gate: AccessGate, private val journal: BackofficeJournal, private val clock: Clock,
) {
    suspend fun page(caller: Caller, filter: CaseFilter, customerId: UUID?, after: UUID?, limit: Int): List<CaseView> = gate.allowAny(caller, READERS) { actor ->
        val full = filter.copy(search = optionalText(filter.search, "Búsqueda", 160), customers = customerId?.let { customers.family(caller.tenantId, it) })
        cases.page(caller.tenantId, institutions.scope(caller, actor), full, after, limit.coerceIn(1, 200))
    }

    suspend fun detail(caller: Caller, id: UUID): CaseDetail = gate.allowAny(caller, READERS) { actor -> detail(caller, actor, id) }

    suspend fun open(caller: Caller, draft: CaseDraft): CaseDetail = gate.allow(caller, Permission.CASES_WORK) { actor ->
        val scope = institutions.scope(caller, actor)
        val customer = customers.find(caller.tenantId, draft.customerId)?.takeIf { scope.sees(it.institutionId) } ?: throw InvalidInputException("No existe ese cliente.")
        if (draft.operationId != null) {
            val operation = operations.find(caller.tenantId, draft.operationId)?.operation
            if (operation?.customerId == null || operation.customerId !in customers.family(caller.tenantId, customer.id)) throw InvalidInputException("Esa operación no es de este cliente.")
        }
        val base = ServiceCase(
            UUID.randomUUID(), customer.institutionId, cases.nextNumber(caller.tenantId), customer.id, draft.operationId, draft.kind, requiredText(draft.title, "Asunto", 120), longText(draft.detail), draft.priority, null, clock.instant(), actor.email,
        )
        val task = draft.queueId?.let {
            tasks.open(caller.tenantId, NewTask(base.institutionId, it, "Caso ${base.number}: ${base.title}", base.detail, base.priority, base.customerId, CASE, base.id, null, actor.email, caller.correlationId))
        }
        val case = base.copy(workItemId = task)
        cases.insert(caller.tenantId, case)
        cases.append(caller.tenantId, case.id, "Se abrió el caso", clock.instant(), actor.email)
        journal.record(caller, actor, "service_case.opened", CASE, case.id, null, mapOf("number" to case.number, "kind" to case.kind.name, "customerId" to case.customerId, "operationId" to case.operationId))
        publish(caller, actor, "CaseOpened", case, "Caso ${case.number}. ${case.title}")
        detail(caller, actor, case.id)
    }

    suspend fun note(caller: Caller, id: UUID, text: String): CaseDetail = changing(caller, id) { actor, case ->
        cases.append(caller.tenantId, case.id, longText(text) ?: throw InvalidInputException("Escribe la nota."), clock.instant(), actor.email)
    }

    /** Si su tarea sigue abierta, se completa con la misma respuesta. */
    suspend fun resolve(caller: Caller, id: UUID, resolution: String): CaseDetail = changing(caller, id) { actor, case ->
        val text = requiredText(resolution, "Solución", 500)
        case.workItemId?.let { tasks.finish(caller.tenantId, it, text, actor.email, caller.correlationId) }
        val closed = case.copy(resolution = text, closedAt = clock.instant(), closedBy = actor.email)
        cases.update(caller.tenantId, closed)
        cases.append(caller.tenantId, id, "Se resolvió: $text", clock.instant(), actor.email)
        journal.record(caller, actor, "service_case.resolved", CASE, id, null, mapOf("number" to case.number, "resolution" to text))
        publish(caller, actor, "CaseResolved", closed, "Caso ${case.number}. ${case.title}. Solución: $text")
    }

    // ---- interno ----
    private suspend fun publish(caller: Caller, actor: Actor, type: String, case: ServiceCase, detail: String) = journal.publish(
        caller.tenantId, type, case.id, case.institutionId, case.customerId, actor.email, caller.correlationId, detail,
        mapOf("number" to case.number, "kind" to case.kind.name, "title" to case.title, "priority" to case.priority.name, "resolution" to case.resolution),
    )

    private suspend fun changing(caller: Caller, id: UUID, change: suspend (Actor, ServiceCase) -> Unit): CaseDetail = gate.allow(caller, Permission.CASES_WORK) { actor ->
        val case = cases.lock(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw notFound()
        if (case.closedAt != null) throw ConflictException("El caso ya está resuelto. Si el cliente volvió, abre otro.")
        change(actor, case)
        detail(caller, actor, id)
    }

    private suspend fun detail(caller: Caller, actor: Actor, id: UUID): CaseDetail {
        val view = cases.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.case.institutionId) } ?: throw notFound()
        return CaseDetail(view, cases.entries(caller.tenantId, id), tasks.about(caller.tenantId, id))
    }

    private fun longText(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }?.also { if (it.length > 2000) throw InvalidInputException("El texto admite hasta 2000 caracteres.") }

    private companion object {
        val READERS = Reach.STAFF + Permission.CASES_WORK
        fun notFound() = NotFoundException("No existe ese caso.")
    }
}
