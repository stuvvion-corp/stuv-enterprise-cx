package org.stuvvion.cx.intelligence.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingle
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.intelligence.application.AiOutcome
import org.stuvvion.cx.intelligence.application.AiPurpose
import org.stuvvion.cx.intelligence.application.AiStatus
import org.stuvvion.cx.intelligence.application.AiUse
import org.stuvvion.cx.intelligence.application.AiUseRepository
import org.stuvvion.cx.intelligence.application.DialogueRepository
import org.stuvvion.cx.intelligence.application.DialogueRow
import org.stuvvion.cx.intelligence.application.DialogueTopic
import org.stuvvion.cx.intelligence.application.Heard
import org.stuvvion.cx.intelligence.application.PendingRecording
import org.stuvvion.cx.intelligence.application.Proposal
import org.stuvvion.cx.intelligence.application.ProposalStatus
import org.stuvvion.cx.intelligence.application.ProposalView
import org.stuvvion.cx.intelligence.application.QualityRepository
import org.stuvvion.cx.intelligence.application.SpeechFilter
import org.stuvvion.cx.intelligence.application.SpeechReport
import org.stuvvion.cx.intelligence.application.TalkAverages
import org.stuvvion.cx.intelligence.application.TopicCount
import org.stuvvion.cx.intelligence.domain.CriterionResult
import org.stuvvion.cx.intelligence.domain.Dialogue
import org.stuvvion.cx.intelligence.domain.Scorecard
import org.stuvvion.cx.intelligence.domain.ScorecardPlan
import org.stuvvion.cx.intelligence.domain.Speaker
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.intelligence.domain.Talk
import org.stuvvion.cx.intelligence.domain.Topic
import org.stuvvion.cx.intelligence.domain.TopicHit
import org.stuvvion.cx.intelligence.domain.TopicPlan
import org.stuvvion.cx.intelligence.domain.Turn
import org.stuvvion.cx.intelligence.domain.masked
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
import tools.jackson.module.kotlin.readValue

/** parts = las transcripciones de la llamada, cada una con el momento en que empezó. */
private const val CALLS = """SELECT 'CALL' AS kind, i.id AS subject_id, i.institution_id, i.queue_id, i.agent_id, i.closed_at AS happened_at, p.separated, p.parts, '{}'::text[] AS names, NULL::bigint AS first_reply
    FROM interaction i JOIN LATERAL (
        SELECT jsonb_agg(jsonb_build_object('at', (extract(epoch FROM r.started_at) * 1000)::bigint, 'turns', t.turns) ORDER BY r.started_at) AS parts, bool_and(t.separated) AS separated
        FROM telecom_call c JOIN telecom_recording r ON r.tenant_id = c.tenant_id AND r.call_id = c.id JOIN transcript t ON t.recording_id = r.id AND t.status = 'DONE'
        WHERE c.tenant_id = i.tenant_id AND c.interaction_id = i.id
    ) p ON p.parts IS NOT NULL WHERE i.tenant_id = :tenant AND i.status = 'CLOSED'"""

/** Sin notas internas ni mensajes automáticos. */
private const val CHATS = """SELECT 'CHAT' AS kind, v.id AS subject_id, v.institution_id, v.queue_id, v.agent_id, v.closed_at AS happened_at, true AS separated, coalesce(p.parts, '[]') AS parts,
        array_remove(ARRAY[k.display_name, u.name], NULL) AS names, CASE WHEN v.origin = 'INBOUND' THEN extract(epoch FROM v.first_reply_at - v.created_at)::bigint END AS first_reply
    FROM conversation v JOIN channel_contact k ON k.tenant_id = v.tenant_id AND k.id = v.contact_id LEFT JOIN customer u ON u.tenant_id = v.tenant_id AND u.id = v.customer_id
    LEFT JOIN LATERAL (
        SELECT jsonb_agg(jsonb_build_object('in', m.direction = 'IN', 'text', m.body, 'at', (extract(epoch FROM m.created_at) * 1000)::bigint) ORDER BY m.seq) AS parts
        FROM conversation_message m WHERE m.tenant_id = v.tenant_id AND m.conversation_id = v.id AND m.body <> '' AND (m.direction = 'IN' OR (m.direction = 'OUT' AND m.author_id IS NOT NULL))
    ) p ON true WHERE v.tenant_id = :tenant AND v.status = 'CLOSED'"""

