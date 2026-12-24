package org.stuvvion.cx.banking.application

import java.util.UUID
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PortalPeople
import org.stuvvion.cx.identity.api.PortalPerson
import org.stuvvion.cx.identity.api.PortalRole
import org.stuvvion.cx.organization.api.AssignedCampaign
import org.stuvvion.cx.organization.api.AssignedCampaigns
import org.stuvvion.cx.organization.api.InstitutionAccess
import org.stuvvion.cx.organization.api.InstitutionRef
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException

data class PortalUser(val person: PortalPerson, val institutions: List<InstitutionRef>)
data class PortalOverview(val institutions: List<InstitutionRef>, val campaigns: List<AssignedCampaign>)

/**
 * Lo que una institución ve de sí misma. Sus archivos y registros los sirve el contexto de ingesta con el mismo alcance;
 * aquí están sus campañas y las personas que autoriza. Nadie ve ni nombra a otra institución.
 */
class PortalService(private val access: InstitutionAccess, private val people: PortalPeople, private val campaigns: List<AssignedCampaigns>, private val gate: AccessGate) {
    suspend fun overview(caller: Caller): PortalOverview = gate.allow(caller, Permission.BANK_PORTAL) { actor ->
        val institutions = access.usable(caller, actor)
        val ids = institutions.map { it.id }.toSet()
        PortalOverview(institutions, campaigns.flatMap { it.assignedTo(caller.tenantId, ids) }.sortedWith(compareBy({ !it.active }, { it.name.lowercase() })))
    }

    suspend fun roles(caller: Caller): List<PortalRole> = gate.allow(caller, Permission.BANK_USERS) { actor -> people.portalRoles(caller, actor) }

    suspend fun users(caller: Caller): List<PortalUser> = gate.allow(caller, Permission.BANK_USERS) { actor ->
        val visible = access.usable(caller, actor).associateBy { it.id }
        val members = access.membersByInstitution(caller.tenantId).filterValues { ids -> ids.any { it in visible } }
        people.portalPeople(caller.tenantId, members.keys).map { p -> PortalUser(p, members.getValue(p.id).mapNotNull(visible::get)) }
    }

    /** La persona entra con su cuenta STUVVION, con ese correo verificado. */
    suspend fun invite(caller: Caller, email: String, displayName: String, roleIds: Set<UUID>, institutionIds: Set<UUID>): PortalUser = gate.allow(caller, Permission.BANK_USERS) { actor ->
        val chosen = access.usable(caller, actor).filter { it.id in institutionIds }
        if (chosen.isEmpty() || chosen.size != institutionIds.size) throw InvalidInputException("Elige a qué instituciones tuyas tendrá acceso.")
        val person = people.invitePortalPerson(caller, actor, email, displayName, roleIds)
        access.authorize(caller, actor, person.id, institutionIds)
        PortalUser(person, chosen)
    }

    suspend fun setAccess(caller: Caller, id: UUID, enabled: Boolean, version: Long): PortalUser = gate.allow(caller, Permission.BANK_USERS) { actor ->
        val institutions = managed(caller, actor, id)
        PortalUser(people.setPortalAccess(caller, actor, id, enabled, version), institutions)
    }

    private suspend fun managed(caller: Caller, actor: Actor, id: UUID): List<InstitutionRef> {
        val visible = access.usable(caller, actor).associateBy { it.id }
        val theirs = access.membersByInstitution(caller.tenantId)[id].orEmpty()
        if (theirs.none { it in visible }) throw NotFoundException("No existe esa persona.")
        if (!visible.keys.containsAll(theirs)) throw ForbiddenOperationException("Su acceso no depende solo de tu institución. Pídelo al equipo que administra el espacio.")
        return theirs.map(visible::getValue)
    }
}
