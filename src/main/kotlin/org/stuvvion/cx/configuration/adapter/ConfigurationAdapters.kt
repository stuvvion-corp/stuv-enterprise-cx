package org.stuvvion.cx.configuration.adapter

import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.configuration.api.AiPolicy
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.configuration.api.MemberPolicy
import org.stuvvion.cx.configuration.api.ModulePolicy
import org.stuvvion.cx.configuration.api.RecordingPolicy
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.configuration.api.RetentionPolicy
import org.stuvvion.cx.configuration.api.ScoringPolicy
import org.stuvvion.cx.configuration.api.SecondStepPolicy
import org.stuvvion.cx.configuration.api.SecondStepRequirement
import org.stuvvion.cx.configuration.api.WorkloadPolicy
import org.stuvvion.cx.configuration.application.ConfigChangeRepository
import org.stuvvion.cx.configuration.application.ConfigurationService
import org.stuvvion.cx.configuration.application.SettingRepository
import org.stuvvion.cx.configuration.domain.ChangeStatus
import org.stuvvion.cx.configuration.domain.ConfigChange
import org.stuvvion.cx.configuration.domain.SettingKey
import org.stuvvion.cx.configuration.domain.SettingVersion
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.domain.Caller
import tools.jackson.databind.json.JsonMapper

@Repository
class R2dbcSettingRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : SettingRepository, MemberPolicy, ScoringPolicy, RegionalPolicy, RecordingPolicy, WorkloadPolicy, ApprovalPolicy, SecondStepPolicy, RetentionPolicy, ModulePolicy, AiPolicy {
    override suspend fun current(tenantId: UUID): List<SettingVersion> = db.sql(
        "SELECT DISTINCT ON (key) * FROM setting_version WHERE tenant_id = :tenant ORDER BY key, version DESC",
    ).bind("tenant", tenantId).map { r -> r.toVersion() }.flow().toList()

    override suspend fun history(tenantId: UUID, key: String): List<SettingVersion> =
        db.sql("SELECT * FROM setting_version WHERE tenant_id = :tenant AND key = :key ORDER BY version DESC")
            .bind("tenant", tenantId).bind("key", key).map { r -> r.toVersion() }.flow().toList()

    override suspend fun append(tenantId: UUID, version: SettingVersion) = db.sql(
        """INSERT INTO setting_version (tenant_id, key, version, value, restored_from, created_by, created_at, approved_by)
           VALUES (:tenant, :key, :version, :value, :restored, :by, :at, :approver)""",
    ).bind("tenant", tenantId).bind("key", version.key).bind("version", version.version).bind("value", mapper.toJson(version.value))
        .bindOrNull("restored", version.restoredFrom).bind("by", version.createdBy).bind("at", version.createdAt.utc()).bindOrNull("approver", version.approvedBy).await()

    /** Sin filtro por tenant a propósito: la política RLS de la transacción ya limita las filas. */
    override suspend fun allowedEmailDomains(): Set<String> {
        return texts(SettingKey.ALLOWED_EMAIL_DOMAINS).toSet()
    }

    override suspend fun leadScoring(): Map<String, Int> = texts(SettingKey.LEAD_SCORING).associate { it.substringBefore('=') to it.substringAfter('=').toInt() }

    override suspend fun disabledModules(): Set<String> = texts(SettingKey.DISABLED_MODULES).toSet()

    override suspend fun locale(): String = value(SettingKey.LOCALE) as String

    override suspend fun retentionDays(): Map<String, Int> = texts(SettingKey.RETENTION_DAYS).associate { it.substringBefore('=') to it.substringAfter('=').toInt() }

    override suspend fun timezone(): String = value(SettingKey.TIMEZONE) as String

    override suspend fun recordingDays(): Int = value(SettingKey.RECORDING_DAYS) as Int

    override suspend fun secondPersonRequired(): Boolean = value(SettingKey.APPROVAL_REQUIRED) == true

    override suspend fun conversationsPerAgent(): Int = value(SettingKey.CONVERSATIONS_PER_AGENT) as Int

    /** Se consulta en cada petición: las dos claves van en una sola lectura. */
    override suspend fun secondStep(): SecondStepRequirement {
        val found = db.sql("SELECT DISTINCT ON (key) * FROM setting_version WHERE key = ANY(:keys) ORDER BY key, version DESC")
            .bind("keys", arrayOf(SettingKey.SECOND_STEP.key, SettingKey.SECOND_STEP_HOURS.key)).map { r -> r.toVersion() }.flow().toList().associate { it.key to it.value }
        fun of(key: SettingKey) = found[key.key] ?: key.defaultValue
        return SecondStepRequirement(SecondStepRequirement.Scope.valueOf((of(SettingKey.SECOND_STEP) as String).uppercase()), of(SettingKey.SECOND_STEP_HOURS) as Int)
    }

    override suspend fun aiAllowed(): Boolean = value(SettingKey.AI) == true

    override suspend fun aiDailyRequests(): Int = value(SettingKey.AI_DAILY) as Int

    override suspend fun transcriptionAllowed(): Boolean = value(SettingKey.TRANSCRIPTION) == true