private fun stale(kind: String, subject: String) =
    "NOT EXISTS (SELECT 1 FROM dialogue d WHERE d.tenant_id = :tenant AND d.kind = '$kind' AND d.subject_id = $subject AND d.analysed_at >= coalesce((SELECT max(changed_at) FROM speech_topic WHERE tenant_id = :tenant), '-infinity'))"

@Repository
class R2dbcDialogueRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : DialogueRepository {
    private data class CallPart(val at: Long, val turns: List<Turn>)
    private data class ChatPart(val `in`: Boolean, val text: String, val at: Long)

    // ---- transcripciones ----
    override suspend fun claimRecordings(tenantId: UUID, since: Instant, now: Instant, retryAt: Instant, limit: Int, engine: String): List<PendingRecording> = db.sql(
        """WITH due AS (
               SELECT r.id, c.interaction_id, u.name FROM telecom_recording r JOIN telecom_call c ON c.tenant_id = r.tenant_id AND c.id = r.call_id JOIN interaction i ON i.tenant_id = c.tenant_id AND i.id = c.interaction_id
               LEFT JOIN customer u ON u.tenant_id = i.tenant_id AND u.id = i.customer_id LEFT JOIN transcript t ON t.recording_id = r.id
               WHERE r.tenant_id = :tenant AND r.seconds > 0 AND r.deleted_at IS NULL AND r.started_at >= :since AND (t.recording_id IS NULL OR (t.status = 'RUNNING' AND t.retry_at <= :now)) ORDER BY r.started_at LIMIT :limit
           ), claimed AS (
               INSERT INTO transcript (recording_id, tenant_id, status, attempts, retry_at, engine, updated_at) SELECT id, :tenant, 'RUNNING', 1, :retry, :engine, :now FROM due
               ON CONFLICT (recording_id) DO UPDATE SET attempts = transcript.attempts + 1, retry_at = :retry, engine = :engine, updated_at = :now WHERE transcript.status = 'RUNNING' AND transcript.retry_at <= :now RETURNING recording_id
           ) SELECT due.* FROM due JOIN claimed ON claimed.recording_id = due.id""",
    ).bind("tenant", tenantId).bind("since", since.utc()).bind("now", now.utc()).bind("retry", retryAt.utc()).bind("limit", limit).bind("engine", engine)
        .map { r -> PendingRecording(r.uuid("id"), r.uuid("interaction_id"), listOfNotNull(r.textOrNull("name"))) }.flow().toList()

    override suspend fun saveTranscript(tenantId: UUID, recordingId: UUID, heard: Heard, now: Instant) = db.sql(
        "UPDATE transcript SET status = 'DONE', turns = :turns, separated = :separated, retry_at = NULL, updated_at = :now WHERE tenant_id = :tenant AND recording_id = :id AND status = 'RUNNING'",
    ).bind("turns", mapper.toJson(heard.turns)).bind("separated", heard.separated).bind("now", now.utc()).bind("tenant", tenantId).bind("id", recordingId).await()

    override suspend fun failTranscript(tenantId: UUID, recordingId: UUID, attempts: Int, retryAt: Instant, now: Instant) = db.sql(
        "UPDATE transcript SET status = CASE WHEN attempts >= :attempts THEN 'FAILED' ELSE 'RUNNING' END, retry_at = :retry, updated_at = :now WHERE tenant_id = :tenant AND recording_id = :id AND status = 'RUNNING'",
    ).bind("attempts", attempts).bind("retry", retryAt.utc()).bind("now", now.utc()).bind("tenant", tenantId).bind("id", recordingId).await()

