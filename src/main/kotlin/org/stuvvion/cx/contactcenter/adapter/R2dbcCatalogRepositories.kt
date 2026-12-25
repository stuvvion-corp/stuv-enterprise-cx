package org.stuvvion.cx.contactcenter.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.LocalTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.contactcenter.application.CampaignView
import org.stuvvion.cx.contactcenter.application.CatalogRepository
import org.stuvvion.cx.contactcenter.application.ContactCampaignRepository
import org.stuvvion.cx.contactcenter.application.ContactView
import org.stuvvion.cx.contactcenter.domain.Agent
import org.stuvvion.cx.contactcenter.domain.Campaign
import org.stuvvion.cx.contactcenter.domain.CampaignContact
import org.stuvvion.cx.contactcenter.domain.CampaignPlan
import org.stuvvion.cx.contactcenter.domain.CampaignStatus
import org.stuvvion.cx.contactcenter.domain.ConfigKind
import org.stuvvion.cx.contactcenter.domain.ConfigVersion
import org.stuvvion.cx.contactcenter.domain.Configured
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.DialStrategy
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.DispositionPlan
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.FormField
import org.stuvvion.cx.contactcenter.domain.FormPlan
import org.stuvvion.cx.contactcenter.domain.PausePlan
import org.stuvvion.cx.contactcenter.domain.QueuePlan
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.organization.api.AssignedCampaign
import org.stuvvion.cx.organization.api.AssignedCampaigns
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.adapter.uuids
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcCatalogRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : CatalogRepository {
    // ---- colas ----
    override suspend fun queues(tenantId: UUID): List<Configured<QueuePlan>> = db.sql(
        """SELECT q.*, ARRAY(SELECT a.member_id FROM contact_queue_agent a WHERE a.tenant_id = q.tenant_id AND a.queue_id = q.id ORDER BY a.member_id) AS agents
           FROM contact_queue q WHERE q.tenant_id = :tenant ORDER BY q.active DESC, lower(q.name)""",
    ).bind("tenant", tenantId).map { r ->
        Configured(r.uuid("id"), QueuePlan(r.text("name"), r.int("sla_seconds"), r.int("sla_target"), r.texts("skills").toSet(), r.uuids("agents").toSet(), r.bool("active")), r.long("version"))
    }.flow().toList()

    override suspend fun insertQueue(tenantId: UUID, queue: Configured<QueuePlan>) {
        db.sql("INSERT INTO contact_queue (id, tenant_id, name, sla_seconds, sla_target, skills, active) VALUES (:id, :tenant, :name, :seconds, :target, :skills, :active)")
            .bind("id", queue.id).bind("tenant", tenantId).bindQueue(queue.plan).await()
        replaceAgents(tenantId, queue)
    }

    override suspend fun updateQueue(tenantId: UUID, queue: Configured<QueuePlan>): Boolean {
        val saved = db.sql(
            "UPDATE contact_queue SET name = :name, sla_seconds = :seconds, sla_target = :target, skills = :skills, active = :active, $VERSIONED",
        ).bindQueue(queue.plan).bindVersion(tenantId, queue)
        if (saved) replaceAgents(tenantId, queue)
        return saved
    }

    private fun DatabaseClient.GenericExecuteSpec.bindQueue(p: QueuePlan) =
        bind("name", p.name).bind("seconds", p.slaSeconds).bind("target", p.slaTarget).bind("skills", p.skills.toTypedArray()).bind("active", p.active)

    private suspend fun replaceAgents(tenantId: UUID, queue: Configured<QueuePlan>) {
        db.sql("DELETE FROM contact_queue_agent WHERE tenant_id = :tenant AND queue_id = :queue").bind("tenant", tenantId).bind("queue", queue.id).await()
        db.sql("INSERT INTO contact_queue_agent (tenant_id, queue_id, member_id) SELECT :tenant, :queue, unnest(:agents::uuid[])")
            .bind("tenant", tenantId).bind("queue", queue.id).bind("agents", queue.plan.agentIds.toTypedArray()).await()
    }

    // ---- formularios ----
    override suspend fun forms(tenantId: UUID): List<Configured<FormPlan>> = db.sql("SELECT * FROM contact_form WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId).map { r ->
        val fields = mapper.readValue(r.get("fields", Json::class.java)!!.asString(), Array<FormField>::class.java).toList()
        Configured(r.uuid("id"), FormPlan(r.text("name"), fields, r.bool("active")), r.long("version"))
    }.flow().toList()

    override suspend fun insertForm(tenantId: UUID, form: Configured<FormPlan>) =
        db.sql("INSERT INTO contact_form (id, tenant_id, name, fields, active) VALUES (:id, :tenant, :name, :fields, :active)").bind("id", form.id).bind("tenant", tenantId).bindForm(form.plan).await()

    override suspend fun updateForm(tenantId: UUID, form: Configured<FormPlan>): Boolean =
        db.sql("UPDATE contact_form SET name = :name, fields = :fields, active = :active, $VERSIONED").bindForm(form.plan).bindVersion(tenantId, form)

    private fun DatabaseClient.GenericExecuteSpec.bindForm(p: FormPlan) = bind("name", p.name).bind("fields", mapper.toJson(p.fields)).bind("active", p.active)

    // ---- tipificaciones ----
    override suspend fun dispositions(tenantId: UUID): List<Configured<DispositionPlan>> =
        db.sql("SELECT * FROM disposition WHERE tenant_id = :tenant ORDER BY active DESC, category NULLS LAST, lower(name)").bind("tenant", tenantId).map { r ->
            val plan = DispositionPlan(
                r.uuidOrNull("parent_id"), r.text("name"), r.textOrNull("category"), DispositionResult.valueOf(r.text("result")), r.intOrNull("retry_minutes"), r.uuidOrNull("form_id"),
                r.dateOrNull("valid_from"), r.dateOrNull("valid_until"), r.bool("active"), r.bool("asks_reason"),
            )
            Configured(r.uuid("id"), plan, r.long("version"))
        }.flow().toList()

    override suspend fun insertDisposition(tenantId: UUID, disposition: Configured<DispositionPlan>) = db.sql(
        """INSERT INTO disposition (id, tenant_id, parent_id, name, category, result, retry_minutes, form_id, valid_from, valid_until, active, asks_reason)
           VALUES (:id, :tenant, :parent, :name, :category, :result, :retry, :form, :from, :until, :active, :asks_reason)""",
    ).bind("id", disposition.id).bind("tenant", tenantId).bindOrNull("parent", disposition.plan.parentId).bindDisposition(disposition.plan).await()

    override suspend fun updateDisposition(tenantId: UUID, disposition: Configured<DispositionPlan>): Boolean = db.sql(
        "UPDATE disposition SET name = :name, category = :category, result = :result, retry_minutes = :retry, form_id = :form, valid_from = :from, valid_until = :until, active = :active, asks_reason = :asks_reason, $VERSIONED",
    ).bindDisposition(disposition.plan).bindVersion(tenantId, disposition)

    private fun DatabaseClient.GenericExecuteSpec.bindDisposition(p: DispositionPlan) = bind("name", p.name).bindOrNull("category", p.category).bind("result", p.result.name)
        .bindOrNull("retry", p.retryMinutes).bindOrNull("form", p.formId).bindOrNull("from", p.validFrom).bindOrNull("until", p.validUntil).bind("active", p.active).bind("asks_reason", p.asksReason)

    // ---- pausas ----
    override suspend fun pauses(tenantId: UUID): List<Configured<PausePlan>> = db.sql("SELECT * FROM pause_reason WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId)
        .map { r -> Configured(r.uuid("id"), PausePlan(r.text("name"), r.intOrNull("max_minutes"), r.bool("active")), r.long("version")) }.flow().toList()

    override suspend fun insertPause(tenantId: UUID, pause: Configured<PausePlan>) =
        db.sql("INSERT INTO pause_reason (id, tenant_id, name, max_minutes, active) VALUES (:id, :tenant, :name, :max, :active)").bind("id", pause.id).bind("tenant", tenantId).bindPause(pause.plan).await()

    override suspend fun updatePause(tenantId: UUID, pause: Configured<PausePlan>): Boolean =
        db.sql("UPDATE pause_reason SET name = :name, max_minutes = :max, active = :active, $VERSIONED").bindPause(pause.plan).bindVersion(tenantId, pause)

    private fun DatabaseClient.GenericExecuteSpec.bindPause(p: PausePlan) = bind("name", p.name).bindOrNull("max", p.maxMinutes).bind("active", p.active)

    // ---- versiones ----
    override suspend fun appendVersion(tenantId: UUID, kind: ConfigKind, id: UUID, version: Long, plan: Any, by: String, at: Instant) = db.sql(
        "INSERT INTO contact_config_version (tenant_id, entity_id, version, kind, plan, created_by, created_at) VALUES (:tenant, :id, :version, :kind, :plan, :by, :at)",
    ).bind("tenant", tenantId).bind("id", id).bind("version", version).bind("kind", kind.name).bind("plan", mapper.toJson(plan)).bind("by", by).bind("at", at.utc()).await()

    override suspend fun versions(tenantId: UUID, kind: ConfigKind, id: UUID): List<ConfigVersion> =
        db.sql("SELECT * FROM contact_config_version WHERE tenant_id = :tenant AND entity_id = :id AND kind = :kind ORDER BY version DESC").bind("tenant", tenantId).bind("id", id).bind("kind", kind.name)
            .map { r -> ConfigVersion(r.long("version"), r.jsonOrNull("plan", mapper)!!, r.text("created_by"), r.instant("created_at")) }.flow().toList()

    override suspend fun lock(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "contact-config:$tenantId").fetch().awaitRowsUpdated()
    }

    private suspend fun DatabaseClient.GenericExecuteSpec.bindVersion(tenantId: UUID, item: Configured<*>) =
        bind("tenant", tenantId).bind("id", item.id).bind("version", item.version).fetch().awaitRowsUpdated() == 1L

    private companion object { const val VERSIONED = "version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version" }
}

