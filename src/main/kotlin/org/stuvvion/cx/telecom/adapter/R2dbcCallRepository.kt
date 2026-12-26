package org.stuvvion.cx.telecom.adapter

import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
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
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.api.CallState
import org.stuvvion.cx.telecom.application.AttemptView
import org.stuvvion.cx.telecom.application.CallRepository
import org.stuvvion.cx.telecom.application.Device
import org.stuvvion.cx.telecom.application.MenuReport
import org.stuvvion.cx.telecom.application.Recording
import org.stuvvion.cx.telecom.application.TrunkHealth
import org.stuvvion.cx.telecom.application.TrunkTotals
import org.stuvvion.cx.telecom.domain.Attempt
import org.stuvvion.cx.telecom.domain.Call
import org.stuvvion.cx.telecom.domain.Failure
import org.stuvvion.cx.telecom.domain.Line
import org.stuvvion.cx.telecom.domain.Stage
import org.stuvvion.cx.telecom.domain.Voicemail

@Repository
class R2dbcCallRepository(private val db: DatabaseClient, private val signals: Signals) : CallRepository {
    private fun query(sql: String, tenantId: UUID) = db.sql(sql).bind("tenant", tenantId)

    // ---- llamadas ----
    override suspend fun insert(tenantId: UUID, call: Call) { query(
        """INSERT INTO telecom_call (id, tenant_id, interaction_id, direction, phone, own_number, route_id, node, created_at, channel, member_id, status, held, recorded, muted_recording, answered_at, ended_at, outcome, stage, menu_id, steps, helper_id, joined, detect_machines, machine)
           VALUES (:id, :tenant, :interaction, :direction, :phone, :own, :route, :node, :created, :channel, :member, :status, :held, :recorded, :paused, :answered, :ended, :outcome, :stage, :menu, :steps, :helper, :joined, :detect, :machine)""", tenantId,
    ).bind("direction", if (call.inbound) "INBOUND" else "OUTBOUND").bind("phone", call.phone).bind("own", call.ownNumber).bindOrNull("route", call.routeId)
        .bind("detect", call.detectMachines).bind("node", call.node).bind("created", call.createdAt.utc()).bindProgress(call).await()
        changed(tenantId, call)
    }

    override suspend fun update(tenantId: UUID, call: Call) { query(
        """UPDATE telecom_call SET interaction_id = :interaction, channel = :channel, member_id = :member, status = :status, held = :held, recorded = :recorded, muted_recording = :paused, answered_at = :answered, ended_at = :ended,
           outcome = :outcome, stage = :stage, menu_id = :menu, steps = :steps, helper_id = :helper, joined = :joined, machine = :machine WHERE tenant_id = :tenant AND id = :id""", tenantId,
    ).bindProgress(call).await()
        changed(tenantId, call)
    }

    private suspend fun changed(tenantId: UUID, call: Call) { changed(tenantId, call.memberId); changed(tenantId, call.helperId) }

    /** Quien atiende ve en su escritorio cómo va la llamada y si su línea está abierta. */
    private suspend fun changed(tenantId: UUID, memberId: UUID?) { if (memberId != null) signals.changed(tenantId, Signal(Topic.DESK, memberId)) }

    private fun DatabaseClient.GenericExecuteSpec.bindProgress(c: Call) = bind("id", c.id).bind("channel", c.channel).bindOrNull("member", c.memberId).bind("status", c.state.name).bind("held", c.held)
        .bind("recorded", c.recorded).bind("paused", c.recordingPaused).bindOrNull("answered", c.answeredAt?.utc()).bindOrNull("ended", c.endedAt?.utc()).bindOrNull("outcome", c.outcome?.name)
        .bindOrNull("interaction", c.interactionId).bindOrNull("stage", c.stage?.name).bindOrNull("menu", c.menuId).bind("steps", c.steps).bindOrNull("helper", c.helperId).bind("joined", c.joined).bind("machine", c.machine)

    override suspend fun lockOpen(tenantId: UUID, interactionId: UUID): Call? =
        query("SELECT * FROM telecom_call WHERE tenant_id = :tenant AND interaction_id = :id AND status <> 'ENDED' FOR UPDATE", tenantId).bind("id", interactionId).map { r -> r.toCall() }.awaitSingleOrNull()

