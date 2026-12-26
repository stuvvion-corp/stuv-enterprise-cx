package org.stuvvion.cx.identity.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.mono
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.identity.application.AccessChange
import org.stuvvion.cx.identity.application.AccessChangeKind
import org.stuvvion.cx.identity.application.AccessChangeRepository
import org.stuvvion.cx.identity.application.AccessChangeService
import org.stuvvion.cx.identity.application.AccessChangeStatus
import org.stuvvion.cx.identity.application.AccessContent
import org.stuvvion.cx.identity.application.ApiKey
import org.stuvvion.cx.identity.application.ApiKeyRepository
import org.stuvvion.cx.identity.application.ApiKeyService
import org.stuvvion.cx.shared.adapter.Databases
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuids
import org.stuvvion.cx.shared.domain.Caller
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcApiKeyRepository(private val db: DatabaseClient, private val databases: Databases) : ApiKeyRepository {
    override suspend fun all(tenantId: UUID): List<ApiKey> = db.sql(
        """SELECT k.*, ARRAY(SELECT r.id FROM member_role mr JOIN role r ON r.tenant_id = mr.tenant_id AND r.id = mr.role_id WHERE mr.tenant_id = k.tenant_id AND mr.member_id = k.member_id ORDER BY r.id) AS role_ids,
           ARRAY(SELECT r.name FROM member_role mr JOIN role r ON r.tenant_id = mr.tenant_id AND r.id = mr.role_id WHERE mr.tenant_id = k.tenant_id AND mr.member_id = k.member_id ORDER BY r.id) AS role_names
           FROM api_key k WHERE k.tenant_id = :tenant ORDER BY k.created_at DESC""",
    ).bind("tenant", tenantId).map { r ->
        ApiKey(
            r.uuid("id"), r.uuid("member_id"), r.text("name"), r.text("hint"), r.uuids("role_ids").zip(r.texts("role_names"), ::PersonRef), r.text("created_by"), r.instant("created_at"), r.instant("expires_at"),
            r.instantOrNull("last_used_at"), r.instantOrNull("revoked_at"),
        )
    }.flow().toList()

    override suspend fun insert(tenantId: UUID, key: ApiKey, hash: ByteArray) =
        db.sql("INSERT INTO api_key (id, tenant_id, member_id, name, hash, hint, created_by, created_at, expires_at) VALUES (:id, :tenant, :member, :name, :hash, :hint, :by, :at, :expires)")
            .bind("id", key.id).bind("tenant", tenantId).bind("member", key.memberId).bind("name", key.name).bind("hash", hash).bind("hint", key.hint).bind("by", key.createdBy).bind("at", key.createdAt.utc())
            .bind("expires", key.expiresAt.utc()).await()

    override suspend fun replace(tenantId: UUID, id: UUID, hash: ByteArray, hint: String, expiresAt: Instant) =
        db.sql("UPDATE api_key SET hash = :hash, hint = :hint, expires_at = :expires WHERE tenant_id = :tenant AND id = :id").bind("hash", hash).bind("hint", hint).bind("expires", expiresAt.utc()).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun revoke(tenantId: UUID, id: UUID, at: Instant) = db.sql("UPDATE api_key SET revoked_at = :at WHERE tenant_id = :tenant AND id = :id").bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun identify(hash: ByteArray): Pair<UUID, UUID>? = databases.everywhere({ it.first }, complete = true) {
        db.sql("SELECT * FROM api_key_identity(:hash)").bind("hash", hash).map { r -> r.uuid("tenant") to r.uuid("subject") }.flow().toList()
    }.firstOrNull()
}