internal fun Readable.toContact() = CampaignContact(
    uuid("id"), uuid("campaign_id"), uuid("customer_id"), ContactStatus.valueOf(text("status")), int("priority"), int("attempts"), instant("next_attempt_at"), bool("callback"), uuidOrNull("agent_id"), textOrNull("note"),
)

/** El nombre es el de la ficha vigente si la del contacto se unió a otra. Sin `id = coalesce(…)`: con RLS no usaría el índice. */
internal const val CONTACT_VIEW = """SELECT k.*, coalesce(cm.name, cf.name) AS customer_name, m.display_name AS agent_name FROM campaign_contact k
    JOIN customer cf ON cf.tenant_id = k.tenant_id AND cf.id = k.customer_id LEFT JOIN customer cm ON cm.tenant_id = cf.tenant_id AND cm.id = cf.merged_into
    LEFT JOIN member m ON m.tenant_id = k.tenant_id AND m.id = k.agent_id"""

internal fun Readable.toContactView() = ContactView(toContact(), text("customer_name"), textOrNull("agent_name"))

@Repository
class R2dbcContactCampaignRepository(private val db: DatabaseClient) : ContactCampaignRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope, today: Instant): List<CampaignView> {
        val counts = db.sql("SELECT campaign_id, status, count(*) AS n FROM campaign_contact WHERE tenant_id = :tenant GROUP BY campaign_id, status").bind("tenant", tenantId)
            .map { r -> Triple(r.uuid("campaign_id"), ContactStatus.valueOf(r.text("status")), r.long("n")) }.flow().toList().groupBy { it.first }
        val successes = db.sql("SELECT campaign_id, count(*) AS n, count(*) FILTER (WHERE closed_at >= :today) AS today FROM interaction WHERE tenant_id = :tenant AND result = 'SUCCESS' GROUP BY campaign_id")
            .bind("tenant", tenantId).bind("today", today.utc()).map { r -> Triple(r.uuid("campaign_id"), r.long("n"), r.long("today")) }.flow().toList().associateBy { it.first }
        return db.sql("$SELECT WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} ORDER BY t.status = 'FINISHED', lower(t.name)").bind("tenant", tenantId).bindScope(scope)
            .map { r -> r.toCampaign() }.flow().toList().map { c -> CampaignView(c, counts[c.id].orEmpty().associate { it.second to it.third }, successes[c.id]?.second ?: 0, successes[c.id]?.third ?: 0) }
    }

    override suspend fun find(tenantId: UUID, id: UUID): Campaign? =
        db.sql("$SELECT WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toCampaign() }.awaitSingleOrNull()

    override suspend fun dialers(tenantId: UUID): List<Campaign> =
        db.sql("$SELECT WHERE t.tenant_id = :tenant AND t.status = 'ACTIVE' AND t.direction = 'OUTBOUND' AND t.strategy IN ('POWER','PREDICTIVE') ORDER BY t.priority DESC, t.id")
            .bind("tenant", tenantId).map { r -> r.toCampaign() }.flow().toList()

    override suspend fun insert(tenantId: UUID, campaign: Campaign) {
        db.sql(
            """INSERT INTO contact_campaign (id, tenant_id, institution_id, code, status, name, product, direction, purpose, queue_id, script, strategy, priority, max_attempts, retry_minutes,
               days, opens_at, closes_at, starts_on, ends_on, lines_per_agent, max_abandon_percent, recorded, goal_total, goal_daily, hourly_limit, detect_machines) VALUES (:id, :tenant, :institution, :code, :status, :name, :product, :direction, :purpose, :queue, :script, :strategy, :priority,
               :attempts, :retry, :days, :opens, :closes, :starts, :ends, :lines, :abandon, :recorded, :goal_total, :goal_daily, :hourly, :machines)""",
        ).bind("id", campaign.id).bind("tenant", tenantId).bindOrNull("institution", campaign.institutionId).bind("code", campaign.code).bindPlan(campaign).await()
        replaceDispositions(tenantId, campaign)
    }

    override suspend fun update(tenantId: UUID, campaign: Campaign): Boolean {
        val saved = db.sql(
            """UPDATE contact_campaign SET status = :status, name = :name, product = :product, direction = :direction, purpose = :purpose, queue_id = :queue, script = :script, strategy = :strategy,
               priority = :priority, max_attempts = :attempts, retry_minutes = :retry, days = :days, opens_at = :opens, closes_at = :closes, starts_on = :starts, ends_on = :ends, lines_per_agent = :lines, max_abandon_percent = :abandon, recorded = :recorded, goal_total = :goal_total, goal_daily = :goal_daily, hourly_limit = :hourly, detect_machines = :machines,
               version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version""",
        ).bindPlan(campaign).bind("tenant", tenantId).bind("id", campaign.id).bind("version", campaign.version).fetch().awaitRowsUpdated() == 1L
        if (saved) replaceDispositions(tenantId, campaign)
        return saved
    }

    private fun DatabaseClient.GenericExecuteSpec.bindPlan(c: Campaign) = c.plan.let { p ->
        bind("status", c.status.name).bind("name", p.name).bindOrNull("product", p.product).bind("direction", p.direction.name).bind("purpose", p.purpose.name).bind("queue", p.queueId)
            .bindOrNull("script", p.script).bind("strategy", p.strategy.name).bind("priority", p.priority).bind("attempts", p.maxAttempts).bind("retry", p.retryMinutes)
            .bind("days", p.days.toTypedArray()).bind("opens", p.opensAt).bind("closes", p.closesAt).bindOrNull("starts", p.startsOn).bindOrNull("ends", p.endsOn)
            .bind("lines", p.linesPerAgent).bind("abandon", p.maxAbandonPercent).bind("recorded", p.recorded).bindOrNull("goal_total", p.goalTotal).bindOrNull("goal_daily", p.goalDaily).bindOrNull("hourly", p.hourlyLimit).bind("machines", p.detectMachines)
    }

    private suspend fun replaceDispositions(tenantId: UUID, campaign: Campaign) {
        db.sql("DELETE FROM contact_campaign_disposition WHERE tenant_id = :tenant AND campaign_id = :campaign").bind("tenant", tenantId).bind("campaign", campaign.id).await()
        db.sql("INSERT INTO contact_campaign_disposition (tenant_id, campaign_id, disposition_id) SELECT :tenant, :campaign, unnest(:ids::uuid[])")
            .bind("tenant", tenantId).bind("campaign", campaign.id).bind("ids", campaign.plan.dispositionIds.toTypedArray()).await()
    }

    override suspend fun workableBy(tenantId: UUID, agent: Agent, scope: InstitutionScope): List<Campaign> = db.sql(
        """$SELECT JOIN contact_queue q ON q.tenant_id = t.tenant_id AND q.id = t.queue_id WHERE t.tenant_id = :tenant AND t.status = 'ACTIVE' AND $WORKS_QUEUE AND ${inScope("t.institution_id")}
           ORDER BY lower(t.name)""",
    ).bind("tenant", tenantId).bindAgent(agent).bindScope(scope).map { r -> r.toCampaign() }.flow().toList()

    override suspend fun load(tenantId: UUID, campaignId: UUID, customers: List<UUID>, priority: Int, at: Instant): Long = db.sql(
        """INSERT INTO campaign_contact (id, tenant_id, campaign_id, customer_id, status, priority, next_attempt_at)
           SELECT gen_random_uuid(), :tenant, :campaign, unnest(:customers::uuid[]), 'PENDING', :priority, :at ON CONFLICT (tenant_id, campaign_id, customer_id) DO NOTHING""",
    ).bind("tenant", tenantId).bind("campaign", campaignId).bind("customers", customers.toTypedArray()).bind("priority", priority).bind("at", at.utc()).fetch().awaitRowsUpdated()

    override suspend fun contacts(tenantId: UUID, campaignId: UUID, status: ContactStatus?, after: UUID?, limit: Int): List<ContactView> = db.sql(
        """$CONTACT_VIEW WHERE k.tenant_id = :tenant AND k.campaign_id = :campaign AND (:status::text IS NULL OR k.status = :status)
           AND (:after::uuid IS NULL OR (k.next_attempt_at, k.id) > (SELECT a.next_attempt_at, a.id FROM campaign_contact a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY k.next_attempt_at, k.id LIMIT :limit""",
    ).bind("tenant", tenantId).bind("campaign", campaignId).bindOrNull("status", status?.name).bindOrNull("after", after).bind("limit", limit).map { r -> r.toContactView() }.flow().toList()

    private fun Readable.toCampaign() = Campaign(
        uuid("id"), uuidOrNull("institution_id"), text("code"), CampaignStatus.valueOf(text("status")),
        CampaignPlan(
            text("name"), textOrNull("product"), Direction.valueOf(text("direction")), Purpose.valueOf(text("purpose")), uuid("queue_id"), uuids("disposition_ids").toSet(), textOrNull("script"),
            DialStrategy.valueOf(text("strategy")), int("priority"), int("max_attempts"), int("retry_minutes"), get("days", Array<Int>::class.java)!!.toSet(),
            get("opens_at", LocalTime::class.java)!!, get("closes_at", LocalTime::class.java)!!, dateOrNull("starts_on"), dateOrNull("ends_on"), int("lines_per_agent"), int("max_abandon_percent"), bool("recorded"), intOrNull("goal_total"), intOrNull("goal_daily"), intOrNull("hourly_limit"), bool("detect_machines"),
        ),
        long("version"),
    )

    private companion object {
        const val SELECT = """SELECT t.*, ARRAY(SELECT d.disposition_id FROM contact_campaign_disposition d WHERE d.tenant_id = t.tenant_id AND d.campaign_id = t.id ORDER BY d.disposition_id) AS disposition_ids
            FROM contact_campaign t"""
    }
}

/** La cola `q` está activa, la persona pertenece a ella y tiene todas sus habilidades. Se completa con [bindAgent]. */
internal const val WORKS_QUEUE = """q.active AND q.skills <@ :skills::text[] AND EXISTS (SELECT 1 FROM contact_queue_agent qa WHERE qa.tenant_id = q.tenant_id AND qa.queue_id = q.id AND qa.member_id = :me)"""
internal fun DatabaseClient.GenericExecuteSpec.bindAgent(agent: Agent) = bind("me", agent.memberId).bind("skills", agent.skills.toTypedArray())

@Repository
class R2dbcAssignedContactCampaigns(private val db: DatabaseClient) : AssignedCampaigns {
    override suspend fun assignedTo(tenantId: UUID, institutionIds: Set<UUID>): List<AssignedCampaign> =
        db.sql("SELECT id, institution_id, name, status FROM contact_campaign WHERE tenant_id = :tenant AND institution_id = ANY(:ids) AND status <> 'DRAFT'").bind("tenant", tenantId).bind("ids", institutionIds.toTypedArray())
            .map { r -> AssignedCampaign(r.uuid("id"), r.uuid("institution_id"), r.text("name"), r.text("status") == "ACTIVE") }.flow().toList()
}