    private suspend fun texts(key: SettingKey): List<String> = (value(key) as? List<*>).orEmpty().filterIsInstance<String>()

    private suspend fun value(key: SettingKey): Any =
        db.sql("SELECT * FROM setting_version WHERE key = :key ORDER BY version DESC LIMIT 1").bind("key", key.key).map { r -> r.toVersion() }.awaitSingleOrNull()?.value ?: key.defaultValue

    private fun io.r2dbc.spi.Readable.toVersion() = SettingVersion(
        text("key"), int("version"), jsonOrNull("value", mapper)!!, intOrNull("restored_from"), text("created_by"), instant("created_at"), get("approved_by", String::class.java),
    )
}

@Repository
class R2dbcConfigChangeRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : ConfigChangeRepository {
    override suspend fun find(tenantId: UUID, id: UUID): ConfigChange? =
        db.sql("SELECT * FROM config_change WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toChange() }.awaitSingleOrNull()

    override suspend fun pending(tenantId: UUID): List<ConfigChange> =
        db.sql("SELECT * FROM config_change WHERE tenant_id = :tenant AND status = 'PENDING'").bind("tenant", tenantId).map { r -> r.toChange() }.flow().toList()

    override suspend fun recent(tenantId: UUID, limit: Int): List<ConfigChange> =
        db.sql("SELECT * FROM config_change WHERE tenant_id = :tenant ORDER BY (status = 'PENDING') DESC, requested_at DESC LIMIT :limit")
            .bind("tenant", tenantId).bind("limit", limit).map { r -> r.toChange() }.flow().toList()

    override suspend fun insert(tenantId: UUID, change: ConfigChange) = db.sql(
        """INSERT INTO config_change (id, tenant_id, key, value, base_version, restored_from, status, requested_by, requested_by_email, requested_at)
           VALUES (:id, :tenant, :key, :value, :base, :restored, :status, :by, :email, :at)""",
    ).bind("id", change.id).bind("tenant", tenantId).bind("key", change.key).bind("value", mapper.toJson(change.value)).bind("base", change.baseVersion)
        .bindOrNull("restored", change.restoredFrom).bind("status", change.status.name).bind("by", change.requestedBy)
        .bind("email", change.requestedByEmail).bind("at", change.requestedAt.utc()).await()

    override suspend fun decide(tenantId: UUID, change: ConfigChange): Boolean = db.sql(
        """UPDATE config_change SET status = :status, decided_by_email = :email, decided_at = :at, note = :note
           WHERE tenant_id = :tenant AND id = :id AND status = 'PENDING'""",
    ).bind("status", change.status.name).bindOrNull("email", change.decidedByEmail).bindOrNull("at", change.decidedAt?.utc())
        .bindOrNull("note", change.note).bind("tenant", tenantId).bind("id", change.id).fetch().awaitRowsUpdated() == 1L

    override suspend fun lock(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "config:$tenantId").fetch().awaitRowsUpdated()
    }

    private fun io.r2dbc.spi.Readable.toChange() = ConfigChange(
        uuid("id"), text("key"), jsonOrNull("value", mapper)!!, int("base_version"), intOrNull("restored_from"), ChangeStatus.valueOf(text("status")),
        uuid("requested_by"), text("requested_by_email"), instant("requested_at"), get("decided_by_email", String::class.java),
        instantOrNull("decided_at"), get("note", String::class.java),
    )
}

data class RejectChangeRequest(val note: String)

@RestController
@RequestMapping("/api/v1/config-changes")
class ConfigChangeController(private val configuration: ConfigurationService) {
    @GetMapping
    suspend fun recent(caller: Caller) = configuration.changes(caller)

    @PostMapping("/{id}/approval")
    suspend fun approve(caller: Caller, @PathVariable id: UUID) = configuration.approve(caller, id)

    @PostMapping("/{id}/rejection")
    suspend fun reject(caller: Caller, @PathVariable id: UUID, @RequestBody body: RejectChangeRequest) = configuration.reject(caller, id, body.note)

    @PostMapping("/{id}/withdrawal")
    suspend fun withdraw(caller: Caller, @PathVariable id: UUID) = configuration.withdraw(caller, id)
}

data class ChangeSettingRequest(val value: Any?, val expectedVersion: Int)
data class RestoreSettingRequest(val version: Int, val expectedVersion: Int)

@RestController
@RequestMapping("/api/v1/settings")
class ConfigurationController(private val configuration: ConfigurationService) {
    @GetMapping
    suspend fun all(caller: Caller) = configuration.all(caller)

    @GetMapping("/{key}/history")
    suspend fun history(caller: Caller, @PathVariable key: String) = configuration.history(caller, key)

    @PutMapping("/{key}")
    suspend fun change(caller: Caller, @PathVariable key: String, @RequestBody body: ChangeSettingRequest) = configuration.change(caller, key, body.value, body.expectedVersion)

    @PostMapping("/{key}/restoration")
    suspend fun restore(caller: Caller, @PathVariable key: String, @RequestBody body: RestoreSettingRequest) = configuration.restore(caller, key, body.version, body.expectedVersion)
}
