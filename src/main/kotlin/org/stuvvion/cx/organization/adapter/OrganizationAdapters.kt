package org.stuvvion.cx.organization.adapter

import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.organization.application.OrganizationRepository
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.organization.domain.Institution
import org.stuvvion.cx.organization.domain.InstitutionKind
import org.stuvvion.cx.organization.domain.OrgUnit
import org.stuvvion.cx.organization.domain.UnitKind
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.adapter.uuids
import org.stuvvion.cx.shared.domain.Caller

@Repository
class R2dbcOrganizationRepository(private val db: DatabaseClient) : OrganizationRepository {
    override suspend fun units(tenantId: UUID): List<OrgUnit> = db.sql(
        """SELECT u.*, ARRAY(SELECT m.member_id FROM org_unit_member m WHERE m.tenant_id = u.tenant_id AND m.unit_id = u.id) AS member_ids
           FROM org_unit u WHERE u.tenant_id = :tenant ORDER BY lower(u.name)""",
    ).bind("tenant", tenantId).map { r ->
        OrgUnit(r.uuid("id"), r.uuidOrNull("parent_id"), UnitKind.valueOf(r.text("kind")), r.text("name"), r.bool("active"), r.long("version"), r.uuids("member_ids"), r.uuidOrNull("leader_id"))
    }.flow().toList()

