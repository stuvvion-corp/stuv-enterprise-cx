package org.stuvvion.cx.operations.application

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.operations.domain.Entry
import org.stuvvion.cx.operations.domain.EntryKind
import org.stuvvion.cx.operations.domain.Holiday
import org.stuvvion.cx.operations.domain.Load
import org.stuvvion.cx.operations.domain.QueueVersion
import org.stuvvion.cx.operations.domain.WorkItem
import org.stuvvion.cx.operations.domain.WorkQueue
import org.stuvvion.cx.shared.domain.InstitutionScope

data class WorkItemView(val item: WorkItem, val queueName: String, val assigneeName: String?, val customerName: String?)
data class WorkItemDetail(val view: WorkItemView, val entries: List<Entry>)

/** Sin supervisar, una persona ve lo suyo, lo de sus colas y lo que ella creó. */
data class Viewer(val memberId: UUID, val email: String, val queueIds: Set<UUID>)

data class ItemFilter(
    val open: Boolean? = null, val queueId: UUID? = null, val assigneeId: UUID? = null, val unassigned: Boolean = false, val overdue: Boolean = false, val customers: Set<UUID>? = null,
)

/** Lo cerrado se cuenta en el periodo; lo abierto, ahora. [PersonTotals.quality] es el promedio de lo evaluado. [onTime] null = nada con plazo se cerró. */
data class QueueTotals(val queueId: UUID, val name: String, val open: Long, val unassigned: Long, val overdue: Long, val done: Long, val onTimePercent: Int?, val averageMinutes: Long?)
data class PersonTotals(val memberId: UUID, val name: String, val open: Long, val overdue: Long, val done: Long, val reviews: Long, val quality: Int?)
data class OperationsSummary(val queues: List<QueueTotals>, val people: List<PersonTotals>)

interface WorkQueueRepository {
    suspend fun all(tenantId: UUID): List<WorkQueue>
    suspend fun insert(tenantId: UUID, queue: WorkQueue)
    suspend fun update(tenantId: UUID, queue: WorkQueue): Boolean
    suspend fun appendVersion(tenantId: UUID, queue: WorkQueue, by: String, at: Instant)
    suspend fun versions(tenantId: UUID, id: UUID): List<QueueVersion>
    suspend fun holidays(tenantId: UUID): List<Holiday>
    suspend fun saveHoliday(tenantId: UUID, holiday: Holiday): Boolean
    suspend fun removeHoliday(tenantId: UUID, day: LocalDate): Boolean
}

interface WorkItemRepository {
    /** [viewer] null = todas las de [scope]. */
    suspend fun page(tenantId: UUID, scope: InstitutionScope, viewer: Viewer?, filter: ItemFilter, now: Instant, after: UUID?, limit: Int): List<WorkItemView>
    suspend fun find(tenantId: UUID, id: UUID): WorkItemView?
    /** Las que tratan de [subjectId]. */
    suspend fun about(tenantId: UUID, subjectId: UUID): List<WorkItemView>
    suspend fun lock(tenantId: UUID, id: UUID): WorkItem?
    suspend fun insert(tenantId: UUID, item: WorkItem)
    /** Se llama con la fila bloqueada. */
    suspend fun update(tenantId: UUID, item: WorkItem)
    suspend fun append(tenantId: UUID, itemId: UUID, kind: EntryKind, text: String, at: Instant, actor: String)
    suspend fun entries(tenantId: UUID, itemId: UUID): List<Entry>
    suspend fun hasEvidence(tenantId: UUID, itemId: UUID): Boolean

    /** Pone en fila los repartos de una cola, para no pasar del máximo por persona. */
    suspend fun lockQueue(tenantId: UUID, queueId: UUID)
    /** Sin responsable, las más urgentes primero. Bloquea las que devuelve y salta las que otra persona está tomando. */
    suspend fun lockUnassigned(tenantId: UUID, queueIds: Set<UUID>, limit: Int): List<WorkItem>
    /** Solo personas con acceso activo. */
    suspend fun loads(tenantId: UUID, queueId: UUID, memberIds: Set<UUID>): List<Load>
    /** Abiertas cuyo responsable no está entre [workers]. */
    suspend fun lockOrphans(tenantId: UUID, workers: Set<UUID>, limit: Int): List<WorkItem>
    /** Vencidas de las que todavía no se avisó. */
    suspend fun lockOverdue(tenantId: UUID, now: Instant, limit: Int): List<WorkItem>
    /** Espacios con tareas abiertas. Se consulta fuera de un tenant. */
    suspend fun tenantsWithOpenWork(): List<UUID>

    suspend fun queueTotals(tenantId: UUID, scope: InstitutionScope, since: Instant, now: Instant): List<QueueTotals>
    suspend fun personTotals(tenantId: UUID, scope: InstitutionScope, since: Instant, now: Instant): List<PersonTotals>
}
