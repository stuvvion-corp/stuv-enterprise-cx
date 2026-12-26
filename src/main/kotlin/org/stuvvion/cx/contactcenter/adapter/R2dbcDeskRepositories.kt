package org.stuvvion.cx.contactcenter.adapter

import io.r2dbc.spi.Readable
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.contactcenter.application.AgentDay
import org.stuvvion.cx.contactcenter.application.AgentTotal
import org.stuvvion.cx.contactcenter.application.CampaignTotal
import org.stuvvion.cx.contactcenter.application.Colleague
import org.stuvvion.cx.contactcenter.application.ContactView
import org.stuvvion.cx.contactcenter.application.DeskRepository
import org.stuvvion.cx.contactcenter.application.DispositionTotal
import org.stuvvion.cx.contactcenter.application.InteractionFilter
import org.stuvvion.cx.contactcenter.application.InteractionView
import org.stuvvion.cx.contactcenter.application.LiveAgent
import org.stuvvion.cx.contactcenter.application.LiveQueue
import org.stuvvion.cx.contactcenter.application.Report
import org.stuvvion.cx.contactcenter.application.Review
import org.stuvvion.cx.contactcenter.application.StateTotal
import org.stuvvion.cx.contactcenter.application.SupervisionRepository
import org.stuvvion.cx.contactcenter.domain.Agent
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.CampaignContact
import org.stuvvion.cx.contactcenter.domain.DialStats
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.Interaction
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.realtime.api.Signal
import org.stuvvion.cx.realtime.api.Signals
import org.stuvvion.cx.realtime.api.Topic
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
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper

private const val OPEN = "('OFFERED','ACTIVE','WRAP_UP')"
private const val TALK = "avg(extract(epoch FROM t.ended_at - t.started_at))::bigint AS talk"
private const val WRAP = "avg(extract(epoch FROM t.closed_at - t.ended_at))::bigint AS wrap"
private fun Readable.longOrNull(name: String): Long? = get(name, Long::class.javaObjectType)

/** El nombre es el de la ficha vigente. Se une aparte y no con `id = coalesce(…)`: con RLS eso no usa el índice y recorre todos los clientes del espacio. */
private const val INTERACTION_VIEW = """SELECT t.*, k.name AS campaign_name, q.name AS queue_name, coalesce(cm.name, cf.name) AS customer_name, m.display_name AS agent_name,
    concat_ws(' · ', dp.name, d.name) AS disposition_name, r.score AS review_score FROM interaction t
    JOIN contact_campaign k ON k.tenant_id = t.tenant_id AND k.id = t.campaign_id JOIN contact_queue q ON q.tenant_id = t.tenant_id AND q.id = t.queue_id
    LEFT JOIN customer cf ON cf.tenant_id = t.tenant_id AND cf.id = t.customer_id LEFT JOIN customer cm ON cm.tenant_id = cf.tenant_id AND cm.id = cf.merged_into
    LEFT JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.agent_id LEFT JOIN disposition d ON d.tenant_id = t.tenant_id AND d.id = t.disposition_id
    LEFT JOIN disposition dp ON dp.tenant_id = d.tenant_id AND dp.id = d.parent_id LEFT JOIN quality_review r ON r.tenant_id = t.tenant_id AND r.interaction_id = t.id"""

private fun Readable.toInteraction(mapper: JsonMapper): Interaction {
    @Suppress("UNCHECKED_CAST") val answers = jsonOrNull("answers", mapper) as Map<String, String>?
    return Interaction(
        uuid("id"), uuidOrNull("institution_id"), uuid("campaign_id"), uuid("queue_id"), Direction.valueOf(text("direction")), uuidOrNull("contact_id"), uuidOrNull("customer_id"), text("phone"),
        InteractionStatus.valueOf(text("status")), uuidOrNull("agent_id"), instant("created_at"), bool("queued"), instantOrNull("offered_at"), instantOrNull("started_at"), instantOrNull("ended_at"),
        instantOrNull("closed_at"), uuidOrNull("disposition_id"), longOrNull("disposition_version"), textOrNull("result")?.let(DispositionResult::valueOf), uuidOrNull("form_id"), longOrNull("form_version"),
        answers, textOrNull("notes"), textOrNull("end_reason"), textOrNull("node"), textOrNull("close_reason"),
    )
}

