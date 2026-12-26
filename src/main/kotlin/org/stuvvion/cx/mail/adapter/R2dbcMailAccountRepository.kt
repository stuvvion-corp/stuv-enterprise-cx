package org.stuvvion.cx.mail.adapter

import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.Optional
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.mail.application.MailAccountRepository
import org.stuvvion.cx.mail.domain.MailAccount
import org.stuvvion.cx.mail.domain.MailKind
import org.stuvvion.cx.mail.domain.MailLink
import org.stuvvion.cx.mail.domain.MailServer
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.bytes
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope

@Repository
class R2dbcMailAccountRepository(private val db: DatabaseClient, private val search: TenantSearch) : MailAccountRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<MailAccount> =
        db.sql("SELECT * FROM mail_account WHERE tenant_id = :tenant AND (:scope_all OR institution_id = ANY(:scope_ids)) ORDER BY main DESC, address").bind("tenant", tenantId).bindScope(scope).map { r -> r.toAccount() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): MailAccount? = db.sql("SELECT * FROM mail_account WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toAccount() }.awaitSingleOrNull()
    override suspend fun byAddress(tenantId: UUID, address: String): MailAccount? = db.sql("SELECT * FROM mail_account WHERE tenant_id = :tenant AND address = :address").bind("tenant", tenantId).bind("address", address).map { r -> r.toAccount() }.awaitSingleOrNull()
    override suspend fun main(tenantId: UUID): MailAccount? = db.sql("SELECT * FROM mail_account WHERE tenant_id = :tenant AND main").bind("tenant", tenantId).map { r -> r.toAccount() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, account: MailAccount, secret: ByteArray, at: Instant) = db.sql(
        """INSERT INTO mail_account (id, tenant_id, institution_id, kind, address, name, username, smtp_host, smtp_port, imap_host, imap_port, reads, main, secret, renewed_at, last_ok_at, created_by)
           VALUES (:id, :tenant, :institution, :kind, :address, :name, :username, :smtp_host, :smtp_port, :imap_host, :imap_port, :reads, :main, :secret, :at, :at, :by)""",
    ).bindAccount(tenantId, account).bindOrNull("institution", account.institutionId).bind("kind", account.kind.name).bind("address", account.address).bind("secret", secret).bind("at", at.utc()).bind("by", account.createdBy).await()

    override suspend fun update(tenantId: UUID, account: MailAccount): Boolean = db.sql(
        """UPDATE mail_account SET name = :name, username = :username, smtp_host = :smtp_host, smtp_port = :smtp_port, imap_host = :imap_host, imap_port = :imap_port, reads = :reads, main = :main, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindAccount(tenantId, account).bind("version", account.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun clearMain(tenantId: UUID) = db.sql("UPDATE mail_account SET main = false, version = version + 1 WHERE tenant_id = :tenant AND main").bind("tenant", tenantId).await()
    override suspend fun delete(tenantId: UUID, id: UUID) = db.sql("DELETE FROM mail_account WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).await()
    override suspend fun secret(tenantId: UUID, id: UUID): ByteArray? = db.sql("SELECT secret FROM mail_account WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.bytes("secret")!! }.awaitSingleOrNull()

    override suspend fun setSecret(tenantId: UUID, id: UUID, secret: ByteArray, at: Instant) =
        db.sql("UPDATE mail_account SET secret = :secret, renewed_at = :at, last_ok_at = :at, expired = false, problem = NULL, failing_since = NULL WHERE tenant_id = :tenant AND id = :id")
            .bind("secret", secret).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun renewSecret(tenantId: UUID, id: UUID, before: ByteArray, after: ByteArray, at: Instant) =
        db.sql("UPDATE mail_account SET secret = :after, renewed_at = :at WHERE tenant_id = :tenant AND id = :id AND secret = :before").bind("after", after).bind("before", before).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun worked(tenantId: UUID, id: UUID, at: Instant) =
        db.sql("UPDATE mail_account SET last_ok_at = :at, expired = false, problem = NULL, failing_since = NULL WHERE tenant_id = :tenant AND id = :id").bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun failed(tenantId: UUID, id: UUID, problem: String, expired: Boolean, at: Instant): Boolean {
        val before = db.sql("SELECT failing_since FROM mail_account WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> Optional.ofNullable(r.instantOrNull("failing_since")) }.awaitSingleOrNull() ?: return false
        db.sql("UPDATE mail_account SET problem = :problem, expired = :expired, failing_since = coalesce(failing_since, :at) WHERE tenant_id = :tenant AND id = :id")
            .bind("problem", problem.take(300)).bind("expired", expired).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()
        return before.isEmpty
    }

    override suspend fun tenantsWithStaleMail(): List<UUID> = search.withWork("tenants_with_stale_mail()")
    override suspend fun stale(tenantId: UUID, before: Instant): List<MailAccount> =
        db.sql("SELECT * FROM mail_account WHERE tenant_id = :tenant AND kind <> 'SMTP' AND NOT expired AND renewed_at < :before").bind("tenant", tenantId).bind("before", before.utc()).map { r -> r.toAccount() }.flow().toList()

    // ---- conexiones a medias ----
    override suspend fun insertLink(tenantId: UUID, link: MailLink, stateHash: String, now: Instant) {
        db.sql("DELETE FROM mail_link WHERE tenant_id = :tenant AND expires_at < :now").bind("tenant", tenantId).bind("now", now.utc()).await()
        db.sql(
            """INSERT INTO mail_link (id, tenant_id, member_id, kind, institution_id, reads, main, account_id, state_hash, verifier, expires_at)
               VALUES (:id, :tenant, :member, :kind, :institution, :reads, :main, :account, :state, :verifier, :expires)""",
        ).bind("id", link.id).bind("tenant", tenantId).bind("member", link.memberId).bind("kind", link.kind.name).bindOrNull("institution", link.institutionId).bind("reads", link.reads).bind("main", link.main)
            .bindOrNull("account", link.accountId).bind("state", stateHash).bind("verifier", link.verifier).bind("expires", link.expiresAt.utc()).await()
    }

    override suspend fun waitingLink(tenantId: UUID, stateHash: String, now: Instant): MailLink? =
        db.sql("SELECT * FROM mail_link WHERE tenant_id = :tenant AND state_hash = :state AND code_hash IS NULL AND expires_at > :now").bind("tenant", tenantId).bind("state", stateHash).bind("now", now.utc()).map { r -> r.toLink() }.awaitSingleOrNull()

    override suspend fun enterLink(tenantId: UUID, link: MailLink, secret: ByteArray): Boolean =
        db.sql("UPDATE mail_link SET address = :address, name = :name, secret = :secret, code_hash = :code WHERE tenant_id = :tenant AND id = :id AND code_hash IS NULL")
            .bind("address", link.address!!).bindOrNull("name", link.name).bind("secret", secret).bind("code", link.codeHash!!).bind("tenant", tenantId).bind("id", link.id).fetch().awaitRowsUpdated() == 1L

    override suspend fun tryLink(tenantId: UUID, id: UUID, memberId: UUID, now: Instant): Pair<MailLink, ByteArray?>? =
        db.sql("UPDATE mail_link SET attempts = attempts + CASE WHEN code_hash IS NULL THEN 0 ELSE 1 END WHERE tenant_id = :tenant AND id = :id AND member_id = :member AND expires_at > :now RETURNING *")
            .bind("tenant", tenantId).bind("id", id).bind("member", memberId).bind("now", now.utc()).map { r -> r.toLink() to r.bytes("secret") }.awaitSingleOrNull()

    override suspend fun deleteLink(tenantId: UUID, id: UUID) = db.sql("DELETE FROM mail_link WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).await()

    private fun DatabaseClient.GenericExecuteSpec.bindAccount(tenantId: UUID, a: MailAccount) = bind("id", a.id).bind("tenant", tenantId).bindOrNull("name", a.name).bindOrNull("username", a.username).bindOrNull("smtp_host", a.smtp?.host)
        .bindOrNull("smtp_port", a.smtp?.port).bindOrNull("imap_host", a.imap?.host).bindOrNull("imap_port", a.imap?.port).bind("reads", a.reads).bind("main", a.main)

    private fun Readable.toAccount() = MailAccount(
        uuid("id"), MailKind.valueOf(text("kind")), text("address"), textOrNull("name"), uuidOrNull("institution_id"), textOrNull("username"), textOrNull("smtp_host")?.let { MailServer(it, int("smtp_port")) },
        textOrNull("imap_host")?.let { MailServer(it, int("imap_port")) }, bool("reads"), bool("main"), bool("expired"), textOrNull("problem"), instantOrNull("failing_since"), instantOrNull("last_ok_at"), text("created_by"), long("version"),
    )

    private fun Readable.toLink() = MailLink(
        uuid("id"), uuid("member_id"), MailKind.valueOf(text("kind")), uuidOrNull("institution_id"), bool("reads"), bool("main"), uuidOrNull("account_id"), text("verifier"), instant("expires_at"), textOrNull("address"), textOrNull("name"),
        textOrNull("code_hash"), int("attempts"),
    )
}
