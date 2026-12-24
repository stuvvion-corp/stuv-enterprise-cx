package org.stuvvion.cx.organization.application

import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.InstitutionAccess
import org.stuvvion.cx.organization.api.InstitutionRef
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.organization.domain.Institution
import org.stuvvion.cx.organization.domain.InstitutionKind
import org.stuvvion.cx.organization.domain.OrgUnit
import org.stuvvion.cx.organization.domain.UnitKind
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

interface OrganizationRepository {
    suspend fun units(tenantId: UUID): List<OrgUnit>
    /** Pone en fila los cambios de jerarquía del tenant. */
    suspend fun lockStructure(tenantId: UUID)
    suspend fun insert(tenantId: UUID, unit: OrgUnit)
    suspend fun update(tenantId: UUID, unit: OrgUnit): Boolean
    suspend fun replaceMembers(tenantId: UUID, unitId: UUID, memberIds: Set<UUID>)
    suspend fun membersExist(tenantId: UUID, memberIds: Set<UUID>): Boolean
    suspend fun institutions(tenantId: UUID): List<Institution>
    suspend fun insert(tenantId: UUID, institution: Institution)
    suspend fun update(tenantId: UUID, institution: Institution): Boolean
    suspend fun replaceInstitutionMembers(tenantId: UUID, institutionId: UUID, memberIds: Set<UUID>)
    suspend fun institutionsOf(tenantId: UUID, memberId: UUID): Set<UUID>
    suspend fun membersOf(tenantId: UUID, institutionId: UUID): Set<UUID>
}

/** Las unidades e instituciones no se borran: se desactivan, para que su historia siga teniendo sentido. */
class OrganizationService(private val repository: OrganizationRepository, private val directory: Directory, private val gate: AccessGate, private val audit: AuditTrail) : Institutions, InstitutionAccess {
    suspend fun units(caller: Caller) = gate.allow(caller, Permission.ORGANIZATION_READ) { repository.units(caller.tenantId) }