@Repository
class R2dbcAccessChangeRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : AccessChangeRepository {
    override suspend fun recent(tenantId: UUID, limit: Int): List<AccessChange> =
        db.sql("SELECT * FROM access_change WHERE tenant_id = :tenant ORDER BY (status = 'PENDING') DESC, requested_at DESC LIMIT :limit").bind("tenant", tenantId).bind("limit", limit).map { r -> r.toChange() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): AccessChange? = db.sql("SELECT * FROM access_change WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toChange() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, change: AccessChange): Boolean = db.sql(
        """INSERT INTO access_change (id, tenant_id, kind, target_id, target_name, before, after, base_version, status, requested_by, requested_email, requested_at)
           VALUES (:id, :tenant, :kind, :target, :name, :before, :after, :version, 'PENDING', :by, :email, :at) ON CONFLICT DO NOTHING""",
    ).bind("id", change.id).bind("tenant", tenantId).bind("kind", change.kind.name).bind("target", change.targetId).bind("name", change.targetName).bind("before", mapper.toJson(change.before))
        .bind("after", mapper.toJson(Stored(change.after, change.content))).bind("version", change.baseVersion).bind("by", change.requestedBy).bind("email", change.requestedEmail).bind("at", change.requestedAt.utc()).fetch().awaitRowsUpdated() == 1L

    override suspend fun decide(tenantId: UUID, change: AccessChange): Boolean =
        db.sql("UPDATE access_change SET status = :status, decided_email = :email, decided_at = :at, note = :note WHERE tenant_id = :tenant AND id = :id AND status = 'PENDING'")
            .bind("status", change.status.name).bind("email", change.decidedEmail!!).bind("at", change.decidedAt!!.utc()).bindOrNull("note", change.note).bind("tenant", tenantId).bind("id", change.id).fetch().awaitRowsUpdated() == 1L

    private data class Stored(val names: List<String>, val content: AccessContent)

    private fun Readable.toChange(): AccessChange {
        val after = mapper.readValue(get("after", Json::class.java)!!.asString(), Stored::class.java)
        return AccessChange(
            uuid("id"), AccessChangeKind.valueOf(text("kind")), uuid("target_id"), text("target_name"), mapper.readValue(get("before", Json::class.java)!!.asString(), Array<String>::class.java).toList(), after.names, after.content,
            long("base_version"), AccessChangeStatus.valueOf(text("status")), uuid("requested_by"), text("requested_email"), instant("requested_at"), textOrNull("decided_email"), instantOrNull("decided_at"), textOrNull("note"),
        )
    }
}

/** Una clave de API se presenta como cualquier token: `Authorization: Bearer cxk_…`. */
class ApiKeyDecoder(private val tokens: ReactiveJwtDecoder, private val keys: ApiKeyRepository) : ReactiveJwtDecoder {
    override fun decode(token: String): Mono<Jwt> = if (!token.startsWith(ApiKeyService.KEY_PREFIX)) tokens.decode(token) else mono {
        val (tenant, subject) = keys.identify(ApiKeyService.hash(token)) ?: throw BadJwtException("invalid key")
        // El token no se guarda: quien lo lea solo sabe que fue una clave.
        Jwt.withTokenValue("api-key").header("alg", "none").subject(subject.toString()).claim("org_id", tenant.toString()).claim("role", "API").build()
    }
}

data class CreateKeyRequest(val name: String, val roleIds: Set<UUID>, val days: Int = 365)
data class RotateKeyRequest(val days: Int = 365)
data class DecisionNote(val note: String)

@RestController
@RequestMapping("/api/v1")
class AccessController(private val keys: ApiKeyService, private val changes: AccessChangeService) {
    @GetMapping("/api-keys") suspend fun all(caller: Caller) = keys.all(caller)
    @PostMapping("/api-keys") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: CreateKeyRequest) = keys.create(caller, b.name, b.roleIds, b.days)
    @PostMapping("/api-keys/{id}/rotation") suspend fun rotate(caller: Caller, @PathVariable id: UUID, @RequestBody b: RotateKeyRequest) = keys.rotate(caller, id, b.days)
    @DeleteMapping("/api-keys/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun revoke(caller: Caller, @PathVariable id: UUID) = keys.revoke(caller, id)

    @GetMapping("/access-changes") suspend fun changes(caller: Caller) = changes.recent(caller)
    @PostMapping("/access-changes/{id}/approval") suspend fun approve(caller: Caller, @PathVariable id: UUID) = changes.approve(caller, id)
    @PostMapping("/access-changes/{id}/rejection") suspend fun reject(caller: Caller, @PathVariable id: UUID, @RequestBody b: DecisionNote) = changes.reject(caller, id, b.note)
    @PostMapping("/access-changes/{id}/withdrawal") suspend fun withdraw(caller: Caller, @PathVariable id: UUID) = changes.withdraw(caller, id)
}