private fun Readable.toInteractionView(mapper: JsonMapper) = InteractionView(
    toInteraction(mapper), text("campaign_name"), text("queue_name"), textOrNull("customer_name"), textOrNull("agent_name"), textOrNull("disposition_name")?.takeIf { it.isNotEmpty() }, intOrNull("review_score"),
)

@Repository
class R2dbcDeskRepository(private val db: DatabaseClient, private val mapper: JsonMapper, private val signals: Signals) : DeskRepository {
    // ---- agentes ----
    override suspend fun lockAgent(tenantId: UUID, memberId: UUID, now: Instant): Agent {
        db.sql("INSERT INTO contact_agent (tenant_id, member_id, since, seen_at) VALUES (:tenant, :member, :now, :now) ON CONFLICT DO NOTHING")
            .bind("tenant", tenantId).bind("member", memberId).bind("now", now.utc()).await()
        return db.sql("SELECT * FROM contact_agent WHERE tenant_id = :tenant AND member_id = :member FOR UPDATE").bind("tenant", tenantId).bind("member", memberId).map { r -> r.toAgent() }.awaitOne()
    }

    override suspend fun lockFirstFree(tenantId: UUID, candidates: List<UUID>): Agent? = db.sql(
        "SELECT * FROM contact_agent WHERE tenant_id = :tenant AND member_id = ANY(:members) AND state = 'AVAILABLE' ORDER BY since, member_id LIMIT 1 FOR UPDATE SKIP LOCKED",
    ).bind("tenant", tenantId).bind("members", candidates.toTypedArray()).map { r -> r.toAgent() }.awaitSingleOrNull()

    override suspend fun saveSkills(tenantId: UUID, memberId: UUID, skills: Set<String>) = db.sql(
        "INSERT INTO contact_agent (tenant_id, member_id, skills, since, seen_at) VALUES (:tenant, :member, :skills, now(), now()) ON CONFLICT (tenant_id, member_id) DO UPDATE SET skills = excluded.skills",
    ).bind("tenant", tenantId).bind("member", memberId).bind("skills", skills.toTypedArray()).await()