    override suspend fun lockByChannel(tenantId: UUID, channel: UUID): Call? =
        query("SELECT * FROM telecom_call WHERE tenant_id = :tenant AND channel = :channel AND status <> 'ENDED' FOR UPDATE", tenantId).bind("channel", channel).map { r -> r.toCall() }.awaitSingleOrNull()

    override suspend fun latest(tenantId: UUID, interactionId: UUID): Call? =
        query("SELECT * FROM telecom_call WHERE tenant_id = :tenant AND interaction_id = :id ORDER BY created_at DESC LIMIT 1", tenantId).bind("id", interactionId).map { r -> r.toCall() }.awaitSingleOrNull()

    override suspend fun open(tenantId: UUID): List<Call> =
        query("SELECT * FROM telecom_call WHERE tenant_id = :tenant AND status <> 'ENDED' ORDER BY created_at", tenantId).map { r -> r.toCall() }.flow().toList()

    /** Una llamada transferida sigue ocupando la troncal por la que vino: cuenta su canal, no la llamada. */
    override suspend fun openByTrunk(tenantId: UUID): Map<UUID, Int> =
        query("SELECT trunk_id, count(*) AS n FROM telecom_attempt WHERE tenant_id = :tenant AND ended_at IS NULL GROUP BY trunk_id", tenantId).map { r -> r.uuid("trunk_id") to r.long("n").toInt() }.flow().toList().toMap()

    private fun Readable.toCall() = Call(
        uuid("id"), uuidOrNull("interaction_id"), text("direction") == "INBOUND", text("phone"), text("own_number"), uuidOrNull("route_id"), text("node"), uuid("channel"), uuidOrNull("member_id"),
        CallState.valueOf(text("status")), bool("held"), bool("recorded"), bool("muted_recording"), instant("created_at"), instantOrNull("answered_at"), instantOrNull("ended_at"),
        textOrNull("outcome")?.let(CallOutcome::valueOf), textOrNull("stage")?.let(Stage::valueOf), uuidOrNull("menu_id"), int("steps"), uuidOrNull("helper_id"), bool("joined"), bool("detect_machines"), bool("machine"),
    )

    // ---- intentos ----
    override suspend fun insert(tenantId: UUID, attempt: Attempt) =
        query("INSERT INTO telecom_attempt (channel, tenant_id, call_id, trunk_id, position, started_at, answered_at) VALUES (:channel, :tenant, :call, :trunk, :position, :started, :answered)", tenantId)
            .bind("channel", attempt.channel).bind("call", attempt.callId).bind("trunk", attempt.trunkId).bind("position", attempt.position).bind("started", attempt.startedAt.utc())
            .bindOrNull("answered", attempt.answeredAt?.utc()).await()

    override suspend fun answerAttempt(tenantId: UUID, channel: UUID, at: Instant) =
        query("UPDATE telecom_attempt SET answered_at = :at WHERE tenant_id = :tenant AND channel = :channel", tenantId).bind("at", at.utc()).bind("channel", channel).await()

    override suspend fun closeAttempt(tenantId: UUID, channel: UUID, at: Instant, cause: String, sipStatus: Int?) =
        query("UPDATE telecom_attempt SET ended_at = :at, cause = :cause, sip_status = :sip WHERE tenant_id = :tenant AND channel = :channel AND ended_at IS NULL", tenantId)
            .bind("at", at.utc()).bind("cause", cause).bindOrNull("sip", sipStatus).bind("channel", channel).await()

    override suspend fun attempts(tenantId: UUID, callId: UUID): List<Attempt> =
        query("SELECT * FROM telecom_attempt WHERE tenant_id = :tenant AND call_id = :call ORDER BY position", tenantId).bind("call", callId).map { r -> r.toAttempt() }.flow().toList()

