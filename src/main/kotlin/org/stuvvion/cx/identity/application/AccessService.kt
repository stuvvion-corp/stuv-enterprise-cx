package org.stuvvion.cx.identity.application

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditOutcome
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.Module
import org.stuvvion.cx.configuration.api.ModulePolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Invitee
import org.stuvvion.cx.identity.api.Membership
import org.stuvvion.cx.identity.api.Memberships
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.Standing
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.Role
import org.stuvvion.cx.shared.application.Profile
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException

fun Member.toActor() = Actor(id, email, displayName, permissions)

fun Actor.entry(caller: Caller, action: String, type: String, id: Any, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null, outcome: AuditOutcome = AuditOutcome.SUCCESS) =
    AuditEntry(caller.tenantId, memberId, email, caller.correlationId, action, type, id.toString(), before, after, outcome)

/** Lee a la persona en cada petición: suspenderla o quitarle un rol surte efecto de inmediato, aunque su token siga vigente. */
class AccessService(
    private val members: MemberRepository, private val roles: RoleRepository, private val modules: ModulePolicy, private val audit: AuditTrail,
    private val tx: TenantTransaction, private val clock: Clock,
) : AccessGate, Memberships, Directory {

    override suspend fun pendingInvitation(tenantId: UUID, memberId: UUID) =
        members.find(tenantId, memberId)?.takeIf { it.status == MemberStatus.INVITED }?.let { Invitee(it.email, it.displayName) }

    override suspend fun othersWith(tenantId: UUID, permission: Permission, except: UUID) = members.othersWith(tenantId, permission, except)

    override suspend fun permissionsOf(tenantId: UUID, memberId: UUID) = members.find(tenantId, memberId)?.takeIf { it.status != MemberStatus.SUSPENDED }?.permissions

    override suspend fun peopleWith(tenantId: UUID, permission: Permission) = members.peopleWith(tenantId, permission)

    override suspend fun present(tenantId: UUID) = members.present(tenantId)

    override suspend fun canLead(tenantId: UUID, memberId: UUID) = permissionsOf(tenantId, memberId) != null

    override suspend fun <T> allow(caller: Caller, permission: Permission, action: suspend (Actor) -> T): T = allowAny(caller, setOf(permission), action)

    override suspend fun <T> allowAny(caller: Caller, permissions: Set<Permission>, action: suspend (Actor) -> T): T {
        var actor: Actor? = null
        try {
            return tx.inTenant(caller.tenantId) {
                val current = standing(caller).actor ?: throw ForbiddenOperationException("No tienes acceso activo a este espacio.")
                actor = current
                if (permissions.none { it in current.permissions }) throw ForbiddenOperationException("Te falta el permiso «${permissions.first().description}».")
                action(current)
            }
        } catch (e: ForbiddenOperationException) {
            // La transacción ya se deshizo: el rechazo se registra en otra.
            actor?.let { tx.inTenant(caller.tenantId) { audit.record(it.entry(caller, "access.denied", "permission", permissions.first().code, outcome = AuditOutcome.DENIED)) } }
            throw e
        }
    }

    override suspend fun standing(caller: Caller): Standing {
        val member = members.findBySubject(caller.tenantId, caller.subject) ?: return Standing(Membership.NONE)
        return if (member.status == MemberStatus.ACTIVE) Standing(Membership.ACTIVE, enabled(member.toActor())) else Standing(Membership.SUSPENDED)
    }

    /** Los permisos de un módulo apagado no valen para nadie. */
    private suspend fun enabled(actor: Actor): Actor {
        val off = modules.disabledModules().mapNotNull(Module::of)
        return if (off.isEmpty()) actor else actor.copy(permissions = actor.permissions.filterNot { p -> off.any { it.covers(p.code) } }.toSet())
    }

    override suspend fun isInvited(tenantId: UUID, email: String) = members.findByEmail(tenantId, email)?.status == MemberStatus.INVITED

    override suspend fun enrollFirstAdministrator(caller: Caller, profile: Profile): Actor {
        val now = clock.instant()
        val role = Role(UUID.randomUUID(), "Administrador", "Acceso completo al espacio", true, emptySet(), 1)
        val member = Member(UUID.randomUUID(), profile.email.trim().lowercase(), profile.displayName, caller.subject, MemberStatus.ACTIVE, now, now, 1, listOf(role))
        roles.insert(caller.tenantId, role)
        members.insert(caller.tenantId, member)
        members.replaceRoles(caller.tenantId, member.id, setOf(role.id))
        return member.toActor()
    }
}