    override suspend fun skills(tenantId: UUID): Map<UUID, Set<String>> =
        db.sql("SELECT member_id, skills FROM contact_agent WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> r.uuid("member_id") to r.texts("skills").toSet() }.flow().toList().toMap()

    override suspend fun saveState(tenantId: UUID, agent: Agent, by: String) {
        db.sql("UPDATE contact_agent SET state = :state, pause_id = :pause, since = :since, partner_id = :partner WHERE tenant_id = :tenant AND member_id = :member")
            .bind("state", agent.state.name).bindOrNull("pause", agent.pauseId).bindOrNull("partner", agent.partnerId).bind("since", agent.since.utc()).bind("tenant", tenantId).bind("member", agent.memberId).await()
        db.sql("INSERT INTO contact_agent_log (tenant_id, member_id, state, pause_id, changed_by, at) VALUES (:tenant, :member, :state, :pause, :by, :at)")
            .bind("tenant", tenantId).bind("member", agent.memberId).bind("state", agent.state.name).bindOrNull("pause", agent.pauseId).bind("by", by).bind("at", agent.since.utc()).await()
        // Estar disponible decide también si se reciben conversaciones.
        signals.changed(tenantId, Signal(Topic.DESK, agent.memberId), Signal(Topic.INBOX, agent.memberId), Signal(Topic.SUPERVISION))
        // Quien recibe la ayuda ve en su escritorio con quién habla.
        agent.partnerId?.let { signals.changed(tenantId, Signal(Topic.DESK, it)) }
    }

    override suspend fun seen(tenantId: UUID, memberId: UUID, now: Instant) =
        db.sql("UPDATE contact_agent SET seen_at = :now WHERE tenant_id = :tenant AND member_id = :member").bind("now", now.utc()).bind("tenant", tenantId).bind("member", memberId).await()

    override suspend fun seenSince(tenantId: UUID, since: Instant): Set<UUID> =
        db.sql("SELECT member_id FROM contact_agent WHERE tenant_id = :tenant AND seen_at >= :since").bind("tenant", tenantId).bind("since", since.utc()).map { r -> r.uuid("member_id") }.flow().toList().toSet()

    override suspend fun lockAbsent(tenantId: UUID, now: Instant): List<Agent> = db.sql(
        """SELECT a.* FROM contact_agent a WHERE a.tenant_id = :tenant AND a.state IN ('AVAILABLE','RINGING') AND (a.seen_at < :unseen OR (a.state = 'RINGING' AND EXISTS (
               SELECT 1 FROM interaction i WHERE i.tenant_id = a.tenant_id AND i.agent_id = a.member_id AND i.status = 'OFFERED'
               AND i.offered_at < CASE i.direction WHEN 'INBOUND' THEN :inbound::timestamptz ELSE :outbound::timestamptz END)))
           ORDER BY a.member_id FOR UPDATE SKIP LOCKED""",
    ).bind("tenant", tenantId).bind("unseen", (now - ABSENT).utc()).bind("inbound", (now - ANSWER_INBOUND).utc()).bind("outbound", (now - REVIEW_OUTBOUND).utc()).map { r -> r.toAgent() }.flow().toList()

    private fun Readable.toAgent() = Agent(uuid("member_id"), texts("skills").toSet(), AgentState.valueOf(text("state")), uuidOrNull("pause_id"), instant("since"), instant("seen_at"), uuidOrNull("partner_id"))

    override suspend fun helperOf(tenantId: UUID, memberId: UUID): UUID? =
        db.sql("SELECT member_id FROM contact_agent WHERE tenant_id = :tenant AND partner_id = :member").bind("tenant", tenantId).bind("member", memberId).map { r -> r.uuid("member_id") }.awaitSingleOrNull()

    override suspend fun colleagues(tenantId: UUID, seenAfter: Instant): List<Colleague> = db.sql(
        """SELECT a.member_id, m.display_name, a.state FROM contact_agent a JOIN member m ON m.tenant_id = a.tenant_id AND m.id = a.member_id
           WHERE a.tenant_id = :tenant AND a.state <> 'OFFLINE' AND a.seen_at >= :seen ORDER BY lower(m.display_name), a.member_id""",
    ).bind("tenant", tenantId).bind("seen", seenAfter.utc()).map { r -> Colleague(r.uuid("member_id"), r.text("display_name"), AgentState.valueOf(r.text("state"))) }.flow().toList()

    // ---- interacciones ----
    override suspend fun lockWorkOf(tenantId: UUID, memberId: UUID): Interaction? =
        db.sql("SELECT * FROM interaction WHERE tenant_id = :tenant AND agent_id = :member AND status IN $OPEN FOR UPDATE").bind("tenant", tenantId).bind("member", memberId).map { r -> r.toInteraction(mapper) }.awaitSingleOrNull()

    override suspend fun workOf(tenantId: UUID, memberId: UUID): InteractionView? =
        db.sql("$INTERACTION_VIEW WHERE t.tenant_id = :tenant AND t.agent_id = :member AND t.status IN $OPEN").bind("tenant", tenantId).bind("member", memberId).map { r -> r.toInteractionView(mapper) }.awaitSingleOrNull()

    override suspend fun nameOf(tenantId: UUID, memberId: UUID): String =
        db.sql("SELECT display_name FROM member WHERE tenant_id = :tenant AND id = :member").bind("tenant", tenantId).bind("member", memberId).map { r -> r.text("display_name") }.awaitOne()

    override suspend fun lock(tenantId: UUID, interactionId: UUID): Interaction? =
        db.sql("SELECT * FROM interaction WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", interactionId).map { r -> r.toInteraction(mapper) }.awaitSingleOrNull()

    override suspend fun find(tenantId: UUID, interactionId: UUID): InteractionView? =
        db.sql("$INTERACTION_VIEW WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", interactionId).map { r -> r.toInteractionView(mapper) }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, interaction: Interaction) { db.sql(
        """INSERT INTO interaction (id, tenant_id, institution_id, campaign_id, direction, contact_id, phone, created_at, queued, queue_id, customer_id, status, agent_id, offered_at, started_at, node)
           VALUES (:id, :tenant, :institution, :campaign, :direction, :contact, :phone, :created, :queued, :queue, :customer, :status, :agent, :offered, :started, :node)""",
    ).bind("id", interaction.id).bind("tenant", tenantId).bindOrNull("institution", interaction.institutionId).bind("campaign", interaction.campaignId).bind("direction", interaction.direction.name)
        .bindOrNull("contact", interaction.contactId).bind("phone", interaction.phone).bind("created", interaction.createdAt.utc()).bind("queued", interaction.queued).bindProgress(interaction).await()
        moved(tenantId, interaction)
    }