    override suspend fun lockStructure(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "org:$tenantId").fetch().awaitRowsUpdated()
    }

    override suspend fun insert(tenantId: UUID, unit: OrgUnit) = db.sql(
        "INSERT INTO org_unit (id, tenant_id, parent_id, kind, name, active) VALUES (:id, :tenant, :parent, :kind, :name, :active)",
    ).bind("id", unit.id).bind("tenant", tenantId).bindOrNull("parent", unit.parentId).bind("kind", unit.kind.name).bind("name", unit.name).bind("active", unit.active).await()

    override suspend fun update(tenantId: UUID, unit: OrgUnit): Boolean = db.sql(
        "UPDATE org_unit SET name = :name, active = :active, parent_id = :parent, leader_id = :leader, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version",
    ).bind("name", unit.name).bind("active", unit.active).bindOrNull("parent", unit.parentId).bindOrNull("leader", unit.leaderId)
        .bind("tenant", tenantId).bind("id", unit.id).bind("version", unit.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun replaceMembers(tenantId: UUID, unitId: UUID, memberIds: Set<UUID>) {
        db.sql("DELETE FROM org_unit_member WHERE tenant_id = :tenant AND unit_id = :unit").bind("tenant", tenantId).bind("unit", unitId).await()
        db.sql("INSERT INTO org_unit_member (tenant_id, unit_id, member_id) SELECT :tenant, :unit, unnest(:members::uuid[])")
            .bind("tenant", tenantId).bind("unit", unitId).bind("members", memberIds.toTypedArray()).await()
    }

    override suspend fun membersExist(tenantId: UUID, memberIds: Set<UUID>): Boolean =
        db.sql("SELECT count(*)::int AS n FROM member WHERE tenant_id = :tenant AND id = ANY(:ids)")
            .bind("tenant", tenantId).bind("ids", memberIds.toTypedArray()).map { r -> r.int("n") }.awaitOne() == memberIds.size

    override suspend fun institutions(tenantId: UUID): List<Institution> =
        db.sql(
            """SELECT i.*, ARRAY(SELECT m.member_id FROM institution_member m WHERE m.tenant_id = i.tenant_id AND m.institution_id = i.id) AS member_ids
               FROM institution i WHERE i.tenant_id = :tenant ORDER BY i.code""",
        ).bind("tenant", tenantId).map { r ->
            Institution(r.uuid("id"), r.text("code"), r.text("name"), InstitutionKind.valueOf(r.text("kind")), r.bool("active"), r.long("version"), r.uuids("member_ids"))
        }.flow().toList()

    override suspend fun insert(tenantId: UUID, institution: Institution) = db.sql(
        "INSERT INTO institution (id, tenant_id, code, name, kind, active) VALUES (:id, :tenant, :code, :name, :kind, :active)",
    ).bind("id", institution.id).bind("tenant", tenantId).bind("code", institution.code).bind("name", institution.name)
        .bind("kind", institution.kind.name).bind("active", institution.active).await()

    override suspend fun update(tenantId: UUID, institution: Institution): Boolean = db.sql(
        "UPDATE institution SET name = :name, kind = :kind, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version",
    ).bind("name", institution.name).bind("kind", institution.kind.name).bind("active", institution.active)
        .bind("tenant", tenantId).bind("id", institution.id).bind("version", institution.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun replaceInstitutionMembers(tenantId: UUID, institutionId: UUID, memberIds: Set<UUID>) {
        db.sql("DELETE FROM institution_member WHERE tenant_id = :tenant AND institution_id = :institution").bind("tenant", tenantId).bind("institution", institutionId).await()
        db.sql("INSERT INTO institution_member (tenant_id, institution_id, member_id) SELECT :tenant, :institution, unnest(:members::uuid[])")
            .bind("tenant", tenantId).bind("institution", institutionId).bind("members", memberIds.toTypedArray()).await()
    }

    override suspend fun membersOf(tenantId: UUID, institutionId: UUID): Set<UUID> =
        db.sql("SELECT member_id FROM institution_member WHERE tenant_id = :tenant AND institution_id = :institution")
            .bind("tenant", tenantId).bind("institution", institutionId).map { r -> r.uuid("member_id") }.flow().toList().toSet()

    override suspend fun institutionsOf(tenantId: UUID, memberId: UUID): Set<UUID> =
        db.sql("SELECT institution_id FROM institution_member WHERE tenant_id = :tenant AND member_id = :member")
            .bind("tenant", tenantId).bind("member", memberId).map { r -> r.uuid("institution_id") }.flow().toList().toSet()
}

data class CreateUnitRequest(val parentId: UUID? = null, val kind: UnitKind, val name: String)
data class UpdateUnitRequest(val name: String, val active: Boolean, val parentId: UUID? = null, val leaderId: UUID? = null, val version: Long)
data class UnitMembersRequest(val memberIds: Set<UUID>)
data class CreateInstitutionRequest(val code: String, val name: String, val kind: InstitutionKind)
data class UpdateInstitutionRequest(val name: String, val kind: InstitutionKind, val active: Boolean, val version: Long)

@RestController
@RequestMapping("/api/v1")
class OrganizationController(private val organization: OrganizationService) {
    @GetMapping("/org-units")
    suspend fun units(caller: Caller) = organization.units(caller)

    @PostMapping("/org-units") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createUnit(caller: Caller, @RequestBody body: CreateUnitRequest) = organization.createUnit(caller, body.parentId, body.kind, body.name)

    @PutMapping("/org-units/{id}")
    suspend fun updateUnit(caller: Caller, @PathVariable id: UUID, @RequestBody body: UpdateUnitRequest) = organization.updateUnit(caller, id, body.name, body.active, body.parentId, body.leaderId, body.version)

    @PutMapping("/org-units/{id}/members")
    suspend fun assignMembers(caller: Caller, @PathVariable id: UUID, @RequestBody body: UnitMembersRequest) = organization.assignMembers(caller, id, body.memberIds)

    @GetMapping("/institutions")
    suspend fun institutions(caller: Caller) = organization.institutions(caller)

    @GetMapping("/institutions/usable")
    suspend fun usableInstitutions(caller: Caller) = organization.usableInstitutions(caller)

    @PostMapping("/institutions") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createInstitution(caller: Caller, @RequestBody body: CreateInstitutionRequest) = organization.createInstitution(caller, body.code, body.name, body.kind)

    @PutMapping("/institutions/{id}")
    suspend fun updateInstitution(caller: Caller, @PathVariable id: UUID, @RequestBody body: UpdateInstitutionRequest) =
        organization.updateInstitution(caller, id, body.name, body.kind, body.active, body.version)

    /** Personas autorizadas a ver los datos comerciales de esa institución. */
    @PutMapping("/institutions/{id}/members")
    suspend fun assignInstitutionMembers(caller: Caller, @PathVariable id: UUID, @RequestBody body: UnitMembersRequest) = organization.assignInstitutionMembers(caller, id, body.memberIds)
}