    override suspend fun attempts(tenantId: UUID, trunkId: UUID?, failures: Boolean, limit: Int): List<AttemptView> = query(
        """SELECT a.*, c.phone, c.direction, c.interaction_id, c.outcome, t.name AS trunk_name FROM telecom_attempt a JOIN telecom_call c ON c.tenant_id = a.tenant_id AND c.id = a.call_id
           JOIN telecom_trunk t ON t.tenant_id = a.tenant_id AND t.id = a.trunk_id WHERE a.tenant_id = :tenant AND (:trunk::uuid IS NULL OR a.trunk_id = :trunk)
           AND (NOT :failures OR $FAILED) ORDER BY a.started_at DESC, a.channel LIMIT :limit""", tenantId,
    ).bindOrNull("trunk", trunkId).bind("failures", failures).bind("limit", limit).map { r ->
        val attempt = r.toAttempt()
        // Lo que pasó en este camino, aunque la llamada siguiera por otro.
        val outcome = if (attempt.answeredAt != null) r.textOrNull("outcome")?.let(CallOutcome::valueOf) else attempt.cause?.let { Failure(it, attempt.sipStatus).outcome }
        AttemptView(attempt, r.text("phone"), r.text("direction") == "INBOUND", r.uuidOrNull("interaction_id") == null && r.text("direction") == "OUTBOUND", r.text("trunk_name"), outcome)
    }.flow().toList()

    override suspend fun totals(tenantId: UUID, since: Instant): List<TrunkTotals> = query(
        """SELECT a.trunk_id, count(*) AS attempts, count(a.answered_at) AS answered, count(*) FILTER (WHERE $FAILED) AS failed,
           coalesce(sum(extract(epoch FROM a.ended_at - a.answered_at)), 0)::bigint AS seconds FROM telecom_attempt a WHERE a.tenant_id = :tenant AND a.started_at >= :since GROUP BY a.trunk_id""", tenantId,
    ).bind("since", since.utc()).map { r -> TrunkTotals(r.uuid("trunk_id"), r.long("attempts"), r.long("answered"), r.long("failed"), r.long("seconds")) }.flow().toList()

    private fun Readable.toAttempt() = Attempt(
        uuid("channel"), uuid("call_id"), uuid("trunk_id"), int("position"), instant("started_at"), instantOrNull("answered_at"), instantOrNull("ended_at"), textOrNull("cause"), intOrNull("sip_status"),
    )

    // ---- líneas y teléfonos ----
    override suspend fun lines(tenantId: UUID): List<Line> = query("SELECT * FROM telecom_line WHERE tenant_id = :tenant", tenantId).map { r -> r.toLine() }.flow().toList()

    override suspend fun line(tenantId: UUID, memberId: UUID): Line? =
        query("SELECT * FROM telecom_line WHERE tenant_id = :tenant AND member_id = :member", tenantId).bind("member", memberId).map { r -> r.toLine() }.awaitSingleOrNull()

    override suspend fun openLine(tenantId: UUID, line: Line): Line? {
        val before = query("SELECT * FROM telecom_line WHERE tenant_id = :tenant AND member_id = :member FOR UPDATE", tenantId).bind("member", line.memberId).map { r -> r.toLine() }.awaitSingleOrNull()
        if (before?.channel != line.channel) query(
            """INSERT INTO telecom_line (tenant_id, member_id, node, channel, since) VALUES (:tenant, :member, :node, :channel, :since)
               ON CONFLICT (tenant_id, member_id) DO UPDATE SET node = excluded.node, channel = excluded.channel, since = excluded.since""", tenantId,
        ).bind("member", line.memberId).bind("node", line.node).bind("channel", line.channel).bind("since", line.since.utc()).await()
        changed(tenantId, line.memberId)
        return before
    }

    override suspend fun closeLine(tenantId: UUID, channel: UUID): Line? =
        query("DELETE FROM telecom_line WHERE tenant_id = :tenant AND channel = :channel RETURNING *", tenantId).bind("channel", channel).map { r -> r.toLine() }.awaitSingleOrNull()?.also { changed(tenantId, it.memberId) }

    private fun Readable.toLine() = Line(uuid("member_id"), text("node"), uuid("channel"), instant("since"))

    override suspend fun device(tenantId: UUID, memberId: UUID): Device? =
        query("SELECT * FROM telecom_device WHERE tenant_id = :tenant AND member_id = :member", tenantId).bind("member", memberId).map { r -> r.toDevice() }.awaitSingleOrNull()

