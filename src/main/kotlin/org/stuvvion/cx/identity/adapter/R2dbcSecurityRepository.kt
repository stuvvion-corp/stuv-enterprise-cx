package org.stuvvion.cx.identity.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.identity.application.AccessFacts
import org.stuvvion.cx.identity.application.AccessSecurityRepository
import org.stuvvion.cx.identity.application.ConfigVersion
import org.stuvvion.cx.identity.application.SpaceDirectory
import org.stuvvion.cx.identity.domain.AccessRule
import org.stuvvion.cx.identity.domain.AccessRulePlan
import org.stuvvion.cx.identity.domain.SecondStep
import org.stuvvion.cx.identity.domain.SsoLogin
import org.stuvvion.cx.identity.domain.SsoPlan
import org.stuvvion.cx.identity.domain.SsoProvider
import org.stuvvion.cx.identity.domain.SsoSession
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcSecurityRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : AccessSecurityRepository, SpaceDirectory {
    override suspend fun facts(tenantId: UUID, memberId: UUID, sessionKey: String, companySession: UUID?): AccessFacts {
        class Row(val enrolled: Boolean, val proven: Instant?, val rules: Boolean, val provider: Boolean)
        val row = db.sql(
            """SELECT EXISTS (SELECT 1 FROM member_second_step WHERE tenant_id = :tenant AND member_id = :member AND secret IS NOT NULL) AS enrolled,
                      (SELECT verified_at FROM session_proof WHERE tenant_id = :tenant AND member_id = :member AND session = :session) AS proven,
                      EXISTS (SELECT 1 FROM access_rule WHERE tenant_id = :tenant AND active) AS rules, EXISTS (SELECT 1 FROM sso_provider WHERE tenant_id = :tenant AND active) AS provider""",
        ).bind("tenant", tenantId).bind("member", memberId).bind("session", sessionKey)
            .map { r -> Row(r.bool("enrolled"), r.instantOrNull("proven"), r.bool("rules"), r.bool("provider")) }.awaitOne()
        // Lo habitual es que no haya reglas ni proveedor: una sola lectura.
        return AccessFacts(
            row.enrolled, row.proven, if (row.rules) rules(tenantId).filter { it.active } else emptyList(), if (row.provider) provider(tenantId) else null,
            companySession?.let { id -> db.sql("SELECT * FROM sso_session WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toSession() }.awaitSingleOrNull() },
        )
    }

    // ---- verificación en dos pasos ----
    override suspend fun lockSecondStep(tenantId: UUID, memberId: UUID): SecondStep {
        db.sql("INSERT INTO member_second_step (tenant_id, member_id) VALUES (:tenant, :member) ON CONFLICT DO NOTHING").bind("tenant", tenantId).bind("member", memberId).await()
        return db.sql("SELECT * FROM member_second_step WHERE tenant_id = :tenant AND member_id = :member FOR UPDATE").bind("tenant", tenantId).bind("member", memberId).map { r ->
            SecondStep(memberId, r.get("secret", ByteArray::class.java), r.get("pending", ByteArray::class.java), r.instantOrNull("confirmed_at"), r.long("last_step"), r.int("failures"), r.instantOrNull("locked_until"))
        }.awaitOne()
    }

    override suspend fun secondStepActive(tenantId: UUID, memberId: UUID): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM member_second_step WHERE tenant_id = :tenant AND member_id = :member AND secret IS NOT NULL) AS found").bind("tenant", tenantId).bind("member", memberId).map { r -> r.bool("found") }.awaitOne()

    override suspend fun save(tenantId: UUID, step: SecondStep) = db.sql(
        "UPDATE member_second_step SET secret = :secret, pending = :pending, confirmed_at = :confirmed, last_step = :last, failures = :failures, locked_until = :locked WHERE tenant_id = :tenant AND member_id = :member",
    ).bindOrNull("secret", step.secret).bindOrNull("pending", step.pending).bindOrNull("confirmed", step.confirmedAt?.utc()).bind("last", step.lastPeriod).bind("failures", step.failures)
        .bindOrNull("locked", step.lockedUntil?.utc()).bind("tenant", tenantId).bind("member", step.memberId).await()

    override suspend fun removeSecondStep(tenantId: UUID, memberId: UUID) {
        for (table in listOf("member_recovery_code", "session_proof", "member_second_step")) db.sql("DELETE FROM $table WHERE tenant_id = :tenant AND member_id = :member").bind("tenant", tenantId).bind("member", memberId).await()
    }

    override suspend fun replaceRecoveryCodes(tenantId: UUID, memberId: UUID, hashes: List<String>) {
        db.sql("DELETE FROM member_recovery_code WHERE tenant_id = :tenant AND member_id = :member").bind("tenant", tenantId).bind("member", memberId).await()
        db.sql("INSERT INTO member_recovery_code (tenant_id, member_id, hash) SELECT :tenant, :member, unnest(:hashes::text[])").bind("tenant", tenantId).bind("member", memberId).bind("hashes", hashes.toTypedArray()).await()
    }

    override suspend fun useRecoveryCode(tenantId: UUID, memberId: UUID, hash: String): Boolean =
        db.sql("DELETE FROM member_recovery_code WHERE tenant_id = :tenant AND member_id = :member AND hash = :hash").bind("tenant", tenantId).bind("member", memberId).bind("hash", hash).fetch().awaitRowsUpdated() == 1L

    override suspend fun recoveryCodes(tenantId: UUID, memberId: UUID): Int =
        db.sql("SELECT count(*)::int AS n FROM member_recovery_code WHERE tenant_id = :tenant AND member_id = :member").bind("tenant", tenantId).bind("member", memberId).map { r -> r.int("n") }.awaitOne()

    override suspend fun prove(tenantId: UUID, memberId: UUID, sessionKey: String, at: Instant) {
        // Las de sesiones viejas ya no valen: el máximo son 720 horas.
        db.sql("DELETE FROM session_proof WHERE tenant_id = :tenant AND member_id = :member AND verified_at < :at::timestamptz - interval '30 days'").bind("tenant", tenantId).bind("member", memberId).bind("at", at.utc()).await()
        db.sql("INSERT INTO session_proof (tenant_id, member_id, session, verified_at) VALUES (:tenant, :member, :session, :at) ON CONFLICT (tenant_id, member_id, session) DO UPDATE SET verified_at = excluded.verified_at")
            .bind("tenant", tenantId).bind("member", memberId).bind("session", sessionKey).bind("at", at.utc()).await()
    }

    // ---- reglas ----
    override suspend fun rules(tenantId: UUID): List<AccessRule> = db.sql("SELECT * FROM access_rule WHERE tenant_id = :tenant ORDER BY lower(name)").bind("tenant", tenantId)
        .map { r -> AccessRule(r.uuid("id"), r.text("name"), r.plan(), r.bool("active"), r.long("version")) }.flow().toList()

    override suspend fun insert(tenantId: UUID, rule: AccessRule, by: String, at: Instant) {
        db.sql("INSERT INTO access_rule (id, tenant_id, name, plan, active) VALUES (:id, :tenant, :name, :plan, :active)")
            .bind("id", rule.id).bind("tenant", tenantId).bind("name", rule.name).bind("plan", mapper.toJson(rule.plan)).bind("active", rule.active).await()
        append(tenantId, rule.id, 1, "RULE", rule.snapshot(), by, at)
    }

    override suspend fun update(tenantId: UUID, rule: AccessRule, by: String, at: Instant): Boolean {
        val done = db.sql("UPDATE access_rule SET name = :name, plan = :plan, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bind("name", rule.name).bind("plan", mapper.toJson(rule.plan)).bind("active", rule.active).bind("tenant", tenantId).bind("id", rule.id).bind("version", rule.version).fetch().awaitRowsUpdated() == 1L
        if (done) append(tenantId, rule.id, rule.version + 1, "RULE", rule.snapshot(), by, at)
        return done
    }

    override suspend fun ruleVersions(tenantId: UUID, id: UUID) = versions(tenantId, id)

    private fun AccessRule.snapshot() = mapOf("name" to name, "active" to active, "plan" to plan)

    private suspend fun append(tenantId: UUID, id: UUID, version: Long, kind: String, plan: Any, by: String, at: Instant) = db.sql(
        "INSERT INTO security_config_version (tenant_id, entity_id, version, kind, plan, created_by, created_at) VALUES (:tenant, :id, :version, :kind, :plan, :by, :at)",
    ).bind("tenant", tenantId).bind("id", id).bind("version", version).bind("kind", kind).bind("plan", mapper.toJson(plan)).bind("by", by).bind("at", at.utc()).await()

    private suspend fun versions(tenantId: UUID, id: UUID): List<ConfigVersion> = db.sql("SELECT * FROM security_config_version WHERE tenant_id = :tenant AND entity_id = :id ORDER BY version DESC")
        .bind("tenant", tenantId).bind("id", id).map { r -> ConfigVersion(r.long("version"), mapper.readValue(r.get("plan", Json::class.java)!!.asString(), Any::class.java), r.text("created_by"), r.instant("created_at")) }.flow().toList()

    // ---- proveedor de la empresa ----
    override suspend fun tenantOf(code: String): UUID? = search.owner("sso_tenant(:key)", code)

    override suspend fun provider(tenantId: UUID): SsoProvider? = db.sql("SELECT * FROM sso_provider WHERE tenant_id = :tenant").bind("tenant", tenantId)
        .map { r -> SsoProvider(r.text("code"), mapper.readValue(r.get("plan", Json::class.java)!!.asString(), SsoPlan::class.java), r.get("secret", ByteArray::class.java)!!, r.bool("active"), r.long("version")) }.awaitSingleOrNull()

    override suspend fun saveProvider(tenantId: UUID, provider: SsoProvider, by: String, at: Instant): Boolean {
        val done = db.sql(
            """INSERT INTO sso_provider (tenant_id, code, plan, secret, active, version) VALUES (:tenant, :code, :plan, :secret, :active, :version)
               ON CONFLICT (tenant_id) DO UPDATE SET code = excluded.code, plan = excluded.plan, secret = excluded.secret, active = excluded.active, version = excluded.version
               WHERE sso_provider.version = excluded.version - 1""",
        ).bind("tenant", tenantId).bind("code", provider.code).bind("plan", mapper.toJson(provider.plan)).bind("secret", provider.secret).bind("active", provider.active).bind("version", provider.version).fetch().awaitRowsUpdated() == 1L
        if (done) append(tenantId, tenantId, provider.version, "SSO", mapOf("code" to provider.code, "active" to provider.active, "plan" to provider.plan), by, at)
        return done
    }

    override suspend fun providerVersions(tenantId: UUID) = versions(tenantId, tenantId)

    override suspend fun linkedMember(tenantId: UUID, issuer: String, subject: String): UUID? = db.sql("SELECT member_id FROM sso_identity WHERE tenant_id = :tenant AND issuer = :issuer AND subject = :subject")
        .bind("tenant", tenantId).bind("issuer", issuer).bind("subject", subject).map { r -> r.uuid("member_id") }.awaitSingleOrNull()

    override suspend fun linked(tenantId: UUID, issuer: String, memberId: UUID): Boolean = db.sql("SELECT EXISTS (SELECT 1 FROM sso_identity WHERE tenant_id = :tenant AND issuer = :issuer AND member_id = :member) AS found")
        .bind("tenant", tenantId).bind("issuer", issuer).bind("member", memberId).map { r -> r.bool("found") }.awaitOne()

    override suspend fun link(tenantId: UUID, issuer: String, subject: String, memberId: UUID, at: Instant) = db.sql("INSERT INTO sso_identity (tenant_id, issuer, subject, member_id, linked_at) VALUES (:tenant, :issuer, :subject, :member, :at)")
        .bind("tenant", tenantId).bind("issuer", issuer).bind("subject", subject).bind("member", memberId).bind("at", at.utc()).await()

    override suspend fun unlink(tenantId: UUID, memberId: UUID) = db.sql("DELETE FROM sso_identity WHERE tenant_id = :tenant AND member_id = :member").bind("tenant", tenantId).bind("member", memberId).await()

    override suspend fun insertLogin(login: SsoLogin, stateHash: String, now: Instant) {
        db.sql("DELETE FROM sso_login WHERE tenant_id = :tenant AND expires_at < :now").bind("tenant", login.tenantId).bind("now", now.utc()).await()
        db.sql("INSERT INTO sso_login (state_hash, tenant_id, nonce, verifier, challenge, return_to, expires_at) VALUES (:state, :tenant, :nonce, :verifier, :challenge, :return, :expires)")
            .bind("state", stateHash).bind("tenant", login.tenantId).bind("nonce", login.nonce).bind("verifier", login.verifier).bind("challenge", login.challenge).bind("return", login.returnTo).bind("expires", login.expiresAt.utc()).await()
    }

    override suspend fun findLogin(tenantId: UUID, stateHash: String, now: Instant): SsoLogin? = db.sql("SELECT * FROM sso_login WHERE tenant_id = :tenant AND state_hash = :state AND ticket_hash IS NULL AND expires_at > :now")
        .bind("tenant", tenantId).bind("state", stateHash).bind("now", now.utc()).map { r -> r.toLogin() }.awaitSingleOrNull()

    override suspend fun completeLogin(tenantId: UUID, stateHash: String, ticketHash: String, memberId: UUID, strong: Boolean, expiresAt: Instant): Boolean =
        db.sql("UPDATE sso_login SET ticket_hash = :ticket, member_id = :member, strong = :strong, expires_at = :expires WHERE tenant_id = :tenant AND state_hash = :state AND ticket_hash IS NULL")
            .bind("ticket", ticketHash).bind("member", memberId).bind("strong", strong).bind("expires", expiresAt.utc()).bind("tenant", tenantId).bind("state", stateHash).fetch().awaitRowsUpdated() == 1L

    override suspend fun takeLogin(tenantId: UUID, ticketHash: String, now: Instant): SsoLogin? = db.sql("DELETE FROM sso_login WHERE tenant_id = :tenant AND ticket_hash = :ticket RETURNING *")
        .bind("tenant", tenantId).bind("ticket", ticketHash).map { r -> r.toLogin() }.awaitSingleOrNull()?.takeIf { it.expiresAt.isAfter(now) }

    override suspend fun insertSession(tenantId: UUID, session: SsoSession, refreshHash: String) {
        db.sql("DELETE FROM sso_session WHERE tenant_id = :tenant AND expires_at < :now").bind("tenant", tenantId).bind("now", session.createdAt.utc()).await()
        db.sql("INSERT INTO sso_session (id, tenant_id, member_id, strong, refresh_hash, created_at, expires_at) VALUES (:id, :tenant, :member, :strong, :hash, :created, :expires)")
            .bind("id", session.id).bind("tenant", tenantId).bind("member", session.memberId).bind("strong", session.strong).bind("hash", refreshHash).bind("created", session.createdAt.utc()).bind("expires", session.expiresAt.utc()).await()
    }

    override suspend fun sessionByRefresh(tenantId: UUID, refreshHash: String) = session(tenantId, "refresh_hash", refreshHash)
    override suspend fun sessionByUsedRefresh(tenantId: UUID, refreshHash: String) = session(tenantId, "previous_hash", refreshHash)
    private suspend fun session(tenantId: UUID, column: String, hash: String): SsoSession? =
        db.sql("SELECT * FROM sso_session WHERE tenant_id = :tenant AND $column = :hash LIMIT 1").bind("tenant", tenantId).bind("hash", hash).map { r -> r.toSession() }.awaitSingleOrNull()

    override suspend fun rotate(tenantId: UUID, sessionId: UUID, from: String, to: String): Boolean =
        db.sql("UPDATE sso_session SET refresh_hash = :to, previous_hash = :from WHERE tenant_id = :tenant AND id = :id AND refresh_hash = :from").bind("to", to).bind("from", from).bind("tenant", tenantId).bind("id", sessionId).fetch().awaitRowsUpdated() == 1L

    override suspend fun revokeSession(tenantId: UUID, sessionId: UUID, at: Instant) =
        db.sql("UPDATE sso_session SET revoked_at = :at WHERE tenant_id = :tenant AND id = :id AND revoked_at IS NULL").bind("at", at.utc()).bind("tenant", tenantId).bind("id", sessionId).await()

    override suspend fun revokeSessions(tenantId: UUID, memberId: UUID?, at: Instant) =
        db.sql("UPDATE sso_session SET revoked_at = :at WHERE tenant_id = :tenant AND (:member::uuid IS NULL OR member_id = :member) AND revoked_at IS NULL").bind("at", at.utc()).bind("tenant", tenantId).bindOrNull("member", memberId).await()

    private fun Readable.plan() = mapper.readValue(get("plan", Json::class.java)!!.asString(), AccessRulePlan::class.java)
    private fun Readable.toLogin() = SsoLogin(uuid("tenant_id"), text("nonce"), text("verifier"), text("challenge"), text("return_to"), instant("expires_at"), uuidOrNull("member_id"), bool("strong"))
    private fun Readable.toSession() = SsoSession(uuid("id"), uuid("member_id"), bool("strong"), instant("created_at"), instant("expires_at"), instantOrNull("revoked_at"))
}