    override suspend fun update(tenantId: UUID, interaction: Interaction) { db.sql(
        """UPDATE interaction SET node = :node, queue_id = :queue, customer_id = :customer, status = :status, agent_id = :agent, offered_at = :offered, started_at = :started, ended_at = :ended, closed_at = :closed,
           disposition_id = :disposition, disposition_version = :disposition_version, result = :result, form_id = :form, form_version = :form_version, answers = :answers, notes = :notes,
           end_reason = :reason, close_reason = :close_reason WHERE tenant_id = :tenant AND id = :id""",
    ).bindProgress(interaction).bindOrNull("ended", interaction.endedAt?.utc()).bindOrNull("closed", interaction.closedAt?.utc()).bindOrNull("disposition", interaction.dispositionId)
        .bindOrNull("disposition_version", interaction.dispositionVersion).bindOrNull("result", interaction.result?.name).bindOrNull("form", interaction.formId).bindOrNull("form_version", interaction.formVersion)
        .bindOrNull("answers", interaction.answers?.let(mapper::toJson)).bindOrNull("notes", interaction.notes).bindOrNull("reason", interaction.endReason).bindOrNull("close_reason", interaction.closeReason).bind("tenant", tenantId).bind("id", interaction.id).await()
        moved(tenantId, interaction)
    }

    /** Una llamada en espera la toma una sola persona: basta con avisar a unas pocas. */
    private suspend fun moved(tenantId: UUID, i: Interaction) = signals.changed(
        tenantId, Signal(Topic.SUPERVISION), if (i.status == InteractionStatus.WAITING) Signal(Topic.DESK, i.queueId, atMost = 3) else Signal(Topic.DESK, i.agentId ?: i.id),
    )

    private fun DatabaseClient.GenericExecuteSpec.bindProgress(i: Interaction) = bind("queue", i.queueId).bindOrNull("customer", i.customerId).bind("status", i.status.name).bindOrNull("agent", i.agentId)
        .bindOrNull("offered", i.offeredAt?.utc()).bindOrNull("started", i.startedAt?.utc()).bindOrNull("node", i.node)

    // ---- reparto ----
    override suspend fun nextWaiting(tenantId: UUID, agent: Agent, scope: InstitutionScope, node: String?): Interaction? = db.sql(
        """SELECT i.* FROM interaction i JOIN contact_campaign c ON c.tenant_id = i.tenant_id AND c.id = i.campaign_id JOIN contact_queue q ON q.tenant_id = i.tenant_id AND q.id = i.queue_id
           WHERE i.tenant_id = :tenant AND i.status = 'WAITING' AND (i.node IS NULL OR i.node = :node) AND $WORKS_QUEUE AND ${inScope("i.institution_id")}
           ORDER BY c.priority DESC, i.created_at, i.id LIMIT 1 FOR UPDATE OF i SKIP LOCKED""",
    ).bind("tenant", tenantId).bindAgent(agent).bindScope(scope).bindOrNull("node", node).map { r -> r.toInteraction(mapper) }.awaitSingleOrNull()

