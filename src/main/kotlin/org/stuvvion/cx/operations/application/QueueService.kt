package org.stuvvion.cx.operations.application

import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.operations.domain.Holiday
import org.stuvvion.cx.operations.domain.QueuePlan
import org.stuvvion.cx.operations.domain.QueueVersion
import org.stuvvion.cx.operations.domain.WorkQueue
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Colas de trabajo y feriados. Una cola no se borra: se desactiva y termina lo que tenga. */
class QueueService(private val queues: WorkQueueRepository, private val directory: Directory, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock) {
    suspend fun all(caller: Caller): List<WorkQueue> = gate.allowAny(caller, READERS) { queues.all(caller.tenantId) }

    /** Quienes pueden recibir tareas. */
    suspend fun people(caller: Caller): List<PersonRef> = gate.allowAny(caller, READERS) { directory.peopleWith(caller.tenantId, Permission.TASKS_WORK) }

    suspend fun create(caller: Caller, plan: QueuePlan): WorkQueue = gate.allow(caller, Permission.TASKS_MANAGE) { actor ->
        val queue = WorkQueue(UUID.randomUUID(), checked(caller, plan, null), 1)
        queues.insert(caller.tenantId, queue)
        saved(caller, actor, queue, null)
    }

    /** Restaurar una versión anterior es guardar otra vez su plan. */
    suspend fun update(caller: Caller, id: UUID, plan: QueuePlan, version: Long): WorkQueue = gate.allow(caller, Permission.TASKS_MANAGE) { actor ->
        val before = queues.all(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa cola.")
        val after = WorkQueue(id, checked(caller, plan, before.plan), version)
        if (!queues.update(caller.tenantId, after)) throw staleVersion()
        saved(caller, actor, after.copy(version = version + 1), before)
    }

    suspend fun versions(caller: Caller, id: UUID): List<QueueVersion> = gate.allow(caller, Permission.TASKS_MANAGE) { queues.versions(caller.tenantId, id).ifEmpty { throw NotFoundException("No existe esa cola.") } }

    suspend fun holidays(caller: Caller): List<Holiday> = gate.allowAny(caller, READERS) { queues.holidays(caller.tenantId) }

    /** Los plazos ya calculados no cambian. */
    suspend fun addHoliday(caller: Caller, day: LocalDate, name: String): Holiday = gate.allow(caller, Permission.TASKS_MANAGE) { actor ->
        val holiday = Holiday(day, requiredText(name, "Nombre", 80))
        if (!queues.saveHoliday(caller.tenantId, holiday)) throw ConflictException("Ese día ya está registrado como feriado.")
        record(caller, actor, "work_holiday.added", "work_holiday", day.toString(), null, mapOf("name" to holiday.name))
        holiday
    }

    suspend fun removeHoliday(caller: Caller, day: LocalDate) = gate.allow(caller, Permission.TASKS_MANAGE) { actor ->
        if (!queues.removeHoliday(caller.tenantId, day)) throw NotFoundException("Ese día no está registrado como feriado.")
        record(caller, actor, "work_holiday.removed", "work_holiday", day.toString(), null, null)
    }

    /** Quien perdió el permiso sale de la cola al guardarla; añadir a alguien sin permiso es un error. */
    private suspend fun checked(caller: Caller, plan: QueuePlan, before: QueuePlan?): QueuePlan {
        val workers = directory.peopleWith(caller.tenantId, Permission.TASKS_WORK).map { it.id }.toSet()
        val people = plan.memberIds + setOfNotNull(plan.escalateTo)
        val known = workers + before?.memberIds.orEmpty() + setOfNotNull(before?.escalateTo)
        if ((people - known).isNotEmpty()) throw InvalidInputException("Alguna de las personas no puede recibir tareas. Revisa su rol.")
        return plan.checked().copy(memberIds = plan.memberIds intersect workers, escalateTo = plan.escalateTo?.takeIf { it in workers })
    }

    private suspend fun saved(caller: Caller, actor: Actor, queue: WorkQueue, before: WorkQueue?): WorkQueue {
        queues.appendVersion(caller.tenantId, queue, actor.email, clock.instant())
        record(
            caller, actor, if (before == null) "work_queue.created" else "work_queue.updated", "work_queue", queue.id.toString(),
            before?.let { mapOf("name" to it.plan.name, "version" to it.version) }, mapOf("name" to queue.plan.name, "version" to queue.version),
        )
        return queue
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: String, before: Map<String, Any?>?, after: Map<String, Any?>?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id, before, after))

    private companion object { val READERS = setOf(Permission.TASKS_WORK, Permission.TASKS_SUPERVISE, Permission.TASKS_MANAGE, Permission.WORKFLOWS_MANAGE) }
}
