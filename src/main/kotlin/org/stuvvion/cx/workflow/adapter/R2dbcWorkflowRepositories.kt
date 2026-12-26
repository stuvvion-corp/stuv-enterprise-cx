package org.stuvvion.cx.workflow.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.adapter.uuids
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.workflow.application.ApprovalView
import org.stuvvion.cx.workflow.application.LiveWorkflow
import org.stuvvion.cx.workflow.application.RunRepository
import org.stuvvion.cx.workflow.application.RunView
import org.stuvvion.cx.workflow.application.WorkflowRepository
import org.stuvvion.cx.workflow.domain.Approval
import org.stuvvion.cx.workflow.domain.ApprovalStatus
import org.stuvvion.cx.workflow.domain.Outcome
import org.stuvvion.cx.workflow.domain.PublishedVersion
import org.stuvvion.cx.workflow.domain.Run
import org.stuvvion.cx.workflow.domain.RunEntry
import org.stuvvion.cx.workflow.domain.RunStatus
import org.stuvvion.cx.workflow.domain.Workflow
import org.stuvvion.cx.workflow.domain.WorkflowPlan
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

private fun Readable.plan(name: String, mapper: JsonMapper) = mapper.readValue(get(name, Json::class.java)!!.asString(), WorkflowPlan::class.java)

