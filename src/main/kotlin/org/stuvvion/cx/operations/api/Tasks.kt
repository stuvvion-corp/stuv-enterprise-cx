package org.stuvvion.cx.operations.api

import java.time.Instant
import java.util.UUID

/** De menor a mayor. */
enum class Priority { LOW, NORMAL, HIGH, URGENT }

/** [subjectType] y [subjectId] señalan de qué trata (una venta, una llamada…). [runId] = el flujo que la pide. [by] queda como quien la creó. */
data class NewTask(
    val institutionId: UUID?, val queueId: UUID, val title: String, val detail: String?, val priority: Priority, val customerId: UUID?,
    val subjectType: String?, val subjectId: UUID?, val runId: UUID?, val by: String, val correlationId: String,
)

/** Una tarea, vista desde el registro del que trata. [status]: OPEN, IN_PROGRESS, WAITING, DONE o CANCELLED. */
data class TaskRef(val id: UUID, val title: String, val queue: String, val assignee: String?, val status: String, val dueAt: Instant?, val result: String?)

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Tasks {
    /** Colas activas, por id. */
    suspend fun queues(tenantId: UUID): Map<UUID, String>
    /** Crea la tarea y, si la cola reparte sola, la asigna. Falla si la cola no está activa. */
    suspend fun open(tenantId: UUID, task: NewTask): UUID
    /** Sube la prioridad o la pasa a otra cola. false si ya estaba cerrada. */
    suspend fun escalate(tenantId: UUID, taskId: UUID, priority: Priority?, queueId: UUID?, reason: String, by: String): Boolean
    /** Cancela la tarea si sigue abierta. */
    suspend fun withdraw(tenantId: UUID, taskId: UUID, reason: String, by: String, correlationId: String)
    /** Completa la tarea si sigue abierta. Falla si a su cola le falta una evidencia. */
    suspend fun finish(tenantId: UUID, taskId: UUID, result: String, by: String, correlationId: String)
    /** Las tareas que tratan de [subjectId], las abiertas primero. */
    suspend fun about(tenantId: UUID, subjectId: UUID): List<TaskRef>
}