    override suspend fun forgetDeleted(tenantId: UUID, now: Instant) = db.sql(
        """WITH gone AS (
               UPDATE transcript t SET status = 'DELETED', turns = NULL, retry_at = NULL, updated_at = :now FROM telecom_recording r
               WHERE t.tenant_id = :tenant AND r.tenant_id = :tenant AND r.id = t.recording_id AND r.deleted_at IS NOT NULL AND t.status <> 'DELETED' RETURNING r.call_id
           ), said AS (
               SELECT d.id FROM gone JOIN telecom_call c ON c.id = gone.call_id JOIN dialogue d ON d.tenant_id = :tenant AND d.kind = 'CALL' AND d.subject_id = c.interaction_id
           ), quotes AS (
               UPDATE dialogue_topic q SET quote = '' FROM said WHERE q.tenant_id = :tenant AND q.dialogue_id = said.id
           ) UPDATE quality_proposal p SET results = (SELECT jsonb_agg(e || '{"evidence": null}') FROM jsonb_array_elements(p.results) e), version = version + 1 FROM said WHERE p.tenant_id = :tenant AND p.dialogue_id = said.id""",
    ).bind("tenant", tenantId).bind("now", now.utc()).await()

    // ---- análisis ----
    override suspend fun toAnalyse(tenantId: UUID, since: Instant, limit: Int): List<Dialogue> {
        val calls = db.sql(
            """$CALLS AND i.closed_at >= :since AND ${stale("CALL", "i.id")} AND NOT EXISTS (
                   SELECT 1 FROM telecom_call c JOIN telecom_recording r ON r.tenant_id = c.tenant_id AND r.call_id = c.id JOIN transcript t ON t.recording_id = r.id AND t.status = 'RUNNING' WHERE c.tenant_id = i.tenant_id AND c.interaction_id = i.id)
               ORDER BY i.closed_at DESC LIMIT :limit""",
        ).bind("tenant", tenantId).bind("since", since.utc()).bind("limit", limit).map { r -> r.toDialogue() }.flow().toList()
        if (calls.size == limit) return calls
        return calls + db.sql("$CHATS AND v.closed_at >= :since AND ${stale("CHAT", "v.id")} ORDER BY v.closed_at DESC LIMIT :limit")
            .bind("tenant", tenantId).bind("since", since.utc()).bind("limit", limit - calls.size).map { r -> r.toDialogue() }.flow().toList()
    }

    override suspend fun save(tenantId: UUID, dialogue: Dialogue, talk: Talk?, topics: List<TopicHit>, now: Instant): UUID {
        val id = db.sql(
            """INSERT INTO dialogue (id, tenant_id, kind, subject_id, institution_id, queue_id, agent_id, happened_at, separated, talk, analysed_at)
               VALUES (:id, :tenant, :kind, :subject, :institution, :queue, :agent, :at, :separated, :talk, :now)
               ON CONFLICT (tenant_id, kind, subject_id) DO UPDATE SET separated = :separated, talk = :talk, analysed_at = :now RETURNING id""",
        ).bind("id", dialogue.id).bind("tenant", tenantId).bind("kind", dialogue.kind.name).bind("subject", dialogue.subjectId).bindOrNull("institution", dialogue.institutionId).bindOrNull("queue", dialogue.queueId)
            .bindOrNull("agent", dialogue.agentId).bind("at", dialogue.happenedAt.utc()).bind("separated", dialogue.separated).bindOrNull<Json>("talk", talk?.let(mapper::toJson)).bind("now", now.utc()).map { r -> r.uuid("id") }.awaitSingle()
        db.sql("DELETE FROM dialogue_topic WHERE tenant_id = :tenant AND dialogue_id = :id").bind("tenant", tenantId).bind("id", id).await()
        for (hit in topics) db.sql("INSERT INTO dialogue_topic (tenant_id, dialogue_id, topic_id, hits, quote) VALUES (:tenant, :id, :topic, :hits, :quote)")
            .bind("tenant", tenantId).bind("id", id).bind("topic", hit.topicId).bind("hits", hit.hits).bind("quote", hit.quote).await()
        return id
    }

