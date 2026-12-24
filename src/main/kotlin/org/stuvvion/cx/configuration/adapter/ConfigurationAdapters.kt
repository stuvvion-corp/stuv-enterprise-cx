package org.stuvvion.cx.configuration.adapter

import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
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
import org.stuvvion.cx.configuration.api.MemberPolicy
import org.stuvvion.cx.configuration.application.ConfigurationService
import org.stuvvion.cx.configuration.application.SettingRepository
import org.stuvvion.cx.configuration.domain.SettingKey
import org.stuvvion.cx.configuration.domain.SettingVersion
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.domain.Caller
import tools.jackson.databind.json.JsonMapper

@Repository
class R2dbcSettingRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : SettingRepository, MemberPolicy {
    override suspend fun current(tenantId: UUID): List<SettingVersion> = db.sql(
        "SELECT DISTINCT ON (key) * FROM setting_version WHERE tenant_id = :tenant ORDER BY key, version DESC",
    ).bind("tenant", tenantId).map { r -> r.toVersion() }.flow().toList()

    override suspend fun history(tenantId: UUID, key: String): List<SettingVersion> =
        db.sql("SELECT * FROM setting_version WHERE tenant_id = :tenant AND key = :key ORDER BY version DESC")
            .bind("tenant", tenantId).bind("key", key).map { r -> r.toVersion() }.flow().toList()

    override suspend fun append(tenantId: UUID, version: SettingVersion) = db.sql(
        """INSERT INTO setting_version (tenant_id, key, version, value, restored_from, created_by, created_at)
           VALUES (:tenant, :key, :version, :value, :restored, :by, :at)""",
    ).bind("tenant", tenantId).bind("key", version.key).bind("version", version.version).bind("value", mapper.toJson(version.value))
        .bindOrNull("restored", version.restoredFrom).bind("by", version.createdBy).bind("at", version.createdAt.utc()).await()

    /** Sin filtro por tenant a propósito: la política RLS de la transacción ya limita las filas. */
    override suspend fun allowedEmailDomains(): Set<String> {
        val value = db.sql("SELECT * FROM setting_version WHERE key = :key ORDER BY version DESC LIMIT 1")
            .bind("key", SettingKey.ALLOWED_EMAIL_DOMAINS.key).map { r -> r.toVersion() }.awaitSingleOrNull()?.value
        return (value as? List<*>).orEmpty().filterIsInstance<String>().toSet()
    }

    private fun io.r2dbc.spi.Readable.toVersion() = SettingVersion(
        text("key"), int("version"), jsonOrNull("value", mapper)!!, intOrNull("restored_from"), text("created_by"), instant("created_at"),
    )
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
