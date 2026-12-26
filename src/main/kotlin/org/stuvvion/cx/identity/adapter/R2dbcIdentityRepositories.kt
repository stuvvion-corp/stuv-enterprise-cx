package org.stuvvion.cx.identity.adapter

import io.r2dbc.spi.Readable
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.identity.application.MemberFilter
import org.stuvvion.cx.identity.application.MemberRepository
import org.stuvvion.cx.identity.application.RoleRepository
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.Role
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull

private fun Readable.toRole() = Role(uuid("id"), text("name"), text("description"), bool("system"), texts("permissions").mapNotNullTo(mutableSetOf(), Permission::of), long("version"))

@Repository
class R2dbcRoleRepository(private val db: DatabaseClient) : RoleRepository {
    override suspend fun all(tenantId: UUID): List<Role> =
        db.sql("SELECT * FROM role WHERE tenant_id = :tenant ORDER BY system DESC, lower(name)").bind("tenant", tenantId).map { r -> r.toRole() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): Role? =
        db.sql("SELECT * FROM role WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toRole() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, role: Role) = db.sql(
        "INSERT INTO role (id, tenant_id, name, description, system, permissions) VALUES (:id, :tenant, :name, :description, :system, :permissions)",
    ).bind("id", role.id).bind("tenant", tenantId).bind("name", role.name).bind("description", role.description).bind("system", role.system)
        .bind("permissions", role.codes()).await()

