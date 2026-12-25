package org.stuvvion.cx.outreach.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.Optional
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.outreach.application.BlockReason
import org.stuvvion.cx.outreach.application.BroadcastRepository
import org.stuvvion.cx.outreach.application.BroadcastView
import org.stuvvion.cx.outreach.application.ItemView
import org.stuvvion.cx.outreach.application.LinkClicks
import org.stuvvion.cx.outreach.application.NoticeView
import org.stuvvion.cx.outreach.application.OutreachRepository
import org.stuvvion.cx.outreach.application.Progress
import org.stuvvion.cx.outreach.domain.Broadcast
import org.stuvvion.cx.outreach.domain.BroadcastPlan
import org.stuvvion.cx.outreach.domain.BroadcastStatus
import org.stuvvion.cx.outreach.domain.MessageState
import org.stuvvion.cx.outreach.domain.Notice
import org.stuvvion.cx.outreach.domain.NoticeEvent
import org.stuvvion.cx.outreach.domain.OutreachItem
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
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
class R2dbcBroadcastRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : BroadcastRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<BroadcastView> =
        db.sql("$VIEW WHERE b.tenant_id = :tenant AND ${inScope("b.institution_id")} ORDER BY b.created_at DESC, b.id LIMIT 500").bind("tenant", tenantId).bindScope(scope).map { r -> r.toView() }.flow().toList()

    override suspend fun view(tenantId: UUID, id: UUID): BroadcastView? = db.sql("$VIEW WHERE b.tenant_id = :tenant AND b.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()
    override suspend fun find(tenantId: UUID, id: UUID): Broadcast? = db.sql(ONE).bind("tenant", tenantId).bind("id", id).map { r -> r.toBroadcast() }.awaitSingleOrNull()
    override suspend fun lock(tenantId: UUID, id: UUID): Broadcast? = db.sql("$ONE FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toBroadcast() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, broadcast: Broadcast) = db.sql(
        """INSERT INTO broadcast (id, tenant_id, institution_id, channel_id, campaign_id, plan, status, scheduled_at, cursor, excluded, edited_by, edited_email, launched_by, created_at, started_at, finished_at)
           VALUES (:id, :tenant, :institution, :channel, :campaign, :plan, :status, :scheduled, :cursor, :excluded, :by, :email, :launched, :created, :started, :finished)""",
    ).bind("id", broadcast.id).bind("tenant", tenantId).bind("created", broadcast.createdAt.utc()).bindState(broadcast).bindEdit(broadcast).await()

    override suspend fun update(tenantId: UUID, broadcast: Broadcast): Boolean = db.sql(
        """UPDATE broadcast SET institution_id = :institution, channel_id = :channel, campaign_id = :campaign, plan = :plan, edited_by = :by, edited_email = :email, $STATE, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindState(broadcast).bindEdit(broadcast).bind("tenant", tenantId).bind("id", broadcast.id).bind("version", broadcast.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun advance(tenantId: UUID, broadcast: Broadcast) = db.sql("UPDATE broadcast SET $STATE WHERE tenant_id = :tenant AND id = :id").bindState(broadcast).bind("tenant", tenantId).bind("id", broadcast.id).await()

    override suspend fun working(tenantId: UUID, now: Instant): List<Broadcast> =
        db.sql("SELECT * FROM broadcast WHERE tenant_id = :tenant AND (status IN ('PREPARING','SENDING') OR (status = 'SCHEDULED' AND scheduled_at <= :now)) ORDER BY started_at NULLS FIRST, id").bind("tenant", tenantId).bind("now", now.utc())
            .map { r -> r.toBroadcast() }.flow().toList()

    override suspend fun clicks(tenantId: UUID, id: UUID): List<LinkClicks> = db.sql(
        """SELECT c.link, count(*) AS clicks, count(DISTINCT c.message_id) AS people FROM outbound_click c JOIN outbound_message m ON m.tenant_id = c.tenant_id AND m.id = c.message_id
           WHERE c.tenant_id = :tenant AND m.broadcast_id = :id GROUP BY c.link ORDER BY c.link""",
    ).bind("tenant", tenantId).bind("id", id).map { r -> LinkClicks(r.int("link"), r.long("clicks"), r.long("people")) }.flow().toList()

    override suspend fun sentSince(tenantId: UUID, id: UUID, since: Instant): Int =
        db.sql("SELECT count(*)::int AS n FROM outbound_message WHERE tenant_id = :tenant AND broadcast_id = :id AND (sent_at > :since OR status = 'SENDING')").bind("tenant", tenantId).bind("id", id).bind("since", since.utc()).map { r -> r.int("n") }.awaitOne()

    private fun DatabaseClient.GenericExecuteSpec.bindEdit(b: Broadcast) = bindOrNull("institution", b.institutionId).bind("channel", b.plan.channelId).bindOrNull("campaign", b.plan.campaignId).bind("plan", mapper.toJson(b.plan))
        .bind("by", b.editedBy).bind("email", b.editedEmail)
    private fun DatabaseClient.GenericExecuteSpec.bindState(b: Broadcast) = bind("status", b.status.name).bindOrNull("scheduled", b.scheduledAt?.utc()).bindOrNull("cursor", b.cursor).bind("excluded", b.excluded)
        .bindOrNull("launched", b.launchedBy).bindOrNull("started", b.startedAt?.utc()).bindOrNull("finished", b.finishedAt?.utc())

    private fun Readable.toBroadcast() = Broadcast(
        uuid("id"), uuidOrNull("institution_id"), mapper.readValue(get("plan", Json::class.java)!!.asString(), BroadcastPlan::class.java), BroadcastStatus.valueOf(text("status")), instantOrNull("scheduled_at"), uuidOrNull("cursor"), long("excluded"),
        uuid("edited_by"), text("edited_email"), textOrNull("launched_by"), instant("created_at"), instantOrNull("started_at"), instantOrNull("finished_at"), long("version"),
    )
    private fun Readable.toView() = toBroadcast().let { b ->
        BroadcastView(
            b, text("channel_name"), ContactChannel.valueOf(text("channel_kind")), textOrNull("segment_name"), textOrNull("campaign_name"),
            Progress(long("pending"), long("sent"), long("delivered"), long("read"), long("failed"), long("skipped"), long("clicked"), long("unsubscribed")),
        )
    }

    private companion object {
        const val ONE = "SELECT * FROM broadcast WHERE tenant_id = :tenant AND id = :id"
        const val STATE = "status = :status, scheduled_at = :scheduled, cursor = :cursor, excluded = :excluded, launched_by = :launched, started_at = :started, finished_at = :finished"
        const val VIEW = """SELECT b.*, a.plan ->> 'name' AS channel_name, a.kind AS channel_kind, s.name AS segment_name, k.name AS campaign_name, p.* FROM broadcast b
            JOIN channel_account a ON a.tenant_id = b.tenant_id AND a.id = b.channel_id LEFT JOIN segment s ON s.tenant_id = b.tenant_id AND s.id = (b.plan ->> 'segmentId')::uuid
            LEFT JOIN campaign k ON k.tenant_id = b.tenant_id AND k.id = b.campaign_id
            CROSS JOIN LATERAL (SELECT count(*) FILTER (WHERE m.status IN ('PENDING','SENDING')) AS pending, count(*) FILTER (WHERE m.status = 'SENT') AS sent, count(*) FILTER (WHERE m.status = 'DELIVERED') AS delivered,
                count(*) FILTER (WHERE m.status = 'READ') AS read, count(*) FILTER (WHERE m.status = 'FAILED') AS failed, count(*) FILTER (WHERE m.status = 'SKIPPED') AS skipped, count(*) FILTER (WHERE m.clicks > 0) AS clicked,
                count(m.unsubscribed_at) AS unsubscribed FROM outbound_message m WHERE m.tenant_id = b.tenant_id AND m.broadcast_id = b.id) p"""
    }
}

@Repository
class R2dbcOutreachRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : OutreachRepository {
    override suspend fun insert(tenantId: UUID, item: OutreachItem): Boolean = item.let { m ->
        db.sql(
            """INSERT INTO outbound_message (id, tenant_id, broadcast_id, institution_id, channel_id, customer_id, address, name, purpose, source, key, subject, body, html, template_id, template_values, status, next_attempt_at, created_at)
               VALUES (:id, :tenant, :broadcast, :institution, :channel, :customer, :address, :name, :purpose, :source, :key, :subject, :body, :html, :template, :values, :status, :next, :created) ON CONFLICT DO NOTHING""",
        ).bind("id", m.id).bind("tenant", tenantId).bindOrNull("broadcast", m.broadcastId).bindOrNull("institution", m.institutionId).bind("channel", m.channelId).bindOrNull("customer", m.customerId).bind("address", m.address)
            .bindOrNull("name", m.name).bind("purpose", m.purpose.name).bind("source", m.source).bindOrNull("key", m.key).bindOrNull("subject", m.subject).bindOrNull("body", m.body).bindOrNull("html", m.html)
            .bindOrNull("template", m.templateId).bindOrNull("values", m.templateValues?.let(mapper::toJson)).bind("status", m.status.name).bindOrNull("next", m.nextAttemptAt?.utc()).bind("created", m.createdAt.utc()).fetch().awaitRowsUpdated() == 1L
    }

    override suspend fun claim(tenantId: UUID, broadcasts: Set<UUID>, now: Instant, lease: Instant): OutreachItem? = db.sql(
        """UPDATE outbound_message SET status = 'SENDING', attempts = attempts + 1, next_attempt_at = :lease WHERE tenant_id = :tenant AND id = (
               SELECT id FROM outbound_message WHERE tenant_id = :tenant AND status IN ('PENDING','SENDING') AND next_attempt_at <= :now AND (broadcast_id IS NULL OR broadcast_id = ANY(:broadcasts))
               ORDER BY (broadcast_id IS NOT NULL), next_attempt_at, seq LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *""",
    ).bind("tenant", tenantId).bind("lease", lease.utc()).bind("now", now.utc()).bind("broadcasts", broadcasts.toTypedArray()).map { r -> r.toItem() }.awaitSingleOrNull()

    override suspend fun lock(tenantId: UUID, id: UUID): OutreachItem? =
        db.sql("SELECT * FROM outbound_message WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toItem() }.awaitSingleOrNull()

    override suspend fun lockSent(tenantId: UUID, channelId: UUID, reference: String): OutreachItem? =
        db.sql("SELECT * FROM outbound_message WHERE tenant_id = :tenant AND channel_id = :channel AND (external_id = :reference OR id = :id::uuid) LIMIT 1 FOR UPDATE").bind("tenant", tenantId).bind("channel", channelId)
            .bind("reference", reference).bindOrNull("id", runCatching { UUID.fromString(reference) }.getOrNull()).map { r -> r.toItem() }.awaitSingleOrNull()

    override suspend fun save(tenantId: UUID, item: OutreachItem) = item.let { m ->
        db.sql("UPDATE outbound_message SET status = :status, reason = :reason, next_attempt_at = :next, external_id = :external, sent_at = :sent, unsubscribed_at = :unsubscribed WHERE tenant_id = :tenant AND id = :id")
            .bind("status", m.status.name).bindOrNull("reason", m.reason).bindOrNull("next", m.nextAttemptAt?.utc()).bindOrNull("external", m.externalId).bindOrNull("sent", m.sentAt?.utc()).bindOrNull("unsubscribed", m.unsubscribedAt?.utc())
            .bind("tenant", tenantId).bind("id", m.id).await()
    }

    override suspend fun clicked(tenantId: UUID, item: OutreachItem, number: Int, at: Instant) {
        db.sql("UPDATE outbound_message SET clicks = clicks + 1 WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", item.id).await()
        // Con tope: quien repita el enlace sin parar no llena la base.
        if (item.clicks < MAX_CLICKS) db.sql("INSERT INTO outbound_click (tenant_id, message_id, link, at) VALUES (:tenant, :id, :link, :at)").bind("tenant", tenantId).bind("id", item.id).bind("link", number).bind("at", at.utc()).await()
    }

    override suspend fun skipPending(tenantId: UUID, broadcastId: UUID, reason: String) =
        db.sql("UPDATE outbound_message SET status = 'SKIPPED', reason = :reason, next_attempt_at = NULL WHERE tenant_id = :tenant AND broadcast_id = :id AND status = 'PENDING'").bind("reason", reason).bind("tenant", tenantId).bind("id", broadcastId).await()

    override suspend fun page(tenantId: UUID, scope: InstitutionScope, broadcastId: UUID?, customers: Set<UUID>?, status: MessageState?, after: UUID?, limit: Int): List<ItemView> = db.sql(
        """SELECT m.*, c.name AS customer_name, a.plan ->> 'name' AS channel_name, b.plan ->> 'name' AS broadcast_name FROM outbound_message m
           JOIN channel_account a ON a.tenant_id = m.tenant_id AND a.id = m.channel_id LEFT JOIN customer c ON c.tenant_id = m.tenant_id AND c.id = m.customer_id LEFT JOIN broadcast b ON b.tenant_id = m.tenant_id AND b.id = m.broadcast_id
           WHERE m.tenant_id = :tenant AND ${inScope("m.institution_id")} AND (:broadcast::uuid IS NULL OR m.broadcast_id = :broadcast) AND (:customers::uuid[] IS NULL OR m.customer_id = ANY(:customers))
             AND (:status::text IS NULL OR m.status = :status) AND (:after::uuid IS NULL OR m.seq < (SELECT seq FROM outbound_message WHERE tenant_id = :tenant AND id = :after)) ORDER BY m.seq DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("broadcast", broadcastId).bindOrNull("customers", customers?.toTypedArray()).bindOrNull("status", status?.name).bindOrNull("after", after).bind("limit", limit)
        .map { r -> ItemView(r.toItem(), r.textOrNull("customer_name"), r.text("channel_name"), r.textOrNull("broadcast_name")) }.flow().toList()

    // ---- direcciones a las que no se escribe ----
    override suspend fun block(tenantId: UUID, channel: ContactChannel, address: String, reason: BlockReason, at: Instant) = db.sql(
        "INSERT INTO address_block (tenant_id, channel, address, reason, at) VALUES (:tenant, :channel, :address, :reason, :at) ON CONFLICT (tenant_id, channel, address) DO UPDATE SET reason = excluded.reason, at = excluded.at",
    ).bind("tenant", tenantId).bind("channel", channel.name).bind("address", address).bind("reason", reason.name).bind("at", at.utc()).await()

    override suspend fun blocked(tenantId: UUID, channel: ContactChannel, address: String): BlockReason? =
        db.sql("SELECT reason FROM address_block WHERE tenant_id = :tenant AND channel = :channel AND address = :address").bind("tenant", tenantId).bind("channel", channel.name).bind("address", address)
            .map { r -> BlockReason.valueOf(r.text("reason")) }.awaitSingleOrNull()

    override suspend fun company(tenantId: UUID, institutionId: UUID?): String =
        db.sql("SELECT coalesce((SELECT name FROM institution WHERE tenant_id = :tenant AND id = :institution::uuid), (SELECT name FROM tenant WHERE id = :tenant)) AS name").bind("tenant", tenantId).bindOrNull("institution", institutionId)
            .map { r -> r.text("name") }.awaitOne()

    // ---- avisos ----
    override suspend fun notices(tenantId: UUID, scope: InstitutionScope): List<NoticeView> = db.sql(
        """SELECT n.*, a.plan ->> 'name' AS channel_name, t.name AS template_name FROM customer_notice n JOIN channel_account a ON a.tenant_id = n.tenant_id AND a.id = n.channel_id
           JOIN message_template t ON t.tenant_id = n.tenant_id AND t.id = n.template_id WHERE n.tenant_id = :tenant AND ${inScope("n.institution_id")} ORDER BY n.active DESC, n.event, n.id""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> NoticeView(r.toNotice(), r.text("channel_name"), r.text("template_name")) }.flow().toList()

    override suspend fun notice(tenantId: UUID, id: UUID): Notice? = db.sql("SELECT * FROM customer_notice WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toNotice() }.awaitSingleOrNull()

    override suspend fun activeNotices(tenantId: UUID, event: NoticeEvent, institutionId: UUID?): List<Notice> =
        db.sql("SELECT * FROM customer_notice WHERE tenant_id = :tenant AND event = :event AND active AND institution_id IS NOT DISTINCT FROM :institution::uuid ORDER BY id").bind("tenant", tenantId).bind("event", event.name)
            .bindOrNull("institution", institutionId).map { r -> r.toNotice() }.flow().toList()

    override suspend fun insert(tenantId: UUID, notice: Notice) =
        db.sql("INSERT INTO customer_notice (id, tenant_id, institution_id, event, status, channel_id, template_id, active) VALUES (:id, :tenant, :institution, :event, :status, :channel, :template, :active)")
            .bind("id", notice.id).bind("tenant", tenantId).bindOrNull("institution", notice.institutionId).bindNotice(notice).await()

    override suspend fun update(tenantId: UUID, notice: Notice): Boolean =
        db.sql("UPDATE customer_notice SET event = :event, status = :status, channel_id = :channel, template_id = :template, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bindNotice(notice).bind("tenant", tenantId).bind("id", notice.id).bind("version", notice.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun tenantsWithWork(): List<UUID> = db.sql("SELECT t FROM outreach_tenants() t").map { r -> r.uuid("t") }.flow().toList()
    override suspend fun tenantOf(itemId: UUID): UUID? = db.sql("SELECT outbound_message_tenant(:id) AS t").bind("id", itemId).map { r -> Optional.ofNullable(r.uuidOrNull("t")) }.awaitOne().orElse(null)

    private fun DatabaseClient.GenericExecuteSpec.bindNotice(n: Notice) = bind("event", n.event.name).bindOrNull("status", n.status).bind("channel", n.channelId).bind("template", n.templateId).bind("active", n.active)
    private fun Readable.toNotice() = Notice(uuid("id"), uuidOrNull("institution_id"), NoticeEvent.valueOf(text("event")), textOrNull("status"), uuid("channel_id"), uuid("template_id"), bool("active"), long("version"))
    private fun Readable.toItem() = OutreachItem(
        uuid("id"), uuidOrNull("broadcast_id"), uuidOrNull("institution_id"), uuid("channel_id"), uuidOrNull("customer_id"), text("address"), textOrNull("name"), Purpose.valueOf(text("purpose")), text("source"), textOrNull("key"), textOrNull("subject"),
        textOrNull("body"), textOrNull("html"), uuidOrNull("template_id"), get("template_values", Json::class.java)?.let { mapper.readValue<Map<String, String>>(it.asString()) }, MessageState.valueOf(text("status")), textOrNull("reason"), int("attempts"),
        instantOrNull("next_attempt_at"), textOrNull("external_id"), instant("created_at"), instantOrNull("sent_at"), int("clicks"), instantOrNull("unsubscribed_at"),
    )

    private companion object { const val MAX_CLICKS = 1000 }
}