    override suspend fun lockDialer(tenantId: UUID): Boolean =
        db.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:key, 0)) AS mine").bind("key", "dialer:$tenantId").map { r -> r.bool("mine") }.awaitOne()

    override suspend fun dialing(tenantId: UUID, campaignId: UUID): Int =
        db.sql("SELECT count(*) AS n FROM interaction WHERE tenant_id = :tenant AND campaign_id = :campaign AND status = 'DIALING'").bind("tenant", tenantId).bind("campaign", campaignId).map { r -> r.long("n").toInt() }.awaitOne()

    override suspend fun dialedSince(tenantId: UUID, campaignId: UUID, since: Instant): Int =
        db.sql("SELECT count(*) AS n FROM interaction WHERE tenant_id = :tenant AND campaign_id = :campaign AND created_at >= :since AND node IS NOT NULL AND direction = 'OUTBOUND'")
            .bind("tenant", tenantId).bind("campaign", campaignId).bind("since", since.utc()).map { r -> r.long("n").toInt() }.awaitOne()

    /** Las devoluciones de llamada las marca una persona: no cuentan. */
    override suspend fun dialStats(tenantId: UUID, campaignId: UUID, since: Instant): DialStats = db.sql(
        """SELECT count(*) AS dialed, count(*) FILTER (WHERE started_at IS NOT NULL OR status = 'ABANDONED') AS answered, count(*) FILTER (WHERE status = 'ABANDONED') AS abandoned FROM (
               SELECT started_at, status FROM interaction WHERE tenant_id = :tenant AND campaign_id = :campaign AND created_at >= :since AND node IS NOT NULL AND offered_at IS NULL AND status <> 'DIALING'
               ORDER BY created_at DESC LIMIT 200) recent""",
    ).bind("tenant", tenantId).bind("campaign", campaignId).bind("since", since.utc()).map { r -> DialStats(r.long("dialed").toInt(), r.long("answered").toInt(), r.long("abandoned").toInt()) }.awaitOne()

    override suspend fun available(tenantId: UUID, queueId: UUID, seenAfter: Instant): List<UUID> = db.sql(
        """SELECT a.member_id FROM contact_agent a JOIN contact_queue_agent qa ON qa.tenant_id = a.tenant_id AND qa.member_id = a.member_id JOIN contact_queue q ON q.tenant_id = qa.tenant_id AND q.id = qa.queue_id
           WHERE a.tenant_id = :tenant AND q.id = :queue AND q.active AND q.skills <@ a.skills AND a.state = 'AVAILABLE' AND a.seen_at >= :seen ORDER BY a.since, a.member_id""",
    ).bind("tenant", tenantId).bind("queue", queueId).bind("seen", seenAfter.utc()).map { r -> r.uuid("member_id") }.flow().toList()

    /** Un compromiso personal que nadie cumplió en una hora pasa a cualquiera de la cola. */
    override suspend fun nextPromise(tenantId: UUID, memberId: UUID, campaigns: Set<UUID>, now: Instant): CampaignContact? = db.sql(
        """SELECT k.* FROM campaign_contact k WHERE k.tenant_id = :tenant AND k.campaign_id = ANY(:campaigns) AND k.callback AND $DUE
           AND (k.agent_id IS NULL OR k.agent_id = :me OR k.next_attempt_at < :orphan) ORDER BY k.next_attempt_at, k.id LIMIT 1 FOR UPDATE SKIP LOCKED""",
    ).bind("tenant", tenantId).bind("campaigns", campaigns.toTypedArray()).bind("now", now.utc()).bind("me", memberId).bind("orphan", (now - PROMISE_GRACE).utc()).map { r -> r.toContact() }.awaitSingleOrNull()

    override suspend fun nextContact(tenantId: UUID, campaignId: UUID, now: Instant): CampaignContact? = db.sql(
        """SELECT k.* FROM campaign_contact k WHERE k.tenant_id = :tenant AND k.campaign_id = :campaign AND NOT k.callback AND $DUE
           ORDER BY k.priority DESC, k.next_attempt_at, k.id LIMIT 1 FOR UPDATE SKIP LOCKED""",
    ).bind("tenant", tenantId).bind("campaign", campaignId).bind("now", now.utc()).map { r -> r.toContact() }.awaitSingleOrNull()

    override suspend fun lockContact(tenantId: UUID, id: UUID): CampaignContact? =
        db.sql("SELECT * FROM campaign_contact WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toContact() }.awaitSingleOrNull()

    override suspend fun lockContact(tenantId: UUID, campaignId: UUID, customerId: UUID): CampaignContact? =
        db.sql("SELECT * FROM campaign_contact WHERE tenant_id = :tenant AND campaign_id = :campaign AND customer_id = :customer FOR UPDATE")
            .bind("tenant", tenantId).bind("campaign", campaignId).bind("customer", customerId).map { r -> r.toContact() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, contact: CampaignContact) = db.sql(
        """INSERT INTO campaign_contact (id, tenant_id, campaign_id, customer_id, priority, status, attempts, next_attempt_at, callback, agent_id, note)
           VALUES (:id, :tenant, :campaign, :customer, :priority, :status, :attempts, :next, :callback, :agent, :note)""",
    ).bind("campaign", contact.campaignId).bind("customer", contact.customerId).bind("priority", contact.priority).bindContact(tenantId, contact).await()

    override suspend fun update(tenantId: UUID, contact: CampaignContact) = db.sql(
        "UPDATE campaign_contact SET status = :status, attempts = :attempts, next_attempt_at = :next, callback = :callback, agent_id = :agent, note = :note WHERE tenant_id = :tenant AND id = :id",
    ).bindContact(tenantId, contact).await()

    private fun DatabaseClient.GenericExecuteSpec.bindContact(tenantId: UUID, c: CampaignContact) = bind("id", c.id).bind("tenant", tenantId).bind("status", c.status.name).bind("attempts", c.attempts)
        .bind("next", c.nextAttemptAt.utc()).bind("callback", c.callback).bindOrNull("agent", c.agentId).bindOrNull("note", c.note)

    override suspend fun promises(tenantId: UUID, memberId: UUID, limit: Int): List<ContactView> =
        db.sql("$CONTACT_VIEW WHERE k.tenant_id = :tenant AND k.agent_id = :member AND k.status = 'PENDING' ORDER BY k.next_attempt_at, k.id LIMIT :limit")
            .bind("tenant", tenantId).bind("member", memberId).bind("limit", limit).map { r -> r.toContactView() }.flow().toList()

    override suspend fun day(tenantId: UUID, memberId: UUID, since: Instant): AgentDay = db.sql(
        """SELECT count(*) AS closed, count(*) FILTER (WHERE t.result = 'SUCCESS') AS successes, $TALK, $WRAP FROM interaction t
           WHERE t.tenant_id = :tenant AND t.agent_id = :member AND t.status = 'CLOSED' AND t.closed_at >= :since""",
    ).bind("tenant", tenantId).bind("member", memberId).bind("since", since.utc()).map { r -> AgentDay(r.long("closed"), r.long("successes"), r.longOrNull("talk"), r.longOrNull("wrap")) }.awaitOne()

    private companion object {
        /** Pendiente, le toca y nadie está hablando ya con ese cliente en otra campaña. */
        const val DUE = """k.status = 'PENDING' AND k.next_attempt_at <= :now
            AND NOT EXISTS (SELECT 1 FROM interaction o WHERE o.tenant_id = k.tenant_id AND o.customer_id = k.customer_id AND o.status IN ('DIALING','WAITING','OFFERED','ACTIVE','WRAP_UP'))"""
        val ABSENT: Duration = Duration.ofSeconds(90)
        val ANSWER_INBOUND: Duration = Duration.ofSeconds(45)
        val REVIEW_OUTBOUND: Duration = Duration.ofMinutes(5)
        val PROMISE_GRACE: Duration = Duration.ofHours(1)
    }
}