    suspend fun createUnit(caller: Caller, parentId: UUID?, kind: UnitKind, name: String): OrgUnit = gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
        val units = repository.units(caller.tenantId)
        if (parentId != null) {
            val parent = units.find { it.id == parentId && it.active } ?: throw InvalidInputException("La unidad superior no existe o está inactiva.")
            if (!parent.canContain(kind)) throw InvalidInputException("Ese tipo de unidad no puede ir dentro de la unidad elegida.")
        }
        val unit = OrgUnit(UUID.randomUUID(), parentId, kind, requiredText(name, "Nombre"), true, 1, emptyList())
        requireFreeName(units, unit)
        repository.insert(caller.tenantId, unit)
        record(caller, actor, "org_unit.created", "org_unit", unit.id, after = snapshot(unit))
        unit
    }

    /** [parentId] y [leaderId] describen cómo queda la unidad: null la sube al primer nivel o la deja sin responsable. */
    suspend fun updateUnit(caller: Caller, id: UUID, name: String, active: Boolean, parentId: UUID?, leaderId: UUID?, version: Long): OrgUnit =
        gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
            repository.lockStructure(caller.tenantId)
            val units = repository.units(caller.tenantId)
            val before = units.find { it.id == id } ?: throw NotFoundException("No existe esa unidad.")
            val after = before.copy(name = requiredText(name, "Nombre"), active = active, parentId = parentId, leaderId = leaderId, version = version)
            if (parentId != null) {
                val parent = units.find { it.id == parentId } ?: throw InvalidInputException("La unidad superior no existe.")
                if (!parent.canContain(before.kind)) throw InvalidInputException("Ese tipo de unidad no puede ir dentro de la unidad elegida.")
                if (active && !parent.active) throw ConflictException("Activa primero la unidad superior.")
            }
            if (leaderId != null && leaderId != before.leaderId && !directory.canLead(caller.tenantId, leaderId)) throw InvalidInputException("La persona responsable no existe o está suspendida.")
            requireFreeName(units, after)
            if (!active && units.any { it.parentId == id && it.active }) throw ConflictException("Desactiva primero las unidades que dependen de ella.")
            if (!repository.update(caller.tenantId, after)) throw staleVersion()
            record(caller, actor, "org_unit.updated", "org_unit", id, snapshot(before), snapshot(after))
            after.copy(version = version + 1)
        }

    suspend fun assignMembers(caller: Caller, id: UUID, memberIds: Set<UUID>): OrgUnit = gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
        val unit = repository.units(caller.tenantId).find { it.id == id && it.active } ?: throw NotFoundException("No existe esa unidad activa.")
        if (!repository.membersExist(caller.tenantId, memberIds)) throw InvalidInputException("Alguna de las personas no existe.")
        repository.replaceMembers(caller.tenantId, id, memberIds)
        record(caller, actor, "org_unit.members_changed", "org_unit", id, mapOf("memberIds" to unit.memberIds), mapOf("memberIds" to memberIds.toList()))
        unit.copy(memberIds = memberIds.toList())
    }

    suspend fun institutions(caller: Caller) = gate.allow(caller, Permission.ORGANIZATION_READ) { repository.institutions(caller.tenantId) }

    /** Las instituciones activas cuyos datos puede tratar quien llama, para elegirlas en clientes y campañas. */
    suspend fun usableInstitutions(caller: Caller) = gate.allowAny(caller, INSTITUTION_USERS) { actor -> usable(caller, actor) }

    override suspend fun usable(caller: Caller, actor: Actor): List<InstitutionRef> {
        val scope = scope(caller, actor)
        return repository.institutions(caller.tenantId).filter { it.active && scope.sees(it.id) }.map { InstitutionRef(it.id, it.name) }
    }

    override suspend fun membersByInstitution(tenantId: UUID): Map<UUID, Set<UUID>> =
        repository.institutions(tenantId).flatMap { i -> i.memberIds.map { it to i.id } }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    override suspend fun authorize(caller: Caller, actor: Actor, memberId: UUID, institutionIds: Set<UUID>) {
        for (id in institutionIds) {
            requireUsable(caller, actor, id)
            val institution = repository.institutions(caller.tenantId).first { it.id == id }
            repository.replaceInstitutionMembers(caller.tenantId, id, institution.memberIds.toSet() + memberId)
            record(caller, actor, "institution.members_changed", "institution", id, mapOf("memberIds" to institution.memberIds), mapOf("memberIds" to institution.memberIds + memberId))
        }
    }

    suspend fun createInstitution(caller: Caller, code: String, name: String, kind: InstitutionKind): Institution = gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
        val normalized = code.trim().uppercase()
        if (!CODE.matches(normalized)) throw InvalidInputException("El código admite de 2 a 30 letras, números, guion o guion bajo.")
        if (repository.institutions(caller.tenantId).any { it.code == normalized }) throw ConflictException("Ya existe una institución con ese código.")
        // Quien no ve todas las instituciones queda autorizado en la que crea; si no, nadie de su nivel podría gestionarla.
        val members = if (Permission.INSTITUTIONS_ALL in actor.permissions) emptyList() else listOf(actor.memberId)
        val institution = Institution(UUID.randomUUID(), normalized, requiredText(name, "Nombre"), kind, true, 1, members)
        repository.insert(caller.tenantId, institution)
        repository.replaceInstitutionMembers(caller.tenantId, institution.id, members.toSet())
        record(caller, actor, "institution.created", "institution", institution.id, after = snapshot(institution))
        institution
    }

    /** El código no cambia: es la referencia estable para archivos y contratos. */
    suspend fun updateInstitution(caller: Caller, id: UUID, name: String, kind: InstitutionKind, active: Boolean, version: Long): Institution =
        gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
            val before = repository.institutions(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa institución.")
            val after = before.copy(name = requiredText(name, "Nombre"), kind = kind, active = active, version = version)
            if (!repository.update(caller.tenantId, after)) throw staleVersion()
            record(caller, actor, "institution.updated", "institution", id, snapshot(before), snapshot(after))
            after.copy(version = version + 1)
        }

    /** Autorizar a alguien le abre los datos de esa institución: solo puede hacerlo quien ya los ve. */
    suspend fun assignInstitutionMembers(caller: Caller, id: UUID, memberIds: Set<UUID>): Institution = gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
        val institution = repository.institutions(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa institución.")
        if (!scope(caller, actor).sees(id)) throw ForbiddenOperationException("No puedes dar acceso a una institución que tú no ves.")
        if (!repository.membersExist(caller.tenantId, memberIds)) throw InvalidInputException("Alguna de las personas no existe.")
        repository.replaceInstitutionMembers(caller.tenantId, id, memberIds)
        record(caller, actor, "institution.members_changed", "institution", id, mapOf("memberIds" to institution.memberIds), mapOf("memberIds" to memberIds.toList()))
        institution.copy(memberIds = memberIds.toList())
    }

    override suspend fun scope(caller: Caller, actor: Actor) = scopeOf(caller.tenantId, actor.memberId, actor.permissions)

    override suspend fun requireUsable(caller: Caller, actor: Actor, institutionId: UUID?) {
        if (institutionId == null) return
        val usable = scope(caller, actor).sees(institutionId) && repository.institutions(caller.tenantId).any { it.id == institutionId && it.active }
        if (!usable) throw InvalidInputException("La institución no existe, está inactiva o no tienes acceso a ella.")
    }

    override suspend fun requireAssignable(tenantId: UUID, memberId: UUID, institutionId: UUID?) {
        val permissions = directory.permissionsOf(tenantId, memberId) ?: throw InvalidInputException("La persona responsable no existe o está suspendida.")
        if (Permission.GROWTH_READ !in permissions || !scopeOf(tenantId, memberId, permissions).sees(institutionId)) {
            throw InvalidInputException("La persona responsable no tiene acceso a estos datos.")
        }
    }

    override suspend fun sees(tenantId: UUID, memberId: UUID, institutionId: UUID?) = directory.permissionsOf(tenantId, memberId)?.let { scopeOf(tenantId, memberId, it).sees(institutionId) } ?: false

    override suspend fun seenBy(tenantId: UUID, institutionId: UUID?): Set<UUID> {
        val present = directory.present(tenantId)
        if (institutionId == null) return present
        val everywhere = directory.peopleWith(tenantId, Permission.INSTITUTIONS_ALL).map { it.id }.toSet()
        return present intersect (repository.membersOf(tenantId, institutionId) + everywhere)
    }

    private suspend fun scopeOf(tenantId: UUID, memberId: UUID, permissions: Set<Permission>) =
        if (Permission.INSTITUTIONS_ALL in permissions) InstitutionScope(true, emptySet()) else InstitutionScope(false, repository.institutionsOf(tenantId, memberId))

    private fun requireFreeName(units: List<OrgUnit>, unit: OrgUnit) {
        if (units.any { it.id != unit.id && it.parentId == unit.parentId && it.name.equals(unit.name, ignoreCase = true) }) throw ConflictException("Ya existe una unidad con ese nombre en el mismo nivel.")
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    private fun snapshot(u: OrgUnit) = mapOf("kind" to u.kind.name, "name" to u.name, "active" to u.active, "parentId" to u.parentId, "leaderId" to u.leaderId)
    private fun snapshot(i: Institution) = mapOf("code" to i.code, "name" to i.name, "kind" to i.kind.name, "active" to i.active)

    private companion object {
        val CODE = Regex("[A-Z0-9_-]{2,30}")
        val INSTITUTION_USERS = setOf(
            Permission.CUSTOMERS_READ, Permission.INGESTION_READ, Permission.INGESTION_OPERATE, Permission.INGESTION_TEMPLATES, Permission.INGESTION_APPROVE, Permission.INGESTION_CHANNELS, Permission.BANK_PORTAL,
        )
    }
}