    override suspend fun deviceNamed(tenantId: UUID, username: String): Device? =
        query("SELECT * FROM telecom_device WHERE tenant_id = :tenant AND username = :username", tenantId).bind("username", username).map { r -> r.toDevice() }.awaitSingleOrNull()

    override suspend fun saveDevice(tenantId: UUID, device: Device) = query(
        """INSERT INTO telecom_device (tenant_id, member_id, username, secret, created_at) VALUES (:tenant, :member, :username, :secret, :at)
           ON CONFLICT (tenant_id, member_id) DO UPDATE SET username = excluded.username, secret = excluded.secret, created_at = excluded.created_at""", tenantId,
    ).bind("member", device.memberId).bind("username", device.username).bind("secret", device.secret).bind("at", device.createdAt.utc()).await()

    private fun Readable.toDevice() = Device(uuid("member_id"), text("username"), get("secret", ByteArray::class.java)!!, instant("created_at"))

    // ---- grabaciones ----
    override suspend fun insert(tenantId: UUID, recording: Recording) = query("INSERT INTO telecom_recording (id, tenant_id, call_id, file, started_at) VALUES (:id, :tenant, :call, :file, :at)", tenantId)
        .bind("id", recording.id).bind("call", recording.callId).bind("file", recording.file).bind("at", recording.startedAt.utc()).await()

    override suspend fun recordings(tenantId: UUID, interactionId: UUID): List<Recording> =
        query("SELECT r.* FROM telecom_recording r JOIN telecom_call c ON c.tenant_id = r.tenant_id AND c.id = r.call_id WHERE r.tenant_id = :tenant AND c.interaction_id = :id ORDER BY r.started_at", tenantId)
            .bind("id", interactionId).map { r -> r.toRecording() }.flow().toList()

    override suspend fun finishRecording(tenantId: UUID, file: String, seconds: Int) =
        query("UPDATE telecom_recording SET seconds = :seconds WHERE tenant_id = :tenant AND file = :file AND seconds IS NULL", tenantId).bind("seconds", seconds).bind("file", file).await()

    override suspend fun recordingsBefore(tenantId: UUID, before: Instant, limit: Int): List<Recording> =
        query("SELECT * FROM telecom_recording WHERE tenant_id = :tenant AND deleted_at IS NULL AND started_at < :before ORDER BY started_at LIMIT :limit", tenantId)
            .bind("before", before.utc()).bind("limit", limit).map { r -> r.toRecording() }.flow().toList()

    override suspend fun unsealed(tenantId: UUID, abandoned: Instant, limit: Int): List<Recording> =
        query("SELECT * FROM telecom_recording WHERE tenant_id = :tenant AND deleted_at IS NULL AND sealed_at IS NULL AND (seconds IS NOT NULL OR started_at < :abandoned) ORDER BY started_at LIMIT :limit", tenantId)
            .bind("abandoned", abandoned.utc()).bind("limit", limit).map { r -> r.toRecording() }.flow().toList()

    override suspend fun markSealed(tenantId: UUID, recordingId: UUID, at: Instant): Boolean =
        query("UPDATE telecom_recording SET sealed_at = :at WHERE tenant_id = :tenant AND id = :id AND deleted_at IS NULL", tenantId).bind("at", at.utc()).bind("id", recordingId).fetch().awaitRowsUpdated() == 1L

    override suspend fun markDeleted(tenantId: UUID, recordingId: UUID, at: Instant) =
        query("UPDATE telecom_recording SET deleted_at = :at WHERE tenant_id = :tenant AND id = :id", tenantId).bind("at", at.utc()).bind("id", recordingId).await()

    private fun Readable.toRecording() = Recording(uuid("id"), uuid("call_id"), text("file"), instant("started_at"), intOrNull("seconds"), instantOrNull("deleted_at") != null)

    // ---- menús ----
    override suspend fun insertChoice(tenantId: UUID, call: Call, key: String?, at: Instant) =
        query("INSERT INTO telecom_menu_choice (tenant_id, call_id, step, menu_id, key, at) VALUES (:tenant, :call, :step, :menu, :key, :at) ON CONFLICT DO NOTHING", tenantId)
            .bind("call", call.id).bind("step", call.steps).bind("menu", call.menuId!!).bindOrNull("key", key).bind("at", at.utc()).await()