@Repository
class R2dbcSupervisionRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : SupervisionRepository {
    /** El estado de cada persona es visible para toda la supervisión; con quién habla, solo si su institución lo es. */
    override suspend fun agents(tenantId: UUID, scope: InstitutionScope): List<LiveAgent> = db.sql(
        """SELECT a.member_id, m.display_name, a.state, p.name AS pause_name, p.max_minutes, a.since, i.id AS interaction_id, coalesce(i.node IS NOT NULL AND i.status = 'ACTIVE', false) AS on_switch, k.name AS campaign_name, c.name AS customer_name FROM contact_agent a
           JOIN member m ON m.tenant_id = a.tenant_id AND m.id = a.member_id LEFT JOIN pause_reason p ON p.tenant_id = a.tenant_id AND p.id = a.pause_id
           LEFT JOIN interaction i ON i.tenant_id = a.tenant_id AND i.agent_id = a.member_id AND i.status IN $OPEN AND ${inScope("i.institution_id")}
           LEFT JOIN contact_campaign k ON k.tenant_id = i.tenant_id AND k.id = i.campaign_id LEFT JOIN customer c ON c.tenant_id = i.tenant_id AND c.id = i.customer_id
           WHERE a.tenant_id = :tenant AND a.state <> 'OFFLINE' ORDER BY lower(m.display_name), a.member_id""",
    ).bind("tenant", tenantId).bindScope(scope).map { r ->
        LiveAgent(
            r.uuid("member_id"), r.text("display_name"), AgentState.valueOf(r.text("state")), r.textOrNull("pause_name"), r.intOrNull("max_minutes"), r.instant("since"), r.uuidOrNull("interaction_id"),
            r.textOrNull("campaign_name"), r.textOrNull("customer_name"), r.bool("on_switch"),
        )
    }.flow().toList()