    override suspend fun update(tenantId: UUID, role: Role): Boolean = db.sql(
        """UPDATE role SET name = :name, description = :description, permissions = :permissions, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version AND NOT system""",
    ).bind("name", role.name).bind("description", role.description).bind("permissions", role.codes())
        .bind("tenant", tenantId).bind("id", role.id).bind("version", role.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun assignments(tenantId: UUID, id: UUID): Int =
        db.sql("SELECT count(*)::int AS n FROM member_role WHERE tenant_id = :tenant AND role_id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.int("n") }.awaitOne()

    override suspend fun delete(tenantId: UUID, id: UUID) =
        db.sql("DELETE FROM role WHERE tenant_id = :tenant AND id = :id AND NOT system").bind("tenant", tenantId).bind("id", id).await()

    private fun Role.codes() = storedPermissions.map { it.code }.sorted().toTypedArray()
}

@Repository
class R2dbcMemberRepository(private val db: DatabaseClient, private val roles: R2dbcRoleRepository) : MemberRepository {
    override suspend fun find(tenantId: UUID, id: UUID) = select(tenantId, "m.id = :v", id)
    override suspend fun findBySubject(tenantId: UUID, subject: UUID) = select(tenantId, "m.subject = :v", subject)
    override suspend fun findByEmail(tenantId: UUID, email: String) = select(tenantId, "m.email = :v", email)

    private suspend fun select(tenantId: UUID, condition: String, value: Any): Member? =
        db.sql("SELECT m.*, $ROLE_IDS FROM member m WHERE m.tenant_id = :tenant AND $condition").bind("tenant", tenantId).bind("v", value)
            .map { r -> r.toMember() to r.roleIds() }.awaitSingleOrNull()?.let { (member, ids) -> withRoles(tenantId, listOf(member to ids)).single() }

    override suspend fun page(tenantId: UUID, filter: MemberFilter, afterEmail: String?, limit: Int): List<Member> = withRoles(
        tenantId,
        db.sql(
            """SELECT m.*, $ROLE_IDS FROM member m WHERE m.tenant_id = :tenant AND NOT m.machine AND (:after::text IS NULL OR m.email > :after)
               AND (:search::text IS NULL OR position(:search in m.email) > 0 OR position(:search in lower(m.display_name)) > 0)
               AND (:status::text IS NULL OR m.status = :status)
               AND (:role::uuid IS NULL OR EXISTS (SELECT 1 FROM member_role mr WHERE mr.tenant_id = m.tenant_id AND mr.member_id = m.id AND mr.role_id = :role))
               ORDER BY m.email LIMIT :limit""",
        ).bind("tenant", tenantId).bindOrNull("after", afterEmail).bindOrNull("search", filter.search).bindOrNull("status", filter.status?.name).bindOrNull("role", filter.roleId).bind("limit", limit).map { r -> r.toMember() to r.roleIds() }.flow().toList(),
    )

    private suspend fun withRoles(tenantId: UUID, rows: List<Pair<Member, Set<UUID>>>): List<Member> {
        if (rows.isEmpty()) return emptyList()
        val all = roles.all(tenantId)
        return rows.map { (member, ids) -> member.copy(roles = all.filter { it.id in ids }) }
    }

    override suspend fun insert(tenantId: UUID, member: Member) = db.sql(
        """INSERT INTO member (id, tenant_id, email, display_name, subject, status, created_at, activated_at, machine, company_subject)
           VALUES (:id, :tenant, :email, :name, :subject, :status, :created, :activated, :machine, :company)""",
    ).bind("id", member.id).bind("tenant", tenantId).bind("email", member.email).bind("name", member.displayName).bindOrNull("subject", member.subject)
        .bind("status", member.status.name).bind("created", member.createdAt.utc()).bindOrNull<OffsetDateTime>("activated", member.activatedAt?.utc()).bind("machine", member.machine).bind("company", member.companySubject).await()

    override suspend fun update(tenantId: UUID, member: Member): Boolean = db.sql(
        """UPDATE member SET display_name = :name, subject = :subject, status = :status, activated_at = :activated, company_subject = :company, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("name", member.displayName).bindOrNull("subject", member.subject).bind("status", member.status.name).bindOrNull<OffsetDateTime>("activated", member.activatedAt?.utc()).bind("company", member.companySubject)
        .bind("tenant", tenantId).bind("id", member.id).bind("version", member.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun replaceRoles(tenantId: UUID, memberId: UUID, roleIds: Set<UUID>) {
        db.sql("DELETE FROM member_role WHERE tenant_id = :tenant AND member_id = :member").bind("tenant", tenantId).bind("member", memberId).await()
        db.sql("INSERT INTO member_role (tenant_id, member_id, role_id) SELECT :tenant, :member, unnest(:roles::uuid[])")
            .bind("tenant", tenantId).bind("member", memberId).bind("roles", roleIds.toTypedArray()).await()
    }

    override suspend fun activeAdministrators(tenantId: UUID): Int = db.sql(
        """SELECT count(*)::int AS n FROM member m JOIN member_role mr ON mr.tenant_id = m.tenant_id AND mr.member_id = m.id
           JOIN role r ON r.tenant_id = mr.tenant_id AND r.id = mr.role_id WHERE m.tenant_id = :tenant AND m.status = 'ACTIVE' AND r.system""",
    ).bind("tenant", tenantId).map { r -> r.int("n") }.awaitOne()

    override suspend fun othersWith(tenantId: UUID, permission: Permission, except: UUID): Int = db.sql(
        """SELECT count(DISTINCT m.id)::int AS n FROM member m JOIN member_role mr ON mr.tenant_id = m.tenant_id AND mr.member_id = m.id
           JOIN role r ON r.tenant_id = mr.tenant_id AND r.id = mr.role_id
           WHERE m.tenant_id = :tenant AND m.status = 'ACTIVE' AND NOT m.machine AND m.id <> :except AND (r.system OR :permission = ANY(r.permissions))""",
    ).bind("tenant", tenantId).bind("except", except).bind("permission", permission.code).map { r -> r.int("n") }.awaitOne()

    override suspend fun present(tenantId: UUID): Set<UUID> =
        db.sql("SELECT id FROM member WHERE tenant_id = :tenant AND NOT machine AND status <> 'SUSPENDED'").bind("tenant", tenantId).map { r -> r.uuid("id") }.flow().toList().toSet()

    override suspend fun peopleWith(tenantId: UUID, permission: Permission): List<PersonRef> = db.sql(
        """SELECT m.id, m.display_name FROM member m WHERE m.tenant_id = :tenant AND m.status <> 'SUSPENDED' AND NOT m.machine AND EXISTS (
               SELECT 1 FROM member_role mr JOIN role r ON r.tenant_id = mr.tenant_id AND r.id = mr.role_id
               WHERE mr.tenant_id = m.tenant_id AND mr.member_id = m.id AND (r.system OR :permission = ANY(r.permissions)))
           ORDER BY lower(m.display_name), m.id""",
    ).bind("tenant", tenantId).bind("permission", permission.code).map { r -> PersonRef(r.uuid("id"), r.text("display_name")) }.flow().toList()

    override suspend fun lockAdministration(tenantId: UUID) {
        db.sql("SELECT id FROM tenant WHERE id = :tenant FOR UPDATE").bind("tenant", tenantId).map { r -> r.uuid("id") }.awaitOne()
    }

    private fun Readable.roleIds() = get("role_ids", Array<UUID>::class.java)!!.toSet()
    private fun Readable.toMember() = Member(
        uuid("id"), text("email"), text("display_name"), uuidOrNull("subject"), MemberStatus.valueOf(text("status")),
        instant("created_at"), instantOrNull("activated_at"), long("version"), emptyList(), bool("machine"), bool("company_subject"),
    )

    private companion object {
        const val ROLE_IDS = "ARRAY(SELECT mr.role_id FROM member_role mr WHERE mr.tenant_id = m.tenant_id AND mr.member_id = m.id) AS role_ids"
    }
}