    override suspend fun choices(tenantId: UUID, from: Instant, to: Instant): List<MenuReport> {
        val chosen = query("SELECT menu_id, key, count(*) AS n FROM telecom_menu_choice WHERE tenant_id = :tenant AND at >= :from AND at < :to GROUP BY menu_id, key ORDER BY key", tenantId)
            .bind("from", from.utc()).bind("to", to.utc()).map { r -> Triple(r.uuid("menu_id"), r.textOrNull("key"), r.long("n")) }.flow().toList().groupBy { it.first }
        // Quien no marcó nada también termina en el menú si eso lleva a colgar: solo cuenta quien se fue antes de salir de él.
        val hungUp = query(
            """SELECT c.menu_id, count(*) AS n FROM telecom_call c WHERE c.tenant_id = :tenant AND c.stage = 'MENU' AND c.outcome = 'LEFT_MENU' AND c.ended_at >= :from AND c.ended_at < :to
               AND NOT EXISTS (SELECT 1 FROM telecom_menu_choice m WHERE m.tenant_id = c.tenant_id AND m.call_id = c.id AND m.step = c.steps) GROUP BY c.menu_id""", tenantId,
        )
            .bind("from", from.utc()).bind("to", to.utc()).map { r -> r.uuid("menu_id") to r.long("n") }.flow().toList().toMap()
        return (chosen.keys + hungUp.keys).map { menu ->
            val keys = chosen[menu].orEmpty()
            val none = keys.filter { it.second == null }.sumOf { it.third }
            MenuReport(menu, "", keys.sumOf { it.third }, keys.filter { it.second != null }.associate { it.second!! to it.third }, none, hungUp[menu] ?: 0)
        }
    }

    // ---- buzón ----
    override suspend fun insert(tenantId: UUID, voicemail: Voicemail) =
        query("INSERT INTO telecom_voicemail (id, tenant_id, institution_id, call_id, phone, own_number, file, created_at) VALUES (:id, :tenant, :institution, :call, :phone, :own, :file, :at)", tenantId)
            .bind("id", voicemail.id).bindOrNull("institution", voicemail.institutionId).bind("call", voicemail.callId).bind("phone", voicemail.phone).bind("own", voicemail.ownNumber).bind("file", voicemail.file)
            .bind("at", voicemail.createdAt.utc()).await()

    override suspend fun finishVoicemail(tenantId: UUID, file: String, seconds: Int): Voicemail? =
        query("UPDATE telecom_voicemail SET seconds = :seconds WHERE tenant_id = :tenant AND file = :file AND seconds IS NULL RETURNING *", tenantId).bind("seconds", seconds).bind("file", file)
            .map { r -> r.toVoicemail() }.awaitSingleOrNull()

    override suspend fun voicemails(tenantId: UUID, scope: InstitutionScope, pending: Boolean, limit: Int): List<Voicemail> = query(
        "SELECT * FROM telecom_voicemail WHERE tenant_id = :tenant AND seconds >= 2 AND (NOT :pending OR attended_at IS NULL) AND ${inScope("institution_id")} ORDER BY created_at DESC, id LIMIT :limit", tenantId,
    ).bind("pending", pending).bindScope(scope).bind("limit", limit).map { r -> r.toVoicemail() }.flow().toList()

    override suspend fun voicemail(tenantId: UUID, id: UUID): Voicemail? =
        query("SELECT * FROM telecom_voicemail WHERE tenant_id = :tenant AND id = :id", tenantId).bind("id", id).map { r -> r.toVoicemail() }.awaitSingleOrNull()

    override suspend fun attendVoicemail(tenantId: UUID, id: UUID, by: String, note: String?, at: Instant): Boolean =
        query("UPDATE telecom_voicemail SET attended_at = :at, attended_by = :by, note = :note WHERE tenant_id = :tenant AND id = :id AND attended_at IS NULL", tenantId)
            .bind("at", at.utc()).bind("by", by).bindOrNull("note", note).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun voicemailsBefore(tenantId: UUID, before: Instant, limit: Int): List<Voicemail> =
        query("SELECT * FROM telecom_voicemail WHERE tenant_id = :tenant AND deleted_at IS NULL AND created_at < :before ORDER BY created_at LIMIT :limit", tenantId)
            .bind("before", before.utc()).bind("limit", limit).map { r -> r.toVoicemail() }.flow().toList()

