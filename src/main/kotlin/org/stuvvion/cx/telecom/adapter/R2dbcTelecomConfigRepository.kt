package org.stuvvion.cx.telecom.adapter

import io.r2dbc.postgresql.codec.Json
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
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
import org.stuvvion.cx.telecom.application.TelecomConfigRepository
import org.stuvvion.cx.telecom.application.VoiceDirectory
import org.stuvvion.cx.telecom.application.VoiceWork
import org.stuvvion.cx.telecom.domain.Audio
import org.stuvvion.cx.telecom.domain.CarrierPlan
import org.stuvvion.cx.telecom.domain.ConfigKind
import org.stuvvion.cx.telecom.domain.ConfigVersion
import org.stuvvion.cx.telecom.domain.Configured
import org.stuvvion.cx.telecom.domain.MenuPlan
import org.stuvvion.cx.telecom.domain.NumberFormat
import org.stuvvion.cx.telecom.domain.NumberPlan
import org.stuvvion.cx.telecom.domain.RoutePlan
import org.stuvvion.cx.telecom.domain.SchedulePlan
import org.stuvvion.cx.telecom.domain.Transport
import org.stuvvion.cx.telecom.domain.TrunkPlan
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcTelecomConfigRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : TelecomConfigRepository {
    // ---- carriers ----
    override suspend fun carriers(tenantId: UUID): List<Configured<CarrierPlan>> = db.sql("SELECT * FROM telecom_carrier WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId)
        .map { r -> Configured(r.uuid("id"), CarrierPlan(r.text("name"), r.textOrNull("notes"), r.bool("active")), r.long("version")) }.flow().toList()

    override suspend fun insertCarrier(tenantId: UUID, carrier: Configured<CarrierPlan>) =
        db.sql("INSERT INTO telecom_carrier (id, tenant_id, name, notes, active) VALUES (:id, :tenant, :name, :notes, :active)").bind("id", carrier.id).bind("tenant", tenantId).bindCarrier(carrier.plan).await()

    override suspend fun updateCarrier(tenantId: UUID, carrier: Configured<CarrierPlan>): Boolean =
        db.sql("UPDATE telecom_carrier SET name = :name, notes = :notes, active = :active, $VERSIONED").bindCarrier(carrier.plan).bindVersion(tenantId, carrier)

    private fun DatabaseClient.GenericExecuteSpec.bindCarrier(p: CarrierPlan) = bind("name", p.name).bindOrNull("notes", p.notes).bind("active", p.active)

    // ---- troncales ----
    override suspend fun trunks(tenantId: UUID): List<Configured<TrunkPlan>> = db.sql("SELECT * FROM telecom_trunk WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId).map { r ->
        val plan = TrunkPlan(
            r.uuid("carrier_id"), r.text("name"), r.text("host"), r.int("port"), Transport.valueOf(r.text("transport")), r.textOrNull("domain"), r.textOrNull("username"), r.bool("registers"),
            r.texts("source_ips").toSet(), NumberFormat.valueOf(r.text("number_format")), r.textOrNull("prefix"), r.int("max_calls"), r.bool("active"), r.bool("secure_audio"),
        )
        Configured(r.uuid("id"), plan, r.long("version"))
    }.flow().toList()

    override suspend fun insertTrunk(tenantId: UUID, trunk: Configured<TrunkPlan>) = db.sql(
        """INSERT INTO telecom_trunk (id, tenant_id, carrier_id, name, host, port, transport, domain, username, registers, source_ips, number_format, prefix, max_calls, active, secure_audio)
           VALUES (:id, :tenant, :carrier, :name, :host, :port, :transport, :domain, :username, :registers, :ips, :format, :prefix, :max, :active, :secure)""",
    ).bind("id", trunk.id).bind("tenant", tenantId).bind("carrier", trunk.plan.carrierId).bindTrunk(trunk.plan).await()

    override suspend fun updateTrunk(tenantId: UUID, trunk: Configured<TrunkPlan>): Boolean = db.sql(
        """UPDATE telecom_trunk SET name = :name, host = :host, port = :port, transport = :transport, domain = :domain, username = :username, registers = :registers, source_ips = :ips,
           number_format = :format, prefix = :prefix, max_calls = :max, active = :active, secure_audio = :secure, $VERSIONED""",
    ).bindTrunk(trunk.plan).bindVersion(tenantId, trunk)

    private fun DatabaseClient.GenericExecuteSpec.bindTrunk(p: TrunkPlan) = bind("name", p.name).bind("host", p.host).bind("port", p.port).bind("transport", p.transport.name).bindOrNull("domain", p.domain)
        .bindOrNull("username", p.username).bind("registers", p.registers).bind("ips", p.sourceIps.toTypedArray()).bind("format", p.numberFormat.name).bindOrNull("prefix", p.prefix)
        .bind("max", p.maxCalls).bind("active", p.active).bind("secure", p.secureAudio)

    override suspend fun trunkSecrets(tenantId: UUID): Map<UUID, ByteArray> = db.sql("SELECT id, secret FROM telecom_trunk WHERE tenant_id = :tenant AND secret IS NOT NULL").bind("tenant", tenantId)
        .map { r -> r.uuid("id") to r.get("secret", ByteArray::class.java)!! }.flow().toList().toMap()

    override suspend fun saveTrunkSecret(tenantId: UUID, trunkId: UUID, secret: ByteArray?) =
        db.sql("UPDATE telecom_trunk SET secret = :secret WHERE tenant_id = :tenant AND id = :id").bindOrNull("secret", secret).bind("tenant", tenantId).bind("id", trunkId).await()

    // ---- números ----
    override suspend fun numbers(tenantId: UUID): List<Configured<NumberPlan>> = db.sql("SELECT * FROM telecom_number WHERE tenant_id = :tenant ORDER BY active DESC, phone").bind("tenant", tenantId)
        .map { r -> Configured(r.uuid("id"), NumberPlan(r.text("phone"), r.textOrNull("label"), r.uuid("trunk_id"), r.uuidOrNull("campaign_id"), r.bool("active"), r.uuidOrNull("menu_id"), r.uuidOrNull("schedule_id"), r.uuidOrNull("closed_audio_id"), r.bool("voicemail")), r.long("version")) }.flow().toList()

    override suspend fun insertNumber(tenantId: UUID, number: Configured<NumberPlan>) =
        db.sql("INSERT INTO telecom_number (id, tenant_id, phone, label, trunk_id, campaign_id, active, menu_id, schedule_id, closed_audio_id, voicemail) VALUES (:id, :tenant, :phone, :label, :trunk, :campaign, :active, :menu, :schedule, :closed, :voicemail)")
            .bind("id", number.id).bind("tenant", tenantId).bind("phone", number.plan.phone).bindNumber(number.plan).await()

    override suspend fun updateNumber(tenantId: UUID, number: Configured<NumberPlan>): Boolean =
        db.sql("UPDATE telecom_number SET label = :label, trunk_id = :trunk, campaign_id = :campaign, active = :active, menu_id = :menu, schedule_id = :schedule, closed_audio_id = :closed, voicemail = :voicemail, $VERSIONED").bindNumber(number.plan).bindVersion(tenantId, number)

    private fun DatabaseClient.GenericExecuteSpec.bindNumber(p: NumberPlan) = bindOrNull("label", p.label).bind("trunk", p.trunkId).bindOrNull("campaign", p.campaignId).bind("active", p.active)
        .bindOrNull("menu", p.menuId).bindOrNull("schedule", p.scheduleId).bindOrNull("closed", p.closedAudioId).bind("voicemail", p.voicemail)

    // ---- rutas ----
    override suspend fun routes(tenantId: UUID): List<Configured<RoutePlan>> = db.sql(
        """SELECT r.*, ARRAY(SELECT t.trunk_id FROM telecom_route_trunk t WHERE t.tenant_id = r.tenant_id AND t.route_id = r.id ORDER BY t.position) AS trunk_ids
           FROM telecom_route r WHERE r.tenant_id = :tenant ORDER BY r.active DESC, r.priority DESC, lower(r.name)""",
    ).bind("tenant", tenantId).map { r ->
        Configured(r.uuid("id"), RoutePlan(r.text("name"), r.texts("prefixes").toSet(), r.uuids("trunk_ids"), r.uuid("number_id"), r.uuidOrNull("campaign_id"), r.int("priority"), r.bool("active")), r.long("version"))
    }.flow().toList()

    override suspend fun insertRoute(tenantId: UUID, route: Configured<RoutePlan>) {
        db.sql("INSERT INTO telecom_route (id, tenant_id, name, prefixes, number_id, campaign_id, priority, active) VALUES (:id, :tenant, :name, :prefixes, :number, :campaign, :priority, :active)")
            .bind("id", route.id).bind("tenant", tenantId).bindRoute(route.plan).await()
        replaceTrunks(tenantId, route)
    }

    override suspend fun updateRoute(tenantId: UUID, route: Configured<RoutePlan>): Boolean {
        val saved = db.sql("UPDATE telecom_route SET name = :name, prefixes = :prefixes, number_id = :number, campaign_id = :campaign, priority = :priority, active = :active, $VERSIONED")
            .bindRoute(route.plan).bindVersion(tenantId, route)
        if (saved) replaceTrunks(tenantId, route)
        return saved
    }

    private fun DatabaseClient.GenericExecuteSpec.bindRoute(p: RoutePlan) = bind("name", p.name).bind("prefixes", p.prefixes.toTypedArray()).bind("number", p.numberId).bindOrNull("campaign", p.campaignId)
        .bind("priority", p.priority).bind("active", p.active)

    private suspend fun replaceTrunks(tenantId: UUID, route: Configured<RoutePlan>) {
        db.sql("DELETE FROM telecom_route_trunk WHERE tenant_id = :tenant AND route_id = :route").bind("tenant", tenantId).bind("route", route.id).await()
        db.sql("INSERT INTO telecom_route_trunk (tenant_id, route_id, position, trunk_id) SELECT :tenant, :route, t.n, t.id FROM unnest(:trunks::uuid[]) WITH ORDINALITY AS t(id, n)")
            .bind("tenant", tenantId).bind("route", route.id).bind("trunks", route.plan.trunkIds.toTypedArray()).await()
    }

    // ---- menús, horarios y audios ----
    override suspend fun menus(tenantId: UUID) = plans(tenantId, "telecom_menu", MenuPlan::class.java)
    override suspend fun insertMenu(tenantId: UUID, menu: Configured<MenuPlan>) = insertPlan(tenantId, "telecom_menu", menu, menu.plan.name, menu.plan.active)
    override suspend fun updateMenu(tenantId: UUID, menu: Configured<MenuPlan>) = updatePlan(tenantId, "telecom_menu", menu, menu.plan.name, menu.plan.active)

    override suspend fun schedules(tenantId: UUID) = plans(tenantId, "telecom_schedule", SchedulePlan::class.java)
    override suspend fun insertSchedule(tenantId: UUID, schedule: Configured<SchedulePlan>) = insertPlan(tenantId, "telecom_schedule", schedule, schedule.plan.name, schedule.plan.active)
    override suspend fun updateSchedule(tenantId: UUID, schedule: Configured<SchedulePlan>) = updatePlan(tenantId, "telecom_schedule", schedule, schedule.plan.name, schedule.plan.active)

    /** [table] es siempre una de las dos de arriba. */
    private suspend fun <P : Any> plans(tenantId: UUID, table: String, type: Class<P>): List<Configured<P>> = db.sql("SELECT * FROM $table WHERE tenant_id = :tenant ORDER BY active DESC, lower(name)").bind("tenant", tenantId)
        .map { r -> Configured(r.uuid("id"), mapper.readValue(r.get("plan", Json::class.java)!!.asString(), type), r.long("version")) }.flow().toList()

    private suspend fun insertPlan(tenantId: UUID, table: String, item: Configured<out Any>, name: String, active: Boolean) =
        db.sql("INSERT INTO $table (id, tenant_id, name, active, plan) VALUES (:id, :tenant, :name, :active, :plan)")
            .bind("id", item.id).bind("tenant", tenantId).bind("name", name).bind("active", active).bind("plan", mapper.toJson(item.plan)).await()

    private suspend fun updatePlan(tenantId: UUID, table: String, item: Configured<out Any>, name: String, active: Boolean): Boolean =
        db.sql("UPDATE $table SET name = :name, active = :active, plan = :plan, $VERSIONED").bind("name", name).bind("active", active).bind("plan", mapper.toJson(item.plan)).bindVersion(tenantId, item)

    override suspend fun audios(tenantId: UUID): List<Audio> = db.sql("SELECT id, name, seconds, created_by, created_at FROM telecom_audio WHERE tenant_id = :tenant ORDER BY lower(name)").bind("tenant", tenantId)
        .map { r -> Audio(r.uuid("id"), r.text("name"), r.int("seconds"), r.text("created_by"), r.instant("created_at")) }.flow().toList()

    override suspend fun insertAudio(tenantId: UUID, audio: Audio, content: ByteArray) =
        db.sql("INSERT INTO telecom_audio (id, tenant_id, name, seconds, content, created_by, created_at) VALUES (:id, :tenant, :name, :seconds, :content, :by, :at)").bind("id", audio.id).bind("tenant", tenantId)
            .bind("name", audio.name).bind("seconds", audio.seconds).bind("content", content).bind("by", audio.createdBy).bind("at", audio.createdAt.utc()).await()

    override suspend fun audioContent(tenantId: UUID, id: UUID): ByteArray? =
        db.sql("SELECT content FROM telecom_audio WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.get("content", ByteArray::class.java)!! }.awaitSingleOrNull()

    // ---- versiones ----
    override suspend fun appendVersion(tenantId: UUID, kind: ConfigKind, id: UUID, version: Long, plan: Any, by: String, at: Instant) = db.sql(
        "INSERT INTO telecom_config_version (tenant_id, entity_id, version, kind, plan, created_by, created_at) VALUES (:tenant, :id, :version, :kind, :plan, :by, :at)",
    ).bind("tenant", tenantId).bind("id", id).bind("version", version).bind("kind", kind.name).bind("plan", mapper.toJson(plan)).bind("by", by).bind("at", at.utc()).await()

    override suspend fun versions(tenantId: UUID, kind: ConfigKind, id: UUID): List<ConfigVersion> =
        db.sql("SELECT * FROM telecom_config_version WHERE tenant_id = :tenant AND entity_id = :id AND kind = :kind ORDER BY version DESC").bind("tenant", tenantId).bind("id", id).bind("kind", kind.name)
            .map { r -> ConfigVersion(r.long("version"), r.jsonOrNull("plan", mapper)!!, r.text("created_by"), r.instant("created_at")) }.flow().toList()

    override suspend fun lock(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "telecom-config:$tenantId").fetch().awaitRowsUpdated()
    }

    private suspend fun DatabaseClient.GenericExecuteSpec.bindVersion(tenantId: UUID, item: Configured<*>) =
        bind("tenant", tenantId).bind("id", item.id).bind("version", item.version).fetch().awaitRowsUpdated() == 1L

    private companion object { const val VERSIONED = "version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version" }
}

@Repository
class R2dbcVoiceDirectory(private val db: DatabaseClient) : VoiceDirectory {
    override suspend fun ofChannel(channel: UUID) = tenant("SELECT voice_channel_tenant(:key) AS t", channel)
    override suspend fun ofNumber(phone: String) = tenant("SELECT voice_number_tenant(:key) AS t", phone)
    override suspend fun ofTrunk(trunkId: UUID) = tenant("SELECT voice_trunk_tenant(:key) AS t", trunkId)
    override suspend fun ofDevice(username: String) = tenant("SELECT voice_device_tenant(:key) AS t", username)
    override suspend fun tenantsWith(work: VoiceWork): List<UUID> = db.sql("SELECT v.id FROM voice_tenants(:work) AS v(id)").bind("work", work.name).map { r -> r.uuid("id") }.flow().toList()

    /** La función devuelve siempre una fila, vacía si no lo conoce nadie. */
    private suspend fun tenant(sql: String, key: Any): UUID? = db.sql(sql).bind("key", key).map { r -> listOfNotNull(r.uuidOrNull("t")) }.awaitSingleOrNull()?.firstOrNull()
}
