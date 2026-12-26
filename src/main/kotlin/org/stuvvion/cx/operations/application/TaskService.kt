package org.stuvvion.cx.operations.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.operations.api.NewTask
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.api.TaskRef
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.operations.domain.Distribution
import org.stuvvion.cx.operations.domain.EntryKind
import org.stuvvion.cx.operations.domain.ItemStatus
import org.stuvvion.cx.operations.domain.QueuePlan
import org.stuvvion.cx.operations.domain.WorkCalendar
import org.stuvvion.cx.operations.domain.WorkItem
import org.stuvvion.cx.operations.domain.WorkQueue
import org.stuvvion.cx.operations.domain.pick
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Lo que escribe una persona al crear una tarea. [dueAt] sustituye al plazo de la cola. */
data class TaskDraft(
    val queueId: UUID, val title: String, val detail: String?, val priority: Priority, val customerId: UUID?, val institutionId: UUID?, val assigneeId: UUID?, val dueAt: Instant?,
)

/** Cómo debe quedar una tarea tras el cambio de quien supervisa. [assigneeId] null = sin responsable: si la cola reparte sola, le toca a alguien. */
data class TaskChange(val queueId: UUID, val priority: Priority, val assigneeId: UUID?, val version: Long)

class TaskService(
    private val items: WorkItemRepository, private val queues: WorkQueueRepository, private val workforce: WorkforceRepository, private val customers: Customers, private val institutions: Institutions, private val directory: Directory,
    private val region: RegionalPolicy, private val gate: AccessGate, private val notices: Notices, private val audit: AuditTrail, private val events: EventPublisher, private val tx: TenantTransaction, private val clock: Clock,
) : Tasks {
    // ---- consulta ----
    suspend fun page(caller: Caller, filter: ItemFilter, mine: Boolean, customerId: UUID?, after: UUID?, limit: Int): List<WorkItemView> = gate.allowAny(caller, USERS) { actor ->
        val full = filter.copy(assigneeId = if (mine) actor.memberId else filter.assigneeId, customers = customerId?.let { customers.family(caller.tenantId, it) })
        items.page(caller.tenantId, institutions.scope(caller, actor), viewer(caller, actor), full, clock.instant(), after, limit.coerceIn(1, 200))
    }

    suspend fun detail(caller: Caller, id: UUID): WorkItemDetail = gate.allowAny(caller, USERS) { actor -> reachable(caller, actor, id); reload(caller, id) }

    suspend fun summary(caller: Caller, days: Int): OperationsSummary = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        if (days !in 1..366) throw InvalidInputException("El periodo va de 1 a 366 días.")
        val now = clock.instant()
        val scope = institutions.scope(caller, actor)
        val since = now - Duration.ofDays(days.toLong())
        OperationsSummary(items.queueTotals(caller.tenantId, scope, since, now), items.personTotals(caller.tenantId, scope, since, now))
    }

    // ---- personas ----
    suspend fun create(caller: Caller, draft: TaskDraft): WorkItemDetail = gate.allowAny(caller, USERS) { actor ->
        val customer = draft.customerId?.let { id ->
            customers.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe ese cliente.")
        }
        val institutionId = if (customer != null) customer.institutionId else draft.institutionId.also { institutions.requireUsable(caller, actor, it) }
        if (draft.assigneeId != null && draft.assigneeId != actor.memberId && !actor.supervises) throw ForbiddenOperationException("Solo quien supervisa puede asignar tareas a otras personas.")
        draft.assigneeId?.let { requireWorker(caller.tenantId, it, institutionId) }
        if (draft.dueAt != null && draft.dueAt <= clock.instant()) throw InvalidInputException("La fecha límite ya pasó.")
        val task = NewTask(institutionId, draft.queueId, draft.title, draft.detail, draft.priority, customer?.id, null, null, null, actor.email, caller.correlationId)
        val id = insert(caller.tenantId, task, draft.assigneeId, draft.dueAt)
        if (draft.assigneeId != null && draft.assigneeId != actor.memberId) notices.tell(caller.tenantId, setOf(draft.assigneeId), "${actor.displayName} te asignó «${draft.title.trim()}»", NoticeSubject("task", id))
        record(caller, actor, "task.created", id, null, mapOf("queueId" to draft.queueId, "priority" to draft.priority.name, "customerId" to customer?.id))
        reload(caller, id)
    }

    /** Toma una tarea libre de una de sus colas. */
    suspend fun take(caller: Caller, id: UUID): WorkItemDetail = gate.allow(caller, Permission.TASKS_WORK) { actor ->
        val (item, queue) = locked(caller, actor, id)
        if (item.assigneeId != null) throw ConflictException("Otra persona ya tiene esa tarea.")
        if (actor.memberId !in queue.plan.memberIds) throw ForbiddenOperationException("No trabajas en esa cola.")
        assign(caller.tenantId, item, queue, actor.memberId, "La tomó ${actor.displayName}", actor.email)
        reload(caller, id)
    }

    /** Toma la más urgente de sus colas; null si no hay ninguna libre. */
    suspend fun takeNext(caller: Caller): WorkItemDetail? = gate.allow(caller, Permission.TASKS_WORK) { actor ->
        val mine = queues.all(caller.tenantId).filter { actor.memberId in it.plan.memberIds }.associateBy { it.id }
        val scope = institutions.scope(caller, actor)
        val item = items.lockUnassigned(caller.tenantId, mine.keys, BATCH).firstOrNull { scope.sees(it.institutionId) } ?: return@allow null
        assign(caller.tenantId, item, mine.getValue(item.queueId), actor.memberId, "La tomó ${actor.displayName}", actor.email)
        reload(caller, item.id)
    }

    suspend fun start(caller: Caller, id: UUID): WorkItemDetail = own(caller, id) { actor, item, queue ->
        val now = clock.instant()
        when (item.status) {
            ItemStatus.OPEN -> change(caller.tenantId, item.copy(status = ItemStatus.IN_PROGRESS), "Se empezó", actor.email)
            ItemStatus.WAITING -> change(caller.tenantId, item.resumed(now, calendar(caller.tenantId, queue)), "Se retomó", actor.email)
            else -> throw ConflictException("La tarea ya está en curso.")
        }
    }

    /** Detiene el plazo mientras se espera algo de fuera. */
    suspend fun wait(caller: Caller, id: UUID, reason: String): WorkItemDetail = own(caller, id) { actor, item, queue ->
        if (item.status == ItemStatus.WAITING) throw ConflictException("La tarea ya está en espera.")
        change(caller.tenantId, item.paused(clock.instant(), calendar(caller.tenantId, queue)), "En espera: ${requiredText(reason, "Motivo", 300)}", actor.email)
    }

    suspend fun complete(caller: Caller, id: UUID, result: String): WorkItemDetail = own(caller, id) { actor, item, queue ->
        val text = requiredText(result, "Resultado", 500)
        done(caller.tenantId, item, queue, text, actor.email, caller.correlationId)
        record(caller, actor, "task.completed", id, null, mapOf("result" to text))
    }

    /** Puede hacerlo quien supervisa o quien la creó. */
    suspend fun cancel(caller: Caller, id: UUID, reason: String): WorkItemDetail = gate.allowAny(caller, USERS) { actor ->
        val (item, queue) = locked(caller, actor, id)
        if (!actor.supervises && item.createdBy != actor.email) throw ForbiddenOperationException("Solo puede cancelarla quien supervisa o quien la creó.")
        val text = requiredText(reason, "Motivo", 500)
        close(caller.tenantId, item, queue, ItemStatus.CANCELLED, text, actor.email, caller.correlationId)
        record(caller, actor, "task.cancelled", id, null, mapOf("reason" to text))
        reload(caller, id)
    }

    /** Una nota o una evidencia: qué se hizo, un número de comprobante o un enlace al documento. */
    suspend fun annotate(caller: Caller, id: UUID, evidence: Boolean, text: String): WorkItemDetail = gate.allowAny(caller, USERS) { actor ->
        locked(caller, actor, id)
        items.append(caller.tenantId, id, if (evidence) EntryKind.EVIDENCE else EntryKind.NOTE, longText(text, "Texto") ?: throw InvalidInputException("Escribe el texto."), clock.instant(), actor.email)
        reload(caller, id)
    }

    suspend fun change(caller: Caller, id: UUID, change: TaskChange): WorkItemDetail = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        val (before, _) = locked(caller, actor, id)
        if (before.version != change.version) throw staleVersion()
        val queue = queue(caller.tenantId, change.queueId, active = change.queueId != before.queueId)
        val texts = mutableListOf<String>()
        var after = before
        if (change.queueId != before.queueId) { after = after.copy(queueId = change.queueId); texts += "Pasó a la cola «${queue.plan.name}»" }
        if (change.priority != before.priority) { after = after.copy(priority = change.priority); texts += "Prioridad ${label(change.priority)}" }
        if (change.assigneeId != before.assigneeId) {
            change.assigneeId?.let { requireWorker(caller.tenantId, it, before.institutionId) }
            after = after.assignedTo(change.assigneeId, clock.instant(), calendar(caller.tenantId, queue))
            texts += if (change.assigneeId == null) "Quedó sin responsable" else "Se asignó a ${name(caller.tenantId, change.assigneeId)}"
        }
        if (texts.isNotEmpty()) {
            change(caller.tenantId, after, texts.joinToString(". "), actor.email)
            if (change.assigneeId != null && change.assigneeId != before.assigneeId && change.assigneeId != actor.memberId) notices.tell(caller.tenantId, setOf(change.assigneeId), "${actor.displayName} te asignó «${before.title}»", NoticeSubject("task", id))
            record(caller, actor, "task.changed", id, snapshot(before), snapshot(after))
            distribute(caller.tenantId, queue)
        }
        reload(caller, id)
    }

    // ---- para otros contextos ----
    override suspend fun queues(tenantId: UUID) = queues.all(tenantId).filter { it.plan.active }.associate { it.id to it.plan.name }

    override suspend fun open(tenantId: UUID, task: NewTask): UUID = insert(tenantId, task, null, null)

    override suspend fun escalate(tenantId: UUID, taskId: UUID, priority: Priority?, queueId: UUID?, reason: String, by: String): Boolean {
        val item = items.lock(tenantId, taskId)?.takeIf { !it.status.closed } ?: return false
        val moving = queueId != null && queueId != item.queueId
        val queue = queue(tenantId, queueId ?: item.queueId, active = moving)
        val raised = maxOf(item.priority, priority ?: item.priority)
        var after = item.copy(priority = raised, queueId = queue.id)
        // En la cola nueva la atiende otra persona.
        if (moving) after = after.assignedTo(null, clock.instant(), calendar(tenantId, queue))
        change(tenantId, after, listOfNotNull("Se escaló: $reason", "cola «${queue.plan.name}»".takeIf { moving }, "prioridad ${label(raised)}".takeIf { raised != item.priority }).joinToString(". "), by)
        if (moving) distribute(tenantId, queue)
        return true
    }

    override suspend fun withdraw(tenantId: UUID, taskId: UUID, reason: String, by: String, correlationId: String) {
        val item = items.lock(tenantId, taskId)?.takeIf { !it.status.closed } ?: return
        close(tenantId, item, queue(tenantId, item.queueId), ItemStatus.CANCELLED, reason, by, correlationId)
    }

    override suspend fun finish(tenantId: UUID, taskId: UUID, result: String, by: String, correlationId: String) {
        val item = items.lock(tenantId, taskId)?.takeIf { !it.status.closed } ?: return
        done(tenantId, item, queue(tenantId, item.queueId), result, by, correlationId)
    }

    override suspend fun about(tenantId: UUID, subjectId: UUID) =
        items.about(tenantId, subjectId).map { v -> TaskRef(v.item.id, v.item.title, v.queueName, v.assigneeName, v.item.status.name, v.item.dueAt, v.item.result) }

    // ---- periódico ----
    /** Libera lo de quien ya no puede trabajar, reparte lo pendiente y avisa de lo vencido. Cada espacio en su transacción: el fallo de uno no detiene a los demás. */
    suspend fun sweep() {
        var failure: Exception? = null
        for (tenant in items.tenantsWithOpenWork()) try {
            tx.inTenant(tenant) { sweep(tenant) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        failure?.let { throw it }
    }

    private suspend fun sweep(tenantId: UUID) {
        val all = queues.all(tenantId).associateBy { it.id }
        val workers = directory.peopleWith(tenantId, Permission.TASKS_WORK).map { it.id }.toSet()
        for (item in items.lockOrphans(tenantId, workers, BATCH)) {
            change(tenantId, item.assignedTo(null, clock.instant(), calendar(tenantId, all.getValue(item.queueId))), "Quedó sin responsable: la persona ya no puede recibir tareas", SYSTEM)
        }
        all.values.forEach { distribute(tenantId, it) }
        for (item in items.lockOverdue(tenantId, clock.instant(), BATCH)) overdue(tenantId, item, all.getValue(item.queueId))
    }

    private suspend fun overdue(tenantId: UUID, item: WorkItem, queue: WorkQueue) {
        val now = clock.instant()
        val target = queue.plan.escalateTo?.takeIf { it != item.assigneeId && it !in absent(tenantId) && canWork(tenantId, it, item.institutionId) }
        var after = item.copy(overdueAt = now)
        if (target != null) after = after.assignedTo(target, now, calendar(tenantId, queue))
        change(tenantId, after, "Venció el plazo" + if (target == null) "" else ". Pasó a ${name(tenantId, target)}", SYSTEM)
        after.assigneeId?.let { notices.tell(tenantId, setOf(it), "Venció el plazo de «${item.title}»", NoticeSubject("task", item.id)) }
        publish(tenantId, "WorkItemOverdue", after, queue, item.title, SYSTEM, UUID.randomUUID().toString())
    }

    // ---- interno ----
    private suspend fun insert(tenantId: UUID, task: NewTask, assigneeId: UUID?, dueAt: Instant?): UUID {
        val queue = queue(tenantId, task.queueId, active = true)
        val now = clock.instant()
        val item = WorkItem(
            UUID.randomUUID(), task.institutionId, queue.id, requiredText(task.title, "Título", 160), longText(task.detail, "Detalle"), task.priority, ItemStatus.OPEN,
            assigneeId, now.takeIf { assigneeId != null }, task.customerId, task.subjectType, task.subjectId, task.runId,
            dueAt ?: queue.plan.slaMinutes?.let { calendar(tenantId, queue).after(now, it) }, null, null, null, now, task.by, null, 1,
        )
        items.insert(tenantId, item)
        items.append(tenantId, item.id, EntryKind.CHANGE, "Se creó en «${queue.plan.name}»" + if (assigneeId == null) "" else " para ${name(tenantId, assigneeId)}", now, task.by)
        publish(tenantId, "WorkItemCreated", item, queue, item.title, task.by, task.correlationId)
        if (assigneeId == null) distribute(tenantId, queue)
        return item.id
    }

    private suspend fun distribute(tenantId: UUID, queue: WorkQueue) {
        if (queue.plan.distribution == Distribution.MANUAL || queue.plan.memberIds.isEmpty()) return
        items.lockQueue(tenantId, queue.id)
        val present = present(tenantId, queue.plan)
        for (item in items.lockUnassigned(tenantId, setOf(queue.id), BATCH)) {
            val able = present.filter { canWork(tenantId, it, item.institutionId) }.toSet()
            val chosen = queue.plan.pick(items.loads(tenantId, queue.id, able)) ?: continue
            assign(tenantId, item, queue, chosen, "Se repartió a ${name(tenantId, chosen)}", SYSTEM)
        }
    }

    /** A quién se le puede repartir ahora: nadie recibe trabajo en sus días de ausencia. */
    private suspend fun present(tenantId: UUID, plan: QueuePlan): Set<UUID> {
        val free = plan.memberIds - absent(tenantId)
        return if (plan.onShiftOnly) free intersect workforce.onShift(tenantId, clock.instant()) else free
    }

    private suspend fun absent(tenantId: UUID) = workforce.absent(tenantId, LocalDate.ofInstant(clock.instant(), ZoneId.of(region.timezone())))

    private suspend fun assign(tenantId: UUID, item: WorkItem, queue: WorkQueue, memberId: UUID, text: String, by: String) =
        change(tenantId, item.assignedTo(memberId, clock.instant(), calendar(tenantId, queue)), text, by)

    private suspend fun change(tenantId: UUID, item: WorkItem, text: String, by: String) {
        items.update(tenantId, item)
        items.append(tenantId, item.id, EntryKind.CHANGE, text, clock.instant(), by)
    }

    private suspend fun done(tenantId: UUID, item: WorkItem, queue: WorkQueue, result: String, by: String, correlationId: String) {
        if (queue.plan.evidenceRequired && !items.hasEvidence(tenantId, item.id)) throw ConflictException("La cola «${queue.plan.name}» exige registrar una evidencia antes de completar la tarea.")
        // Si estaba en espera, el plazo vuelve a contar: así se sabe si se cumplió.
        close(tenantId, item.resumed(clock.instant(), calendar(tenantId, queue)), queue, ItemStatus.DONE, result, by, correlationId)
    }

    private suspend fun close(tenantId: UUID, item: WorkItem, queue: WorkQueue, status: ItemStatus, result: String, by: String, correlationId: String) {
        val closed = item.closed(status, result, clock.instant())
        change(tenantId, closed, if (status == ItemStatus.DONE) "Se completó: $result" else "Se canceló: $result", by)
        publish(tenantId, if (status == ItemStatus.DONE) "WorkItemCompleted" else "WorkItemCancelled", closed, queue, "${item.title}. ${if (status == ItemStatus.DONE) "Resultado" else "Motivo"}: $result", by, correlationId)
        distribute(tenantId, queue)
    }

    private suspend fun publish(tenantId: UUID, type: String, item: WorkItem, queue: WorkQueue, detail: String, by: String, correlationId: String) = events.publish(
        DomainEvent(
            tenantId, type, item.id, by, correlationId,
            mapOf("customerId" to item.customerId, "institutionId" to item.institutionId, "runId" to item.runId, "detail" to detail, "queue" to queue.plan.name, "title" to item.title, "priority" to item.priority.name, "result" to item.result),
        ),
    )

    private suspend fun own(caller: Caller, id: UUID, step: suspend (Actor, WorkItem, WorkQueue) -> Unit): WorkItemDetail = gate.allow(caller, Permission.TASKS_WORK) { actor ->
        val (item, queue) = locked(caller, actor, id)
        if (item.assigneeId != actor.memberId) throw ConflictException("La tarea no está a tu nombre.")
        step(actor, item, queue)
        reload(caller, id)
    }

    private suspend fun locked(caller: Caller, actor: Actor, id: UUID): Pair<WorkItem, WorkQueue> {
        val item = items.lock(caller.tenantId, id) ?: throw NotFoundException("No existe esa tarea.")
        requireVisible(caller, actor, item)
        if (item.status.closed) throw ConflictException("La tarea ya está cerrada.")
        return item to queue(caller.tenantId, item.queueId)
    }

    /** Dentro de una transacción ya autorizada. */
    internal suspend fun reachable(caller: Caller, actor: Actor, id: UUID): WorkItem = (items.find(caller.tenantId, id)?.item ?: throw NotFoundException("No existe esa tarea.")).also { requireVisible(caller, actor, it) }

    private suspend fun requireVisible(caller: Caller, actor: Actor, item: WorkItem) {
        val viewer = viewer(caller, actor)
        val involved = viewer == null || item.assigneeId == viewer.memberId || item.createdBy == viewer.email || item.queueId in viewer.queueIds
        if (!involved || !institutions.scope(caller, actor).sees(item.institutionId)) throw NotFoundException("No existe esa tarea.")
    }

    private suspend fun viewer(caller: Caller, actor: Actor): Viewer? =
        if (actor.supervises) null else Viewer(actor.memberId, actor.email, queues.all(caller.tenantId).filter { actor.memberId in it.plan.memberIds }.map { it.id }.toSet())

    private suspend fun requireWorker(tenantId: UUID, memberId: UUID, institutionId: UUID?) {
        if (!canWork(tenantId, memberId, institutionId)) throw InvalidInputException("Esa persona no puede recibir esta tarea.")
    }

    private suspend fun canWork(tenantId: UUID, memberId: UUID, institutionId: UUID?) =
        Permission.TASKS_WORK in directory.permissionsOf(tenantId, memberId).orEmpty() && institutions.sees(tenantId, memberId, institutionId)

    private suspend fun queue(tenantId: UUID, id: UUID, active: Boolean = false): WorkQueue =
        queues.all(tenantId).find { it.id == id && (it.plan.active || !active) } ?: throw InvalidInputException("La cola de trabajo no existe o está inactiva.")

    private suspend fun calendar(tenantId: UUID, queue: WorkQueue) = WorkCalendar(queue.plan.hours, queues.holidays(tenantId).map { it.day }.toSet(), ZoneId.of(region.timezone()))

    private suspend fun name(tenantId: UUID, memberId: UUID) = directory.peopleWith(tenantId, Permission.TASKS_WORK).find { it.id == memberId }?.name ?: "otra persona"

    private suspend fun reload(caller: Caller, id: UUID) = WorkItemDetail(items.find(caller.tenantId, id)!!, items.entries(caller.tenantId, id))

    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, before: Map<String, Any?>?, after: Map<String, Any?>?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "task", id.toString(), before, after))

    private fun snapshot(i: WorkItem) = mapOf("queueId" to i.queueId, "priority" to i.priority.name, "assigneeId" to i.assigneeId, "status" to i.status.name)

    private val Actor.supervises get() = Permission.TASKS_SUPERVISE in permissions

    private fun label(p: Priority) = when (p) { Priority.LOW -> "baja"; Priority.NORMAL -> "normal"; Priority.HIGH -> "alta"; Priority.URGENT -> "urgente" }

    /** Admite varias líneas. */
    private fun longText(value: String?, field: String): String? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (text.length > 2000) throw InvalidInputException("$field: máximo 2000 caracteres.")
        return text
    }

    private companion object {
        val USERS = setOf(Permission.TASKS_WORK, Permission.TASKS_SUPERVISE)
        const val SYSTEM = "sistema"
        const val BATCH = 100
    }
}