    override suspend fun queues(tenantId: UUID, scope: InstitutionScope, since: Instant): List<LiveQueue> = db.sql(
        """SELECT q.id, q.name, q.sla_seconds, q.sla_target, s.* FROM contact_queue q CROSS JOIN LATERAL (
               SELECT count(*) FILTER (WHERE i.status = 'WAITING') AS waiting, min(i.created_at) FILTER (WHERE i.status = 'WAITING') AS oldest,
                   count(*) FILTER (WHERE i.started_at IS NOT NULL) AS answered, count(*) FILTER (WHERE i.started_at - i.created_at <= make_interval(secs => q.sla_seconds)) AS in_time,
                   count(*) FILTER (WHERE i.status = 'ABANDONED') AS abandoned
               FROM interaction i WHERE i.tenant_id = q.tenant_id AND i.queue_id = q.id AND i.queued AND (i.created_at >= :since OR i.status = 'WAITING') AND ${inScope("i.institution_id")}) s
           WHERE q.tenant_id = :tenant AND (q.active OR s.waiting > 0) ORDER BY lower(q.name)""",
    ).bind("tenant", tenantId).bind("since", since.utc()).bindScope(scope).map { r ->
        LiveQueue(r.uuid("id"), r.text("name"), r.int("sla_seconds"), r.int("sla_target"), r.long("waiting"), r.instantOrNull("oldest"), r.long("answered"), r.long("in_time"), r.long("abandoned"))
    }.flow().toList()