    override suspend fun find(tenantId: UUID, id: UUID): Dialogue? {
        val (kind, subject) = db.sql("SELECT kind, subject_id FROM dialogue WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.text("kind") to r.uuid("subject_id") }.awaitSingleOrNull() ?: return null
        return if (kind == SubjectKind.CALL.name) callOf(tenantId, subject) else db.sql("$CHATS AND v.id = :id").bind("tenant", tenantId).bind("id", subject).map { r -> r.toDialogue() }.awaitSingleOrNull()
    }

    override suspend fun callOf(tenantId: UUID, interactionId: UUID): Dialogue? = db.sql("$CALLS AND i.id = :id").bind("tenant", tenantId).bind("id", interactionId).map { r -> r.toDialogue() }.awaitSingleOrNull()

    private fun Readable.toDialogue(): Dialogue {
        val kind = SubjectKind.valueOf(text("kind"))
        val parts = get("parts", Json::class.java)!!.asString()
        val turns = if (kind == SubjectKind.CALL) mapper.readValue<List<CallPart>>(parts).let { all ->
            val first = all.minOf { it.at }
            all.flatMap { part -> part.turns.map { it.copy(startMs = it.startMs + part.at - first, endMs = it.endMs + part.at - first) } }
        } else mapper.readValue<List<ChatPart>>(parts).let { all ->
            val names = texts("names")
            all.map { Turn(if (it.`in`) Speaker.CUSTOMER else Speaker.AGENT, masked(it.text, names), it.at - all.first().at, it.at - all.first().at) }
        }
        return Dialogue(
            UUID.randomUUID(), kind, uuid("subject_id"), uuidOrNull("institution_id"), uuidOrNull("queue_id"), uuidOrNull("agent_id"), instant("happened_at"), bool("separated"), turns, get("first_reply", Long::class.javaObjectType),
        )
    }

    // ---- consultas ----
    private fun DatabaseClient.GenericExecuteSpec.bindFilter(tenantId: UUID, f: SpeechFilter, from: LocalDate = f.from, to: LocalDate = f.to) = bind("tenant", tenantId).bindScope(f.scope)
        .bind("from", from.atStartOfDay(f.zone).toInstant().utc()).bind("to", to.plusDays(1).atStartOfDay(f.zone).toInstant().utc()).bindOrNull("kind", f.kind?.name)

    private suspend fun total(tenantId: UUID, f: SpeechFilter, from: LocalDate, to: LocalDate): Long = db.sql("SELECT count(*) AS n FROM dialogue d WHERE $WITHIN").bindFilter(tenantId, f, from, to).map { r -> r.long("n") }.awaitSingle()

    private suspend fun counts(tenantId: UUID, f: SpeechFilter, from: LocalDate, to: LocalDate): Map<UUID, Long> =
        db.sql("SELECT q.topic_id, count(*) AS n FROM dialogue d JOIN dialogue_topic q ON q.tenant_id = d.tenant_id AND q.dialogue_id = d.id WHERE $WITHIN GROUP BY q.topic_id")
            .bindFilter(tenantId, f, from, to).map { r -> r.uuid("topic_id") to r.long("n") }.flow().toList().toMap()

    override suspend fun report(tenantId: UUID, filter: SpeechFilter): SpeechReport {
        val days = ChronoUnit.DAYS.between(filter.from, filter.to) + 1
        val (from, to) = filter.from.minusDays(days) to filter.from.minusDays(1)
        val total = total(tenantId, filter, filter.from, filter.to)
        val before = total(tenantId, filter, from, to)
        val now = counts(tenantId, filter, filter.from, filter.to)
        val old = counts(tenantId, filter, from, to)
        fun share(part: Long, whole: Long) = if (whole == 0L) null else 100.0 * part / whole
        val talk = db.sql(
            """SELECT count(*) AS calls, avg((talk->>'seconds')::float8) AS seconds, 100 * sum((talk->>'silenceSeconds')::float8) / nullif(sum((talk->>'seconds')::float8), 0) AS silence,
                   100 * sum((talk->>'agentSeconds')::float8) / nullif(sum((talk->>'agentSeconds')::float8 + (talk->>'customerSeconds')::float8), 0) AS agent, avg((talk->>'interruptions')::float8) AS interruptions
               FROM dialogue d WHERE $WITHIN AND talk IS NOT NULL""",
        ).bindFilter(tenantId, filter).map { r ->
            fun number(name: String) = r.get(name, Double::class.javaObjectType)
            TalkAverages(r.long("calls"), number("seconds"), number("silence"), number("agent"), number("interruptions"))
        }.awaitSingle()
        val topics = topics(tenantId).filter { it.plan.active || it.id in now }.map { TopicCount(it.id, it.plan.name, now[it.id] ?: 0, share(now[it.id] ?: 0, total) ?: 0.0, share(old[it.id] ?: 0, before)) }
        return SpeechReport(filter.from, filter.to, total, topics.sortedWith(compareByDescending<TopicCount> { it.dialogues }.thenBy { it.name.lowercase() }), talk)
    }

    override suspend fun page(tenantId: UUID, filter: SpeechFilter, after: UUID?, limit: Int): List<DialogueRow> = db.sql(
        """SELECT d.*, m.display_name AS agent_name, w.name AS queue_name, t.topics FROM dialogue d LEFT JOIN member m ON m.tenant_id = d.tenant_id AND m.id = d.agent_id LEFT JOIN contact_queue w ON w.tenant_id = d.tenant_id AND w.id = d.queue_id
           LEFT JOIN LATERAL (SELECT jsonb_agg(jsonb_build_object('topicId', q.topic_id, 'name', s.name, 'hits', q.hits, 'quote', q.quote) ORDER BY q.hits DESC, s.name) AS topics
               FROM dialogue_topic q JOIN speech_topic s ON s.tenant_id = q.tenant_id AND s.id = q.topic_id WHERE q.tenant_id = d.tenant_id AND q.dialogue_id = d.id) t ON true
           WHERE $WITHIN AND (:topic::uuid IS NULL OR EXISTS (SELECT 1 FROM dialogue_topic x WHERE x.tenant_id = d.tenant_id AND x.dialogue_id = d.id AND x.topic_id = :topic))
           AND (:after::uuid IS NULL OR (d.happened_at, d.id) < (SELECT a.happened_at, a.id FROM dialogue a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY d.happened_at DESC, d.id DESC LIMIT :limit""",
    ).bindFilter(tenantId, filter).bindOrNull("topic", filter.topicId).bindOrNull("after", after).bind("limit", limit).map { r ->
        DialogueRow(
            r.uuid("id"), SubjectKind.valueOf(r.text("kind")), r.uuid("subject_id"), r.uuidOrNull("institution_id"), r.textOrNull("agent_name"), r.textOrNull("queue_name"), r.instant("happened_at"),
            r.get("talk", Json::class.java)?.let { mapper.readValue<Talk>(it.asString()) }, r.get("topics", Json::class.java)?.let { mapper.readValue<List<DialogueTopic>>(it.asString()) }.orEmpty(),
        )
    }.flow().toList()

    // ---- temas ----
    override suspend fun topics(tenantId: UUID): List<Topic> = db.sql("SELECT * FROM speech_topic WHERE tenant_id = :tenant ORDER BY lower(name)").bind("tenant", tenantId)
        .map { r -> Topic(r.uuid("id"), TopicPlan(r.text("name"), r.textOrNull("speaker")?.let(Speaker::valueOf), r.texts("phrases"), r.bool("active")), r.long("version")) }.flow().toList()

    override suspend fun insertTopic(tenantId: UUID, topic: Topic, now: Instant) =
        db.sql("INSERT INTO speech_topic (id, tenant_id, name, speaker, phrases, active, changed_at) VALUES (:id, :tenant, :name, :speaker, :phrases, :active, :now)").bindTopic(tenantId, topic, now).await()

    override suspend fun updateTopic(tenantId: UUID, topic: Topic, now: Instant): Boolean = db.sql(
        "UPDATE speech_topic SET name = :name, speaker = :speaker, phrases = :phrases, active = :active, changed_at = :now, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version",
    ).bindTopic(tenantId, topic, now).bind("version", topic.version).fetch().awaitRowsUpdated() == 1L

    private fun DatabaseClient.GenericExecuteSpec.bindTopic(tenantId: UUID, topic: Topic, now: Instant) = bind("id", topic.id).bind("tenant", tenantId).bind("name", topic.plan.name).bindOrNull("speaker", topic.plan.speaker?.name)
        .bind("phrases", topic.plan.phrases.toTypedArray()).bind("active", topic.plan.active).bind("now", now.utc())

    private companion object { val WITHIN = "d.tenant_id = :tenant AND ${inScope("d.institution_id")} AND d.happened_at >= :from AND d.happened_at < :to AND (:kind::text IS NULL OR d.kind = :kind)" }
}

@Repository
class R2dbcQualityRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : QualityRepository {
    override suspend fun scorecards(tenantId: UUID): List<Scorecard> = db.sql("SELECT * FROM quality_scorecard WHERE tenant_id = :tenant ORDER BY lower(name)").bind("tenant", tenantId)
        .map { r -> Scorecard(r.uuid("id"), mapper.readValue<ScorecardPlan>(r.get("plan", Json::class.java)!!.asString()), r.long("version")) }.flow().toList()

