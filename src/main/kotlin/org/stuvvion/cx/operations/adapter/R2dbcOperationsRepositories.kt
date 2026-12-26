package org.stuvvion.cx.operations.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.api.WorkCalendar
import org.stuvvion.cx.operations.application.ItemFilter
import org.stuvvion.cx.operations.application.PersonTotals
import org.stuvvion.cx.operations.application.QueueTotals
import org.stuvvion.cx.operations.application.Viewer
import org.stuvvion.cx.operations.application.WorkItemRepository
import org.stuvvion.cx.operations.application.WorkItemView
import org.stuvvion.cx.operations.application.WorkQueueRepository
import org.stuvvion.cx.operations.domain.Entry
import org.stuvvion.cx.operations.domain.EntryKind
import org.stuvvion.cx.operations.domain.Holiday
import org.stuvvion.cx.operations.domain.ItemStatus
import org.stuvvion.cx.operations.domain.Load
import org.stuvvion.cx.operations.domain.QueuePlan
import org.stuvvion.cx.operations.domain.QueueVersion
import org.stuvvion.cx.operations.domain.WorkItem
import org.stuvvion.cx.operations.domain.WorkQueue
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcWorkQueueRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : WorkQueueRepository, WorkCalendar {
    override suspend fun all(tenantId: UUID): List<WorkQueue> = db.sql("SELECT * FROM work_queue WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId)
        .map { r -> WorkQueue(r.uuid("id"), r.plan(), r.long("version")) }.flow().toList()

    override suspend fun insert(tenantId: UUID, queue: WorkQueue) = db.sql("INSERT INTO work_queue (id, tenant_id, name, plan, active) VALUES (:id, :tenant, :name, :plan, :active)")
        .bind("id", queue.id).bind("tenant", tenantId).bindPlan(queue.plan).await()

    override suspend fun update(tenantId: UUID, queue: WorkQueue): Boolean =
        db.sql("UPDATE work_queue SET name = :name, plan = :plan, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bindPlan(queue.plan).bind("tenant", tenantId).bind("id", queue.id).bind("version", queue.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun appendVersion(tenantId: UUID, queue: WorkQueue, by: String, at: Instant) =
        db.sql("INSERT INTO work_queue_version (tenant_id, queue_id, version, plan, created_by, created_at) VALUES (:tenant, :id, :version, :plan, :by, :at)")
            .bind("tenant", tenantId).bind("id", queue.id).bind("version", queue.version).bind("plan", mapper.toJson(queue.plan)).bind("by", by).bind("at", at.utc()).await()

    override suspend fun versions(tenantId: UUID, id: UUID): List<QueueVersion> =
        db.sql("SELECT * FROM work_queue_version WHERE tenant_id = :tenant AND queue_id = :id ORDER BY version DESC").bind("tenant", tenantId).bind("id", id)
            .map { r -> QueueVersion(r.long("version"), r.plan(), r.text("created_by"), r.instant("created_at")) }.flow().toList()

    override suspend fun holidays(tenantId: UUID): List<Holiday> = db.sql("SELECT * FROM work_holiday WHERE tenant_id = :tenant ORDER BY day").bind("tenant", tenantId)
        .map { r -> Holiday(r.dateOrNull("day")!!, r.text("name")) }.flow().toList()

    override suspend fun closedDays(tenantId: UUID) = holidays(tenantId).map { it.day }.toSet()

    override suspend fun saveHoliday(tenantId: UUID, holiday: Holiday): Boolean =
        db.sql("INSERT INTO work_holiday (tenant_id, day, name) VALUES (:tenant, :day, :name) ON CONFLICT DO NOTHING").bind("tenant", tenantId).bind("day", holiday.day).bind("name", holiday.name)
            .fetch().awaitRowsUpdated() == 1L

    override suspend fun removeHoliday(tenantId: UUID, day: LocalDate): Boolean =
        db.sql("DELETE FROM work_holiday WHERE tenant_id = :tenant AND day = :day").bind("tenant", tenantId).bind("day", day).fetch().awaitRowsUpdated() == 1L

    private fun Readable.plan() = mapper.readValue(get("plan", Json::class.java)!!.asString(), QueuePlan::class.java)
    private fun DatabaseClient.GenericExecuteSpec.bindPlan(p: QueuePlan) = bind("name", p.name).bind("plan", mapper.toJson(p)).bind("active", p.active)
}

@Repository
class R2dbcWorkItemRepository(private val db: DatabaseClient, private val search: TenantSearch) : WorkItemRepository {
    override suspend fun page(tenantId: UUID, scope: InstitutionScope, viewer: Viewer?, filter: ItemFilter, now: Instant, after: UUID?, limit: Int): List<WorkItemView> = db.sql(
        """$VIEW WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")}
           AND (:all OR t.assignee_id = :viewer OR t.created_by = :email OR t.queue_id = ANY(:queues))
           AND (:open::boolean IS NULL OR (t.closed_at IS NULL) = :open) AND (:queue::uuid IS NULL OR t.queue_id = :queue) AND (:assignee::uuid IS NULL OR t.assignee_id = :assignee)
           AND (NOT :unassigned OR (t.assignee_id IS NULL AND t.closed_at IS NULL)) AND (NOT :overdue OR (t.closed_at IS NULL AND t.due_at <= :now))
           AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (:after::uuid IS NULL OR ($ORDER) > (SELECT ${ORDER.replace("t.", "a.")} FROM work_item a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY $ORDER LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("all", viewer == null).bindOrNull("viewer", viewer?.memberId).bindOrNull("email", viewer?.email)
        .bind("queues", viewer?.queueIds.orEmpty().toTypedArray()).bindOrNull("open", filter.open).bindOrNull("queue", filter.queueId).bindOrNull("assignee", filter.assigneeId)
        .bind("unassigned", filter.unassigned).bind("overdue", filter.overdue).bind("now", now.utc())
        .let { q -> filter.customers?.let { q.bind("customers", it.toTypedArray()) } ?: q.bindNull("customers", Array<UUID>::class.java) }
        .bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): WorkItemView? =
        db.sql("$VIEW WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun about(tenantId: UUID, subjectId: UUID): List<WorkItemView> =
        db.sql("$VIEW WHERE t.tenant_id = :tenant AND t.subject_id = :subject ORDER BY $ORDER LIMIT 50").bind("tenant", tenantId).bind("subject", subjectId).map { r -> r.toView() }.flow().toList()

    override suspend fun lock(tenantId: UUID, id: UUID): WorkItem? =
        db.sql("SELECT * FROM work_item WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toItem() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, item: WorkItem) = db.sql(
        """INSERT INTO work_item (id, tenant_id, institution_id, queue_id, title, detail, priority, status, assignee_id, assigned_at, customer_id, subject_type, subject_id, run_id, due_at, created_at, created_by)
           VALUES (:id, :tenant, :institution, :queue, :title, :detail, :priority, :status, :assignee, :assigned, :customer, :subjectType, :subject, :run, :due, :at, :by)""",
    ).bind("id", item.id).bind("tenant", tenantId).bindOrNull("institution", item.institutionId).bind("queue", item.queueId).bind("title", item.title).bindOrNull("detail", item.detail)
        .bind("priority", item.priority.name).bind("status", item.status.name).bindOrNull("assignee", item.assigneeId).bindOrNull<OffsetDateTime>("assigned", item.assignedAt?.utc())
        .bindOrNull("customer", item.customerId).bindOrNull("subjectType", item.subjectType).bindOrNull("subject", item.subjectId).bindOrNull("run", item.runId)
        .bindOrNull<OffsetDateTime>("due", item.dueAt?.utc()).bind("at", item.createdAt.utc()).bind("by", item.createdBy).await()

    override suspend fun update(tenantId: UUID, item: WorkItem) = db.sql(
        """UPDATE work_item SET queue_id = :queue, priority = :priority, status = :status, assignee_id = :assignee, assigned_at = :assigned, due_at = :due, sla_left = :left, overdue_at = :overdue,
           result = :result, closed_at = :closed, version = version + 1 WHERE tenant_id = :tenant AND id = :id""",
    ).bind("queue", item.queueId).bind("priority", item.priority.name).bind("status", item.status.name).bindOrNull("assignee", item.assigneeId).bindOrNull<OffsetDateTime>("assigned", item.assignedAt?.utc())
        .bindOrNull<OffsetDateTime>("due", item.dueAt?.utc()).bindOrNull("left", item.slaLeft).bindOrNull<OffsetDateTime>("overdue", item.overdueAt?.utc()).bindOrNull("result", item.result)
        .bindOrNull<OffsetDateTime>("closed", item.closedAt?.utc()).bind("tenant", tenantId).bind("id", item.id).await()

    override suspend fun append(tenantId: UUID, itemId: UUID, kind: EntryKind, text: String, at: Instant, actor: String) =
        db.sql("INSERT INTO work_item_entry (tenant_id, item_id, kind, text, at, actor) VALUES (:tenant, :item, :kind, :text, :at, :actor)")
            .bind("tenant", tenantId).bind("item", itemId).bind("kind", kind.name).bind("text", text).bind("at", at.utc()).bind("actor", actor).await()

    override suspend fun entries(tenantId: UUID, itemId: UUID): List<Entry> = db.sql("SELECT * FROM work_item_entry WHERE tenant_id = :tenant AND item_id = :item ORDER BY seq").bind("tenant", tenantId).bind("item", itemId)
        .map { r -> Entry(r.long("seq"), EntryKind.valueOf(r.text("kind")), r.text("text"), r.instant("at"), r.text("actor")) }.flow().toList()

    override suspend fun hasEvidence(tenantId: UUID, itemId: UUID): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM work_item_entry WHERE tenant_id = :tenant AND item_id = :item AND kind = 'EVIDENCE') AS found").bind("tenant", tenantId).bind("item", itemId).map { r -> r.bool("found") }.awaitOne()

    override suspend fun lockQueue(tenantId: UUID, queueId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "work-queue:$queueId").fetch().awaitRowsUpdated()
    }

    override suspend fun lockUnassigned(tenantId: UUID, queueIds: Set<UUID>, limit: Int): List<WorkItem> = db.sql(
        """SELECT * FROM work_item t WHERE t.tenant_id = :tenant AND t.queue_id = ANY(:queues) AND t.assignee_id IS NULL AND t.closed_at IS NULL
           ORDER BY $RANK, coalesce(t.due_at, 'infinity'::timestamptz), t.created_at, t.id LIMIT :limit FOR UPDATE SKIP LOCKED""",
    ).bind("tenant", tenantId).bind("queues", queueIds.toTypedArray()).bind("limit", limit).map { r -> r.toItem() }.flow().toList()

    override suspend fun loads(tenantId: UUID, queueId: UUID, memberIds: Set<UUID>): List<Load> = db.sql(
        """SELECT m.id, count(t.id) FILTER (WHERE t.closed_at IS NULL)::int AS open, max(t.assigned_at) AS last FROM member m
           LEFT JOIN work_item t ON t.tenant_id = m.tenant_id AND t.assignee_id = m.id AND t.queue_id = :queue
           WHERE m.tenant_id = :tenant AND m.status = 'ACTIVE' AND m.id = ANY(:members) GROUP BY m.id""",
    ).bind("tenant", tenantId).bind("queue", queueId).bind("members", memberIds.toTypedArray()).map { r -> Load(r.uuid("id"), r.int("open"), r.instantOrNull("last")) }.flow().toList()

    override suspend fun lockOrphans(tenantId: UUID, workers: Set<UUID>, limit: Int): List<WorkItem> = db.sql(
        "SELECT * FROM work_item WHERE tenant_id = :tenant AND closed_at IS NULL AND assignee_id IS NOT NULL AND assignee_id <> ALL(:workers) ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED",
    ).bind("tenant", tenantId).bind("workers", workers.toTypedArray()).bind("limit", limit).map { r -> r.toItem() }.flow().toList()

    override suspend fun lockOverdue(tenantId: UUID, now: Instant, limit: Int): List<WorkItem> = db.sql(
        "SELECT * FROM work_item WHERE tenant_id = :tenant AND closed_at IS NULL AND overdue_at IS NULL AND due_at <= :now ORDER BY due_at, id LIMIT :limit FOR UPDATE SKIP LOCKED",
    ).bind("tenant", tenantId).bind("now", now.utc()).bind("limit", limit).map { r -> r.toItem() }.flow().toList()

    override suspend fun tenantsWithOpenWork(): List<UUID> = search.withWork("tenants_with_open_work()")

    override suspend fun queueTotals(tenantId: UUID, scope: InstitutionScope, since: Instant, now: Instant): List<QueueTotals> = db.sql(
        """SELECT q.id, q.name, count(t.id) FILTER (WHERE t.closed_at IS NULL) AS open, count(t.id) FILTER (WHERE t.closed_at IS NULL AND t.assignee_id IS NULL) AS unassigned,
           count(t.id) FILTER (WHERE t.closed_at IS NULL AND t.due_at <= :now) AS overdue, count(t.id) FILTER (WHERE $DONE) AS done,
           (100 * count(t.id) FILTER (WHERE $DONE AND t.closed_at <= t.due_at) / nullif(count(t.id) FILTER (WHERE $DONE AND t.due_at IS NOT NULL), 0))::int AS on_time,
           (extract(epoch FROM avg(t.closed_at - t.created_at) FILTER (WHERE $DONE)) / 60)::int AS minutes
           FROM work_queue q LEFT JOIN work_item t ON t.tenant_id = q.tenant_id AND t.queue_id = q.id AND ${inScope("t.institution_id")}
           WHERE q.tenant_id = :tenant GROUP BY q.id, q.name, q.active HAVING q.active OR count(t.id) FILTER (WHERE t.closed_at IS NULL OR $DONE) > 0 ORDER BY lower(q.name)""",
    ).bind("tenant", tenantId).bindScope(scope).bind("since", since.utc()).bind("now", now.utc()).map { r ->
        QueueTotals(r.uuid("id"), r.text("name"), r.long("open"), r.long("unassigned"), r.long("overdue"), r.long("done"), r.intOrNull("on_time"), r.intOrNull("minutes")?.toLong())
    }.flow().toList()

    override suspend fun personTotals(tenantId: UUID, scope: InstitutionScope, since: Instant, now: Instant): List<PersonTotals> = db.sql(
        """SELECT m.id, m.display_name, count(*) FILTER (WHERE t.closed_at IS NULL) AS open, count(*) FILTER (WHERE t.closed_at IS NULL AND t.due_at <= :now) AS overdue, count(*) FILTER (WHERE $DONE) AS done,
           count(r.score) FILTER (WHERE $DONE) AS reviews, (avg(r.score) FILTER (WHERE $DONE))::int AS quality
           FROM work_item t JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.assignee_id LEFT JOIN work_review r ON r.tenant_id = t.tenant_id AND r.item_id = t.id
           WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (t.closed_at IS NULL OR $DONE) GROUP BY m.id, m.display_name ORDER BY open DESC, lower(m.display_name), m.id""",
    ).bind("tenant", tenantId).bindScope(scope).bind("since", since.utc()).bind("now", now.utc())
        .map { r -> PersonTotals(r.uuid("id"), r.text("display_name"), r.long("open"), r.long("overdue"), r.long("done"), r.long("reviews"), r.intOrNull("quality")) }.flow().toList()

    private fun Readable.toView() = WorkItemView(toItem(), text("queue_name"), textOrNull("assignee_name"), textOrNull("customer_name"))

    private fun Readable.toItem() = WorkItem(
        uuid("id"), uuidOrNull("institution_id"), uuid("queue_id"), text("title"), textOrNull("detail"), Priority.valueOf(text("priority")), ItemStatus.valueOf(text("status")),
        uuidOrNull("assignee_id"), instantOrNull("assigned_at"), uuidOrNull("customer_id"), textOrNull("subject_type"), uuidOrNull("subject_id"), uuidOrNull("run_id"),
        instantOrNull("due_at"), intOrNull("sla_left"), instantOrNull("overdue_at"), textOrNull("result"), instant("created_at"), text("created_by"), instantOrNull("closed_at"), long("version"),
    )

    private companion object {
        const val RANK = "array_position(ARRAY['URGENT','HIGH','NORMAL','LOW'], t.priority)"
        /** Abiertas primero, por prioridad y plazo; después las cerradas, de la más reciente a la más antigua. */
        const val ORDER = "t.closed_at IS NOT NULL, coalesce(-extract(epoch FROM t.closed_at), 0), $RANK, coalesce(t.due_at, 'infinity'::timestamptz), t.id"
        const val DONE = "t.status = 'DONE' AND t.closed_at >= :since"
        /** El nombre es el de la ficha vigente si la del cliente se unió a otra. */
        const val VIEW = """SELECT t.*, q.name AS queue_name, m.display_name AS assignee_name, c.name AS customer_name FROM work_item t
            JOIN work_queue q ON q.tenant_id = t.tenant_id AND q.id = t.queue_id LEFT JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.assignee_id
            LEFT JOIN customer cf ON cf.tenant_id = t.tenant_id AND cf.id = t.customer_id LEFT JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END"""
    }
}