    override suspend fun interactions(tenantId: UUID, scope: InstitutionScope, filter: InteractionFilter, after: UUID?, limit: Int): List<InteractionView> = db.sql(
        """$INTERACTION_VIEW WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:status::text IS NULL OR t.status = :status) AND (:campaign::uuid IS NULL OR t.campaign_id = :campaign)
           AND (:agent::uuid IS NULL OR t.agent_id = :agent) AND (:disposition::uuid IS NULL OR d.id = :disposition OR d.parent_id = :disposition)
           AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (:after::uuid IS NULL OR (t.created_at, t.id) < (SELECT a.created_at, a.id FROM interaction a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY t.created_at DESC, t.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("status", filter.status?.name).bindOrNull("campaign", filter.campaignId).bindOrNull("agent", filter.agentId)
        .bindOrNull("disposition", filter.dispositionId).bindOrNull("customers", filter.customers?.toTypedArray()).bindOrNull("after", after).bind("limit", limit).map { r -> r.toInteractionView(mapper) }.flow().toList()

    override suspend fun review(tenantId: UUID, interactionId: UUID): Review? =
        db.sql("SELECT * FROM quality_review WHERE tenant_id = :tenant AND interaction_id = :id").bind("tenant", tenantId).bind("id", interactionId)
            .map { r -> Review(r.int("score"), r.text("comment"), r.text("reviewed_by"), r.instant("reviewed_at")) }.awaitSingleOrNull()

    override suspend fun insertReview(tenantId: UUID, interactionId: UUID, review: Review) =
        db.sql("INSERT INTO quality_review (tenant_id, interaction_id, score, comment, reviewed_by, reviewed_at) VALUES (:tenant, :id, :score, :comment, :by, :at)").bind("tenant", tenantId)
            .bind("id", interactionId).bind("score", review.score).bind("comment", review.comment).bind("by", review.reviewedBy).bind("at", review.reviewedAt.utc()).await()

    override suspend fun report(tenantId: UUID, scope: InstitutionScope, since: Instant, now: Instant): Report {
        fun query(sql: String) = db.sql(sql).bind("tenant", tenantId).bindScope(scope).bind("since", since.utc())
        val closed = "t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND t.status = 'CLOSED' AND t.closed_at >= :since"
        val results = query("SELECT t.campaign_id, t.result, count(*) AS n FROM interaction t WHERE $closed GROUP BY t.campaign_id, t.result")
            .map { r -> Triple(r.uuid("campaign_id"), DispositionResult.valueOf(r.text("result")), r.long("n")) }.flow().toList().groupBy { it.first }
        val campaigns = query(
            """SELECT k.id, k.name, k.direction, count(*) FILTER (WHERE t.status = 'CLOSED') AS closed, count(*) FILTER (WHERE t.status = 'ABANDONED') AS abandoned FROM interaction t
               JOIN contact_campaign k ON k.tenant_id = t.tenant_id AND k.id = t.campaign_id WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND t.status IN ('CLOSED','ABANDONED')
               AND t.closed_at >= :since GROUP BY k.id, k.name, k.direction ORDER BY lower(k.name)""",
        ).map { r -> CampaignTotal(r.uuid("id"), r.text("name"), Direction.valueOf(r.text("direction")), r.long("closed"), emptyMap(), r.long("abandoned")) }.flow().toList()
            .map { c -> c.copy(results = results[c.campaignId].orEmpty().associate { it.second to it.third }) }
        // Las desactivadas también salen: una tipificación usada no desaparece de los reportes.
        val dispositions = query(
            """SELECT d.id, d.name, p.name AS parent_name, d.category, d.active, count(*) AS n FROM interaction t JOIN disposition d ON d.tenant_id = t.tenant_id AND d.id = t.disposition_id
               LEFT JOIN disposition p ON p.tenant_id = d.tenant_id AND p.id = d.parent_id WHERE $closed GROUP BY d.id, d.name, p.name, d.category, d.active ORDER BY n DESC, lower(d.name)""",
        ).map { r -> DispositionTotal(r.uuid("id"), r.text("name"), r.textOrNull("parent_name"), r.textOrNull("category"), r.bool("active"), r.long("n")) }.flow().toList()
        val agents = query(
            """SELECT m.id, m.display_name, count(*) AS closed, count(*) FILTER (WHERE t.result = 'SUCCESS') AS successes, $TALK, $WRAP, avg(r.score)::bigint AS quality FROM interaction t
               JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.agent_id LEFT JOIN quality_review r ON r.tenant_id = t.tenant_id AND r.interaction_id = t.id
               WHERE $closed GROUP BY m.id, m.display_name ORDER BY closed DESC, lower(m.display_name)""",
        ).map { r -> AgentTotal(r.uuid("id"), r.text("display_name"), r.long("closed"), r.long("successes"), r.longOrNull("talk"), r.longOrNull("wrap"), r.longOrNull("quality")) }.flow().toList()
        // Cada estado dura hasta el siguiente. Se mira un mes antes del periodo para saber en qué estado empezó.
        val states = db.sql(
            """SELECT m.id, m.display_name, s.state, p.name AS pause_name, sum(extract(epoch FROM least(coalesce(s.until, :now), :now) - greatest(s.at, :since)))::bigint AS seconds FROM (
                   SELECT l.member_id, l.state, l.pause_id, l.at, lead(l.at) OVER (PARTITION BY l.member_id ORDER BY l.seq) AS until FROM contact_agent_log l WHERE l.tenant_id = :tenant AND l.at >= :margin
               ) s JOIN member m ON m.tenant_id = :tenant AND m.id = s.member_id LEFT JOIN pause_reason p ON p.tenant_id = :tenant AND p.id = s.pause_id
               WHERE s.state <> 'OFFLINE' AND coalesce(s.until, :now) > :since GROUP BY m.id, m.display_name, s.state, p.name ORDER BY lower(m.display_name), m.id, seconds DESC""",
        ).bind("tenant", tenantId).bind("since", since.utc()).bind("now", now.utc()).bind("margin", (since - Duration.ofDays(30)).utc())
            .map { r -> StateTotal(r.uuid("id"), r.text("display_name"), AgentState.valueOf(r.text("state")), r.textOrNull("pause_name"), r.long("seconds")) }.flow().toList()
        return Report(campaigns, dispositions, agents, states)
    }
}