@Repository
class R2dbcWorkflowRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : WorkflowRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<Workflow> =
        db.sql("SELECT * FROM workflow WHERE tenant_id = :tenant AND ${inScope("institution_id")} ORDER BY active DESC, lower(name)").bind("tenant", tenantId).bindScope(scope).map { r -> r.toWorkflow() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): Workflow? =
        db.sql("SELECT * FROM workflow WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toWorkflow() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, workflow: Workflow) = db.sql("INSERT INTO workflow (id, tenant_id, institution_id, name, draft, drafted_by) VALUES (:id, :tenant, :institution, :name, :draft, :by)")
        .bind("id", workflow.id).bind("tenant", tenantId).bindOrNull("institution", workflow.institutionId).bind("name", workflow.name).bind("draft", mapper.toJson(workflow.plan)).bind("by", workflow.draftedBy).await()

    override suspend fun update(tenantId: UUID, workflow: Workflow): Boolean = db.sql(
        """UPDATE workflow SET name = :name, draft = :draft, drafted_by = :by, published = :published, active = :active, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("name", workflow.name).bind("draft", mapper.toJson(workflow.plan)).bind("by", workflow.draftedBy).bindOrNull("published", workflow.published)
        .bind("active", workflow.active).bind("tenant", tenantId).bind("id", workflow.id).bind("version", workflow.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun append(tenantId: UUID, id: UUID, version: PublishedVersion) = db.sql(
        """INSERT INTO workflow_version (tenant_id, workflow_id, number, plan, drafted_by, published_by, published_at, note)
           VALUES (:tenant, :id, :number, :plan, :drafted, :published, :at, :note)""",
    ).bind("tenant", tenantId).bind("id", id).bind("number", version.number).bind("plan", mapper.toJson(version.plan)).bind("drafted", version.draftedBy).bind("published", version.publishedBy)
        .bind("at", version.publishedAt.utc()).bind("note", version.note).await()

    override suspend fun versions(tenantId: UUID, id: UUID): List<PublishedVersion> =
        db.sql("SELECT * FROM workflow_version WHERE tenant_id = :tenant AND workflow_id = :id ORDER BY number DESC").bind("tenant", tenantId).bind("id", id).map { r -> r.toVersion() }.flow().toList()

    override suspend fun version(tenantId: UUID, id: UUID, number: Int): PublishedVersion? =
        db.sql("SELECT * FROM workflow_version WHERE tenant_id = :tenant AND workflow_id = :id AND number = :number").bind("tenant", tenantId).bind("id", id).bind("number", number)
            .map { r -> r.toVersion() }.awaitSingleOrNull()

    override suspend fun live(tenantId: UUID, trigger: String, institutionId: UUID?, at: Instant): List<LiveWorkflow> = db.sql(
        """SELECT w.id, w.institution_id, w.name, v.number, v.plan FROM workflow w
           JOIN LATERAL (SELECT number, plan FROM workflow_version WHERE tenant_id = w.tenant_id AND workflow_id = w.id AND published_at <= :at ORDER BY number DESC LIMIT 1) v ON true
           WHERE w.tenant_id = :tenant AND w.active AND v.plan->>'trigger' = :trigger AND (w.institution_id IS NULL OR w.institution_id = :institution) ORDER BY lower(w.name)""",
    ).bind("tenant", tenantId).bind("trigger", trigger).bind("at", at.utc()).bindOrNull("institution", institutionId)
        .map { r -> LiveWorkflow(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.int("number"), r.plan("plan", mapper)) }.flow().toList()

    override suspend fun setTimer(tenantId: UUID, id: UUID, at: Instant?) =
        if (at == null) db.sql("DELETE FROM workflow_timer WHERE tenant_id = :tenant AND workflow_id = :id").bind("tenant", tenantId).bind("id", id).await()
        else db.sql("INSERT INTO workflow_timer (tenant_id, workflow_id, next_at) VALUES (:tenant, :id, :at) ON CONFLICT (tenant_id, workflow_id) DO UPDATE SET next_at = EXCLUDED.next_at")
            .bind("tenant", tenantId).bind("id", id).bind("at", at.utc()).await()

    override suspend fun dueTimer(tenantId: UUID, now: Instant): UUID? =
        db.sql("SELECT workflow_id FROM workflow_timer WHERE tenant_id = :tenant AND next_at <= :now ORDER BY next_at LIMIT 1 FOR UPDATE SKIP LOCKED").bind("tenant", tenantId).bind("now", now.utc())
            .map { r -> r.uuid("workflow_id") }.awaitSingleOrNull()

    override suspend fun tenantsWithDueTimers(): List<UUID> = search.withWork("tenants_with_due_timers()")

    private fun Readable.toWorkflow() =
        Workflow(uuid("id"), uuidOrNull("institution_id"), text("name"), plan("draft", mapper), text("drafted_by"), intOrNull("published"), bool("active"), long("version"))

    private fun Readable.toVersion() = PublishedVersion(int("number"), plan("plan", mapper), text("drafted_by"), text("published_by"), instant("published_at"), text("note"))
}

@Repository
class R2dbcRunRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : RunRepository {
    override suspend fun page(tenantId: UUID, scope: InstitutionScope, workflowId: UUID?, status: RunStatus?, after: UUID?, limit: Int): List<RunView> = db.sql(
        """$VIEW WHERE r.tenant_id = :tenant AND ${inScope("r.institution_id")} AND (:workflow::uuid IS NULL OR r.workflow_id = :workflow) AND (:status::text IS NULL OR r.status = :status)
           AND (:after::uuid IS NULL OR (r.started_at, r.id) < (SELECT a.started_at, a.id FROM workflow_run a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY r.started_at DESC, r.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("workflow", workflowId).bindOrNull("status", status?.name).bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): RunView? =
        db.sql("$VIEW WHERE r.tenant_id = :tenant AND r.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun lock(tenantId: UUID, id: UUID): Run? =
        db.sql("SELECT * FROM workflow_run WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toRun() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, run: Run): Boolean = db.sql(
        """INSERT INTO workflow_run (id, tenant_id, workflow_id, number, institution_id, customer_id, event_id, entity_type, entity_id, facts, depth, started_by, started_at, status, wake_at, error, ended_at)
           VALUES (:id, :tenant, :workflow, :number, :institution, :customer, :event, :type, :entity, :facts, :depth, :by, :at, :status, :wake, :error, :ended)
           ON CONFLICT (tenant_id, workflow_id, event_id) DO NOTHING""",
    ).bind("id", run.id).bind("tenant", tenantId).bind("workflow", run.workflowId).bind("number", run.number).bindOrNull("institution", run.institutionId).bindOrNull("customer", run.customerId)
        .bindOrNull("event", run.eventId).bind("type", run.entityType).bind("entity", run.entityId).bind("facts", mapper.toJson(run.facts)).bind("depth", run.depth).bind("by", run.startedBy)
        .bind("at", run.startedAt.utc()).bind("status", run.status.name).bindOrNull<OffsetDateTime>("wake", run.wakeAt?.utc()).bindOrNull("error", run.error).bindOrNull<OffsetDateTime>("ended", run.endedAt?.utc())
        .fetch().awaitRowsUpdated() == 1L

    override suspend fun update(tenantId: UUID, run: Run) = db.sql(
        """UPDATE workflow_run SET status = :status, step = :step, work_item_id = :item, signal = :signal, wake_at = :wake, attempts = :attempts, error = :error, ended_at = :ended
           WHERE tenant_id = :tenant AND id = :id""",
    ).bind("status", run.status.name).bindOrNull("step", run.step).bindOrNull("item", run.workItemId).bindOrNull("signal", run.signal?.name).bindOrNull<OffsetDateTime>("wake", run.wakeAt?.utc())
        .bind("attempts", run.attempts).bindOrNull("error", run.error).bindOrNull<OffsetDateTime>("ended", run.endedAt?.utc()).bind("tenant", tenantId).bind("id", run.id).await()

    override suspend fun append(tenantId: UUID, runId: UUID, step: String?, text: String, at: Instant, actor: String) =
        db.sql("INSERT INTO workflow_run_entry (tenant_id, run_id, step, text, at, actor) VALUES (:tenant, :run, :step, :text, :at, :actor)")
            .bind("tenant", tenantId).bind("run", runId).bindOrNull("step", step).bind("text", text).bind("at", at.utc()).bind("actor", actor).await()

    override suspend fun entries(tenantId: UUID, runId: UUID): List<RunEntry> = db.sql("SELECT * FROM workflow_run_entry WHERE tenant_id = :tenant AND run_id = :run ORDER BY seq").bind("tenant", tenantId).bind("run", runId)
        .map { r -> RunEntry(r.long("seq"), r.textOrNull("step"), r.text("text"), r.instant("at"), r.text("actor")) }.flow().toList()

    override suspend fun lockDue(tenantId: UUID, now: Instant): Run? =
        db.sql("SELECT * FROM workflow_run WHERE tenant_id = :tenant AND status = 'RUNNING' AND wake_at <= :now ORDER BY wake_at, id LIMIT 1 FOR UPDATE SKIP LOCKED")
            .bind("tenant", tenantId).bind("now", now.utc()).map { r -> r.toRun() }.awaitSingleOrNull()

    override suspend fun lockWaitingFor(tenantId: UUID, workItemId: UUID): Run? =
        db.sql("SELECT * FROM workflow_run WHERE tenant_id = :tenant AND work_item_id = :item AND status = 'RUNNING' FOR UPDATE").bind("tenant", tenantId).bind("item", workItemId).map { r -> r.toRun() }.awaitSingleOrNull()

    override suspend fun tenantsWithDueRuns(): List<UUID> = search.withWork("tenants_with_due_runs()")

    // ---- aprobaciones ----
    override suspend fun insert(tenantId: UUID, approval: Approval) = db.sql(
        """INSERT INTO workflow_approval (id, tenant_id, run_id, institution_id, title, text, approver_ids, status, requested_at, due_at)
           VALUES (:id, :tenant, :run, :institution, :title, :text, :approvers, :status, :at, :due)""",
    ).bind("id", approval.id).bind("tenant", tenantId).bind("run", approval.runId).bindOrNull("institution", approval.institutionId).bind("title", approval.title).bindOrNull("text", approval.text)
        .bind("approvers", approval.approverIds.toTypedArray()).bind("status", approval.status.name).bind("at", approval.requestedAt.utc()).bindOrNull<OffsetDateTime>("due", approval.dueAt?.utc()).await()

    override suspend fun closeApproval(tenantId: UUID, runId: UUID, status: ApprovalStatus, at: Instant) =
        db.sql("UPDATE workflow_approval SET status = :status, decided_at = :at WHERE tenant_id = :tenant AND run_id = :run AND status = 'PENDING'")
            .bind("status", status.name).bind("at", at.utc()).bind("tenant", tenantId).bind("run", runId).await()

    override suspend fun decide(tenantId: UUID, approval: Approval): Boolean =
        db.sql("UPDATE workflow_approval SET status = :status, decided_at = :at, decided_by = :by, note = :note WHERE tenant_id = :tenant AND id = :id AND status = 'PENDING'")
            .bind("status", approval.status.name).bind("at", approval.decidedAt!!.utc()).bind("by", approval.decidedBy!!).bindOrNull("note", approval.note).bind("tenant", tenantId).bind("id", approval.id)
            .fetch().awaitRowsUpdated() == 1L

    override suspend fun approval(tenantId: UUID, id: UUID): Approval? =
        db.sql("SELECT * FROM workflow_approval WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toApproval() }.awaitSingleOrNull()

    override suspend fun approvals(tenantId: UUID, scope: InstitutionScope, memberId: UUID, pending: Boolean, limit: Int): List<ApprovalView> = db.sql(
        """SELECT p.*, w.name AS workflow_name, c.name AS customer_name, r.started_by, r.facts FROM workflow_approval p JOIN workflow_run r ON r.tenant_id = p.tenant_id AND r.id = p.run_id $JOINS
           WHERE p.tenant_id = :tenant AND ${inScope("p.institution_id")} AND (p.approver_ids = '{}' OR :member = ANY(p.approver_ids)) AND (p.status = 'PENDING') = :pending
           ORDER BY p.decided_at DESC NULLS FIRST, p.requested_at, p.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("member", memberId).bind("pending", pending).bind("limit", limit)
        .map { r -> ApprovalView(r.toApproval(), r.text("workflow_name"), r.textOrNull("customer_name"), r.text("started_by"), r.facts()) }.flow().toList()

    private fun Readable.toView() = RunView(toRun(), text("workflow_name"), textOrNull("customer_name"))

    private fun Readable.toRun() = Run(
        uuid("id"), uuid("workflow_id"), int("number"), uuidOrNull("institution_id"), uuidOrNull("customer_id"), uuidOrNull("event_id"), text("entity_type"), uuid("entity_id"), facts(), int("depth"),
        text("started_by"), instant("started_at"), RunStatus.valueOf(text("status")), textOrNull("step"), uuidOrNull("work_item_id"), textOrNull("signal")?.let(Outcome::valueOf), instantOrNull("wake_at"),
        int("attempts"), textOrNull("error"), instantOrNull("ended_at"),
    )

    private fun Readable.toApproval() = Approval(
        uuid("id"), uuid("run_id"), uuidOrNull("institution_id"), text("title"), textOrNull("text"), uuids("approver_ids").toSet(), ApprovalStatus.valueOf(text("status")), instant("requested_at"), instantOrNull("due_at"),
        instantOrNull("decided_at"), textOrNull("decided_by"), textOrNull("note"),
    )

    @Suppress("UNCHECKED_CAST")
    private fun Readable.facts() = jsonOrNull("facts", mapper) as Map<String, String>

    private companion object {
        /** El nombre es el de la ficha vigente si la del cliente se unió a otra. */
        const val JOINS = """JOIN workflow w ON w.tenant_id = r.tenant_id AND w.id = r.workflow_id
            LEFT JOIN customer cf ON cf.tenant_id = r.tenant_id AND cf.id = r.customer_id LEFT JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END"""
        const val VIEW = "SELECT r.*, w.name AS workflow_name, c.name AS customer_name FROM workflow_run r $JOINS"
    }
}
