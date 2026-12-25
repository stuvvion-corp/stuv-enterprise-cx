package org.stuvvion.cx.omnichannel.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.omnichannel.application.ChannelDirectory
import org.stuvvion.cx.omnichannel.application.ChannelRepository
import org.stuvvion.cx.omnichannel.application.ChannelWork
import org.stuvvion.cx.omnichannel.application.PollState
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.ChannelPlan
import org.stuvvion.cx.omnichannel.domain.ConfigKind
import org.stuvvion.cx.omnichannel.domain.ConfigVersion
import org.stuvvion.cx.omnichannel.domain.Configured
import org.stuvvion.cx.omnichannel.domain.TemplatePlan
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import tools.jackson.databind.json.JsonMapper

internal fun Readable.bytes(name: String): ByteArray? = get(name, ByteBuffer::class.java)?.let { b -> ByteArray(b.remaining()).also(b::get) }

@Repository
class R2dbcChannelRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : ChannelRepository {
    override suspend fun channels(tenantId: UUID): List<Channel> =
        db.sql("SELECT * FROM channel_account WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId).map { r -> r.toChannel() }.flow().toList()

    override suspend fun channel(tenantId: UUID, id: UUID): Channel? =
        db.sql("SELECT * FROM channel_account WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toChannel() }.awaitSingleOrNull()

    private fun Readable.toChannel() = Channel(uuid("id"), uuidOrNull("institution_id"), ChannelKind.valueOf(text("kind")), plan("plan"), long("version"))
    private inline fun <reified P> Readable.plan(name: String): P = mapper.readValue(get(name, Json::class.java)!!.asString(), P::class.java)

    override suspend fun insert(tenantId: UUID, channel: Channel) = db.sql(
        """INSERT INTO channel_account (id, tenant_id, institution_id, kind, name, queue_id, escalation_queue_id, plan, active) VALUES (:id, :tenant, :institution, :kind, :name, :queue, :escalation, :plan, :active)""",
    ).bind("id", channel.id).bind("tenant", tenantId).bindOrNull("institution", channel.institutionId).bind("kind", channel.kind.name).bindPlan(channel.plan).await()

    override suspend fun update(tenantId: UUID, channel: Channel): Boolean =
        db.sql("UPDATE channel_account SET name = :name, queue_id = :queue, escalation_queue_id = :escalation, plan = :plan, active = :active, $VERSIONED").bindPlan(channel.plan).saved(tenantId, channel.id, channel.version)

    private fun DatabaseClient.GenericExecuteSpec.bindPlan(p: ChannelPlan) =
        bind("name", p.name).bindOrNull("queue", p.queueId).bindOrNull("escalation", p.escalationQueueId).bind("plan", mapper.toJson(p)).bind("active", p.active)

    override suspend fun secrets(tenantId: UUID): Map<UUID, ByteArray> =
        db.sql("SELECT id, secret FROM channel_account WHERE tenant_id = :tenant AND secret IS NOT NULL").bind("tenant", tenantId).map { r -> r.uuid("id") to r.bytes("secret")!! }.flow().toList().toMap()

    override suspend fun saveSecret(tenantId: UUID, channelId: UUID, secret: ByteArray?) =
        db.sql("UPDATE channel_account SET secret = :secret WHERE tenant_id = :tenant AND id = :id").bindOrNull("secret", secret?.let(ByteBuffer::wrap)).bind("tenant", tenantId).bind("id", channelId).await()

    // ---- lectura periódica ----
    override suspend fun takePoll(tenantId: UUID, channelId: UUID, now: Instant, next: Instant): PollState? = db.sql(
        """INSERT INTO channel_poll (tenant_id, channel_id, next_at) VALUES (:tenant, :channel, :next)
           ON CONFLICT (tenant_id, channel_id) DO UPDATE SET next_at = excluded.next_at WHERE channel_poll.next_at <= :now RETURNING *""",
    ).bind("tenant", tenantId).bind("channel", channelId).bind("next", next.utc()).bind("now", now.utc()).map { r -> r.toPoll() }.awaitSingleOrNull()

    override suspend fun savePoll(tenantId: UUID, channelId: UUID, state: PollState, at: Instant) =
        db.sql("UPDATE channel_poll SET cursor = :cursor, error = :error, checked_at = :at WHERE tenant_id = :tenant AND channel_id = :channel")
            .bindOrNull("cursor", state.cursor).bindOrNull("error", state.error?.take(300)).bind("at", at.utc()).bind("tenant", tenantId).bind("channel", channelId).await()

    override suspend fun polls(tenantId: UUID): Map<UUID, PollState> =
        db.sql("SELECT * FROM channel_poll WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> r.uuid("channel_id") to r.toPoll() }.flow().toList().toMap()

    private fun Readable.toPoll() = PollState(textOrNull("cursor"), textOrNull("error"), instantOrNull("checked_at"))

    // ---- plantillas ----
    override suspend fun templates(tenantId: UUID): List<Configured<TemplatePlan>> =
        db.sql("SELECT * FROM message_template WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId).map { r -> Configured(r.uuid("id"), r.plan<TemplatePlan>("plan"), r.long("version")) }.flow().toList()

    override suspend fun insertTemplate(tenantId: UUID, template: Configured<TemplatePlan>) =
        db.sql("INSERT INTO message_template (id, tenant_id, name, plan, active) VALUES (:id, :tenant, :name, :plan, :active)").bind("id", template.id).bind("tenant", tenantId).bindTemplate(template.plan).await()

    override suspend fun updateTemplate(tenantId: UUID, template: Configured<TemplatePlan>): Boolean =
        db.sql("UPDATE message_template SET name = :name, plan = :plan, active = :active, $VERSIONED").bindTemplate(template.plan).saved(tenantId, template.id, template.version)

    private fun DatabaseClient.GenericExecuteSpec.bindTemplate(p: TemplatePlan) = bind("name", p.name).bind("plan", mapper.toJson(p)).bind("active", p.active)

    // ---- versiones ----
    override suspend fun appendVersion(tenantId: UUID, kind: ConfigKind, id: UUID, version: Long, plan: Any, by: String, at: Instant) =
        db.sql("INSERT INTO channel_config_version (tenant_id, entity_id, version, kind, plan, created_by, created_at) VALUES (:tenant, :id, :version, :kind, :plan, :by, :at)")
            .bind("tenant", tenantId).bind("id", id).bind("version", version).bind("kind", kind.name).bind("plan", mapper.toJson(plan)).bind("by", by).bind("at", at.utc()).await()

    override suspend fun versions(tenantId: UUID, kind: ConfigKind, id: UUID): List<ConfigVersion> =
        db.sql("SELECT * FROM channel_config_version WHERE tenant_id = :tenant AND entity_id = :id AND kind = :kind ORDER BY version DESC").bind("tenant", tenantId).bind("id", id).bind("kind", kind.name)
            .map { r -> ConfigVersion(r.long("version"), r.jsonOrNull("plan", mapper)!!, r.text("created_by"), r.instant("created_at")) }.flow().toList()

    override suspend fun lock(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "channel-config:$tenantId").fetch().awaitRowsUpdated()
    }

    private suspend fun DatabaseClient.GenericExecuteSpec.saved(tenantId: UUID, id: UUID, version: Long) = bind("tenant", tenantId).bind("id", id).bind("version", version).fetch().awaitRowsUpdated() == 1L

    private companion object { const val VERSIONED = "version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version" }
}

@Repository
class R2dbcChannelDirectory(private val db: DatabaseClient) : ChannelDirectory {
    override suspend fun ofChannel(channelId: UUID): UUID? = db.sql("SELECT t.id FROM channel_tenant(:channel) AS t(id) WHERE t.id IS NOT NULL").bind("channel", channelId).map { r -> r.uuid("id") }.awaitSingleOrNull()
    override suspend fun tenantsWith(work: ChannelWork): List<UUID> = db.sql("SELECT t.id FROM conversation_tenants(:work) AS t(id)").bind("work", work.name).map { r -> r.uuid("id") }.flow().toList()
    override suspend fun tenantsUsing(providers: Set<String>): List<UUID> = db.sql("SELECT t.id FROM channel_tenants_using(:providers) AS t(id)").bind("providers", providers.toTypedArray()).map { r -> r.uuid("id") }.flow().toList()
}