    override suspend fun unsealedVoicemails(tenantId: UUID, abandoned: Instant, limit: Int): List<Voicemail> =
        query("SELECT * FROM telecom_voicemail WHERE tenant_id = :tenant AND deleted_at IS NULL AND sealed_at IS NULL AND (seconds IS NOT NULL OR created_at < :abandoned) ORDER BY created_at LIMIT :limit", tenantId)
            .bind("abandoned", abandoned.utc()).bind("limit", limit).map { r -> r.toVoicemail() }.flow().toList()

    override suspend fun markVoicemailSealed(tenantId: UUID, id: UUID, at: Instant): Boolean =
        query("UPDATE telecom_voicemail SET sealed_at = :at WHERE tenant_id = :tenant AND id = :id AND deleted_at IS NULL", tenantId).bind("at", at.utc()).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun markVoicemailDeleted(tenantId: UUID, id: UUID, at: Instant) =
        query("UPDATE telecom_voicemail SET deleted_at = :at WHERE tenant_id = :tenant AND id = :id", tenantId).bind("at", at.utc()).bind("id", id).await()

    private fun Readable.toVoicemail() = Voicemail(
        uuid("id"), uuidOrNull("institution_id"), uuid("call_id"), text("phone"), text("own_number"), text("file"), instant("created_at"), intOrNull("seconds"), instantOrNull("attended_at"), textOrNull("attended_by"),
        textOrNull("note"), instantOrNull("deleted_at") != null,
    )

    // ---- salud ----
    override suspend fun health(tenantId: UUID): List<TrunkHealth> = query("SELECT * FROM telecom_trunk_health WHERE tenant_id = :tenant ORDER BY node", tenantId).map { r -> r.toHealth("since") }.flow().toList()

    override suspend fun saveHealth(tenantId: UUID, health: TrunkHealth): Boolean {
        fun bound(sql: String) = query(sql, tenantId).bind("trunk", health.trunkId).bind("node", health.node).bind("up", health.up).bind("at", health.since.utc())
        val changed = bound(
            """INSERT INTO telecom_trunk_health AS h (tenant_id, trunk_id, node, up, since) VALUES (:tenant, :trunk, :node, :up, :at)
               ON CONFLICT (tenant_id, trunk_id, node) DO UPDATE SET up = excluded.up, since = excluded.since WHERE h.up <> excluded.up""",
        ).fetch().awaitRowsUpdated() == 1L
        if (changed) bound("INSERT INTO telecom_trunk_log (tenant_id, trunk_id, node, up, at) VALUES (:tenant, :trunk, :node, :up, :at)").await()
        return changed
    }

    override suspend fun healthLog(tenantId: UUID, limit: Int): List<TrunkHealth> =
        query("SELECT * FROM telecom_trunk_log WHERE tenant_id = :tenant ORDER BY seq DESC LIMIT :limit", tenantId).bind("limit", limit).map { r -> r.toHealth("at") }.flow().toList()

    private fun Readable.toHealth(at: String) = TrunkHealth(uuid("trunk_id"), text("node"), bool("up"), instant(at))

    private companion object {
        /** Falló el camino: ni contestaron ni fue cosa de la persona llamada. */
        const val FAILED = """(a.ended_at IS NOT NULL AND a.answered_at IS NULL AND (a.sip_status IN (401, 403, 407) OR a.cause NOT IN ('USER_BUSY','NO_ANSWER','NO_USER_RESPONSE','ALLOTTED_TIMEOUT',
            'USER_NOT_REGISTERED','SUBSCRIBER_ABSENT','UNALLOCATED_NUMBER','INVALID_NUMBER_FORMAT','NUMBER_CHANGED','CALL_REJECTED','ORIGINATOR_CANCEL','NORMAL_CLEARING')))"""
    }
}