    override suspend fun insert(tenantId: UUID, scorecard: Scorecard) = db.sql("INSERT INTO quality_scorecard (id, tenant_id, name, kind, plan, active) VALUES (:id, :tenant, :name, :kind, :plan, :active)")
        .bind("id", scorecard.id).bind("tenant", tenantId).bind("name", scorecard.plan.name).bind("kind", scorecard.plan.kind.name).bind("plan", mapper.toJson(scorecard.plan)).bind("active", scorecard.plan.active).await()

    override suspend fun update(tenantId: UUID, scorecard: Scorecard): Boolean = db.sql("UPDATE quality_scorecard SET name = :name, plan = :plan, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
        .bind("name", scorecard.plan.name).bind("plan", mapper.toJson(scorecard.plan)).bind("active", scorecard.plan.active).bind("tenant", tenantId).bind("id", scorecard.id).bind("version", scorecard.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun propose(tenantId: UUID, proposal: Proposal) = db.sql(
        """INSERT INTO quality_proposal (id, tenant_id, dialogue_id, scorecard_id, scorecard_version, results, score, status, created_at) VALUES (:id, :tenant, :dialogue, :card, :number, :results, :score, 'PROPOSED', :at)
           ON CONFLICT (tenant_id, dialogue_id) DO NOTHING""",
    ).bind("id", proposal.id).bind("tenant", tenantId).bind("dialogue", proposal.dialogueId).bind("card", proposal.scorecardId).bind("number", proposal.scorecardVersion).bind("results", mapper.toJson(proposal.results))
        .bindOrNull("score", proposal.score).bind("at", proposal.createdAt.utc()).await()

    override suspend fun page(tenantId: UUID, scope: InstitutionScope, status: ProposalStatus?, after: UUID?, limit: Int): List<ProposalView> = db.sql(
        """$VIEW AND ${inScope("d.institution_id")} AND (:status::text IS NULL OR p.status = :status)
           AND (:after::uuid IS NULL OR (p.created_at, p.id) < (SELECT a.created_at, a.id FROM quality_proposal a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY p.created_at DESC, p.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("status", status?.name).bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): ProposalView? = db.sql("$VIEW AND p.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun update(tenantId: UUID, proposal: Proposal): Boolean = db.sql(
        """UPDATE quality_proposal SET results = :results, score = :score, status = :status, final_score = :final, note = :note, decided_by = :by, decided_at = :at, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version AND status = 'PROPOSED'""",
    ).bind("results", mapper.toJson(proposal.results)).bindOrNull("score", proposal.score).bind("status", proposal.status.name).bindOrNull("final", proposal.finalScore).bindOrNull("note", proposal.note).bindOrNull("by", proposal.decidedBy)
        .bindOrNull("at", proposal.decidedAt?.utc()).bind("tenant", tenantId).bind("id", proposal.id).bind("version", proposal.version).fetch().awaitRowsUpdated() == 1L

    private fun Readable.toView() = ProposalView(
        Proposal(
            uuid("id"), uuid("dialogue_id"), uuid("scorecard_id"), long("scorecard_version"), mapper.readValue<List<CriterionResult>>(get("results", Json::class.java)!!.asString()), intOrNull("score"), instant("created_at"),
            ProposalStatus.valueOf(text("status")), intOrNull("final_score"), textOrNull("note"), textOrNull("decided_by"), instantOrNull("decided_at"), long("version"),
        ),
        SubjectKind.valueOf(text("kind")), uuid("subject_id"), uuidOrNull("institution_id"), uuidOrNull("agent_id"), textOrNull("agent_name"), textOrNull("queue_name"), text("scorecard_name"), instant("happened_at"),
    )

    private companion object {
        const val VIEW = """SELECT p.*, d.kind, d.subject_id, d.institution_id, d.agent_id, d.happened_at, m.display_name AS agent_name, w.name AS queue_name, s.name AS scorecard_name FROM quality_proposal p
            JOIN dialogue d ON d.tenant_id = p.tenant_id AND d.id = p.dialogue_id JOIN quality_scorecard s ON s.tenant_id = p.tenant_id AND s.id = p.scorecard_id
            LEFT JOIN member m ON m.tenant_id = d.tenant_id AND m.id = d.agent_id LEFT JOIN contact_queue w ON w.tenant_id = d.tenant_id AND w.id = d.queue_id WHERE p.tenant_id = :tenant"""
    }
}

@Repository
class R2dbcAiUseRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : AiUseRepository {
    override suspend fun insert(tenantId: UUID, use: AiUse) = db.sql(
        """INSERT INTO ai_use (id, tenant_id, purpose, subject_kind, subject_id, institution_id, requested_by, requested_at, prompt_version, model, status)
           VALUES (:id, :tenant, :purpose, :kind, :subject, :institution, :by, :at, :prompt, :model, :status)""",
    ).bind("id", use.id).bind("tenant", tenantId).bind("purpose", use.purpose.name).bind("kind", use.subjectKind.name).bind("subject", use.subjectId).bindOrNull("institution", use.institutionId).bind("by", use.requestedBy)
        .bind("at", use.requestedAt.utc()).bind("prompt", use.promptVersion).bind("model", use.model).bind("status", use.status.name).await()

    override suspend fun finish(tenantId: UUID, use: AiUse) = db.sql(
        "UPDATE ai_use SET status = :status, model = :model, input_tokens = :input, output_tokens = :output, millis = :millis, output = :value WHERE tenant_id = :tenant AND id = :id AND status = 'PENDING'",
    ).bind("status", use.status.name).bind("model", use.model).bindOrNull("input", use.inputTokens).bindOrNull("output", use.outputTokens).bindOrNull("millis", use.millis).bindOrNull<Json>("value", use.output?.let(mapper::toJson))
        .bind("tenant", tenantId).bind("id", use.id).await()

    override suspend fun find(tenantId: UUID, id: UUID): AiUse? = db.sql("SELECT * FROM ai_use WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toUse() }.awaitSingleOrNull()

    override suspend fun since(tenantId: UUID, at: Instant): Int = db.sql("SELECT count(*)::int AS n FROM ai_use WHERE tenant_id = :tenant AND requested_at >= :at").bind("tenant", tenantId).bind("at", at.utc()).map { r -> r.int("n") }.awaitSingle()

    override suspend fun page(tenantId: UUID, scope: InstitutionScope, after: UUID?, limit: Int): List<AiUse> = db.sql(
        """SELECT * FROM ai_use WHERE tenant_id = :tenant AND ${inScope("institution_id")} AND (:after::uuid IS NULL OR (requested_at, id) < (SELECT a.requested_at, a.id FROM ai_use a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY requested_at DESC, id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("after", after).bind("limit", limit).map { r -> r.toUse() }.flow().toList()

    override suspend fun setOutcome(tenantId: UUID, id: UUID, outcome: AiOutcome) = db.sql("UPDATE ai_use SET outcome = :outcome WHERE tenant_id = :tenant AND id = :id").bind("outcome", outcome.name).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun forgetOutputs(tenantId: UUID, before: Instant) = db.sql("UPDATE ai_use SET output = NULL WHERE tenant_id = :tenant AND requested_at < :before AND output IS NOT NULL").bind("tenant", tenantId).bind("before", before.utc()).await()

    private fun Readable.toUse() = AiUse(
        uuid("id"), AiPurpose.valueOf(text("purpose")), SubjectKind.valueOf(text("subject_kind")), uuid("subject_id"), uuidOrNull("institution_id"), text("requested_by"), instant("requested_at"), text("prompt_version"), text("model"),
        AiStatus.valueOf(text("status")), get("input_tokens", Long::class.javaObjectType), get("output_tokens", Long::class.javaObjectType), get("millis", Long::class.javaObjectType), jsonOrNull("output", mapper), textOrNull("outcome")?.let(AiOutcome::valueOf),
    )
}
