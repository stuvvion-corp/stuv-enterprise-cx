package org.stuvvion.cx.identity.application

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.MemberPolicy
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.INVITATION_EVENT
import org.stuvvion.cx.identity.api.Membership
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.identity.api.PortalPeople
import org.stuvvion.cx.identity.api.PortalPerson
import org.stuvvion.cx.identity.api.PortalRole
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.Role
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.shared.application.ProfileDirectory
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class BulkProblem(val line: Int, val message: String)
data class BulkInvitation(val invited: Int, val problems: List<BulkProblem>, val dryRun: Boolean)

class MemberService(
    private val members: MemberRepository, private val roles: RoleRepository, private val security: AccessSecurityRepository, private val policy: MemberPolicy, private val profiles: ProfileDirectory, private val changes: AccessChangeDesk,
    private val locks: Locks, private val gate: AccessGate, private val audit: AuditTrail, private val events: EventPublisher, private val tx: TenantTransaction, private val clock: Clock,
) : PortalPeople, LockTarget {
    suspend fun page(caller: Caller, filter: MemberFilter, after: String?, limit: Int): List<Member> = gate.allow(caller, Permission.MEMBERS_READ) {
        members.page(caller.tenantId, filter.copy(search = filter.search?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }), after, limit.coerceIn(1, 200))
    }

    /** El nombre con el que se la ve en CX; el de su cuenta STUVVION no cambia. */
    suspend fun rename(caller: Caller, id: UUID, displayName: String, version: Long): Member = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor ->
        locks.requireFree(caller, actor, lockType, id)
        val before = manageable(caller, actor, id)
        val after = save(caller, before.copy(displayName = requiredText(displayName, "Nombre"), version = version))
        audit.record(actor.entry(caller, "member.renamed", "member", id, mapOf("displayName" to before.displayName), mapOf("displayName" to after.displayName)))
        after
    }

    /** Deja preparados los roles. La persona se activa sola al entrar con ese correo verificado: no espera a otro administrador. */
    suspend fun invite(caller: Caller, email: String, displayName: String, roleIds: Set<UUID>): Member = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor -> add(caller, actor, email, displayName, grantable(caller, actor, roleIds)) }

    private suspend fun add(caller: Caller, actor: Actor, email: String, displayName: String, granted: List<Role>): Member {
        val (address, name) = checkInvitee(caller, email, displayName)
        val member = Member(UUID.randomUUID(), address, name, null, MemberStatus.INVITED, clock.instant(), null, 1, granted)
        members.insert(caller.tenantId, member)
        members.replaceRoles(caller.tenantId, member.id, granted.map { it.id }.toSet())
        audit.record(actor.entry(caller, "member.invited", "member", member.id, after = snapshot(member)))
        announce(caller, actor, member.id)
        return member
    }

    /**
     * Una persona por línea: correo;nombre;roles, con los roles por su nombre y separados por |. Lo que está mal se explica línea a línea y no impide lo demás.
     * Con [dryRun] solo comprueba.
     */
    suspend fun inviteMany(caller: Caller, text: String, dryRun: Boolean): BulkInvitation = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor ->
        val lines = text.removePrefix("\uFEFF").lines().withIndex().filter { it.value.isNotBlank() && !it.value.trimStart().startsWith("correo", ignoreCase = true) }
        if (lines.isEmpty()) throw InvalidInputException("El archivo no tiene personas.")
        if (lines.size > 500) throw InvalidInputException("Invita como máximo a 500 personas a la vez.")
        val byName = roles.all(caller.tenantId).associateBy { it.name.lowercase() }
        val seen = mutableSetOf<String>()
        val problems = mutableListOf<BulkProblem>()
        var invited = 0
        for ((index, line) in lines) try {
            val cells = line.split(';').map { it.trim().trim('"').trim() }
            if (cells.size < 3) throw InvalidInputException("Escribe correo;nombre;roles.")
            val ids = cells[2].split('|').map { it.trim() }.filter { it.isNotEmpty() }.map { byName[it.lowercase()]?.id ?: throw InvalidInputException("No existe el rol «${it.take(60)}».") }.toSet()
            val granted = grantable(caller, actor, ids)
            if (!seen.add(cells[0].lowercase())) throw InvalidInputException("El correo está repetido en el archivo.")
            if (dryRun) checkInvitee(caller, cells[0], cells[1]) else add(caller, actor, cells[0], cells[1], granted)
            invited++
        } catch (e: CxException) {
            problems += BulkProblem(index + 1, e.message!!)
        }
        BulkInvitation(invited, problems, dryRun)
    }

    private suspend fun checkInvitee(caller: Caller, email: String, displayName: String): Pair<String, String> {
        val address = email.trim().lowercase()
        if (address.length > 254 || !EMAIL.matches(address)) throw InvalidInputException("El correo no es válido.")
        requireAllowedDomain(address)
        val name = requiredText(displayName, "Nombre")
        if (members.findByEmail(caller.tenantId, address) != null) throw ConflictException("Ya existe una persona con ese correo.")
        return address to name
    }

    /** Vuelve a avisar a quien todavía no ha entrado. */
    suspend fun resendInvitation(caller: Caller, id: UUID): Member = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor ->
        val member = manageable(caller, actor, id)
        if (member.status != MemberStatus.INVITED) throw ConflictException("Esa persona no tiene una invitación pendiente.")
        announce(caller, actor, id)
        audit.record(actor.entry(caller, "member.invitation_resent", "member", id))
        member
    }

    private suspend fun announce(caller: Caller, actor: Actor, id: UUID) =
        events.publish(DomainEvent(caller.tenantId, INVITATION_EVENT, id, actor.email, caller.correlationId, emptyMap()))

    suspend fun changeRoles(caller: Caller, id: UUID, roleIds: Set<UUID>, version: Long): Submitted<Member> = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor ->
        if (!changes.required()) return@allow Submitted(applyRoles(caller, actor, id, roleIds, version), false)
        val before = manageable(caller, actor, id)
        if (before.version != version) throw staleVersion()
        val granted = grantable(caller, actor, roleIds)
        changes.propose(caller, actor, AccessChangeKind.MEMBER_ROLES, id, before.displayName, before.roles.map { it.name }, granted.map { it.name }, AccessContent(roleIds = roleIds), version)
        Submitted(before, true)
    }

    /** Dentro de una transacción ya autorizada. */
    internal suspend fun applyRoles(caller: Caller, actor: Actor, id: UUID, roleIds: Set<UUID>, version: Long): Member {
        locks.requireFree(caller, actor, lockType, id)
        members.lockAdministration(caller.tenantId)
        val before = manageable(caller, actor, id)
        val granted = grantable(caller, actor, roleIds)
        val after = save(caller, before.copy(roles = granted, version = version))
        members.replaceRoles(caller.tenantId, id, roleIds)
        requireAdministrator(caller)
        audit.record(actor.entry(caller, "member.roles_changed", "member", id, snapshot(before), snapshot(after)))
        return after
    }

    /** Quitar un acceso no espera a que nadie suelte un bloqueo. */
    suspend fun suspendAccess(caller: Caller, id: UUID, version: Long): Member = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor -> suspendAccess(caller, actor, id, version) }

    private suspend fun suspendAccess(caller: Caller, actor: Actor, id: UUID, version: Long): Member {
        members.lockAdministration(caller.tenantId)
        val before = manageable(caller, actor, id)
        if (id == actor.memberId) throw ConflictException("No puedes suspender tu propio acceso.")
        if (before.status == MemberStatus.SUSPENDED) throw ConflictException("El acceso ya está suspendido.")
        val after = save(caller, before.copy(status = MemberStatus.SUSPENDED, version = version))
        requireAdministrator(caller)
        audit.record(actor.entry(caller, "member.suspended", "member", id, snapshot(before), snapshot(after)))
        return after
    }

    suspend fun reactivate(caller: Caller, id: UUID, version: Long): Member = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor -> reactivate(caller, actor, id, version) }

    private suspend fun reactivate(caller: Caller, actor: Actor, id: UUID, version: Long): Member {
        locks.requireFree(caller, actor, lockType, id)
        val before = manageable(caller, actor, id)
        if (before.status != MemberStatus.SUSPENDED) throw ConflictException("El acceso no está suspendido.")
        requireAllowedDomain(before.email)
        // Quien nunca llegó a entrar vuelve a quedar invitado.
        val after = save(caller, before.copy(status = if (before.subject == null) MemberStatus.INVITED else MemberStatus.ACTIVE, version = version))
        audit.record(actor.entry(caller, "member.reactivated", "member", id, snapshot(before), snapshot(after)))
        return after
    }

    // ---- portal bancario ----
    override suspend fun portalRoles(caller: Caller, actor: Actor) = roles.all(caller.tenantId).filter { it.portal && actor.permissions.containsAll(it.permissions) }.map { r -> PortalRole(r.id, r.name, r.permissions.map { it.code }.sorted()) }

    override suspend fun portalPeople(tenantId: UUID, ids: Set<UUID>) = ids.mapNotNull { members.find(tenantId, it) }.filter { it.portal }.sortedBy { it.email }.map { it.toPortal() }

    override suspend fun invitePortalPerson(caller: Caller, actor: Actor, email: String, displayName: String, roleIds: Set<UUID>): PortalPerson {
        val granted = grantable(caller, actor, roleIds)
        if (granted.any { !it.portal }) throw ForbiddenOperationException("Desde el portal solo se conceden roles del portal bancario.")
        return add(caller, actor, email, displayName, granted).toPortal()
    }

    override suspend fun setPortalAccess(caller: Caller, actor: Actor, id: UUID, enabled: Boolean, version: Long): PortalPerson {
        if (members.find(caller.tenantId, id)?.portal != true) throw NotFoundException("No existe esa persona.")
        return (if (enabled) reactivate(caller, actor, id, version) else suspendAccess(caller, actor, id, version)).toPortal()
    }

    private val Role.portal get() = Permission.BANK_PORTAL in permissions && permissions.all { it.portal }
    private val Member.portal get() = Permission.BANK_PORTAL in permissions && permissions.all { it.portal }
    private fun Member.toPortal() = PortalPerson(id, email, displayName, Membership.valueOf(status.name), roles.map { PersonRef(it.id, it.name) }, version)

    /** La invitada demuestra con Management que el correo es suyo. Las políticas se vuelven a comprobar: pudieron cambiar desde la invitación. */
    suspend fun activate(caller: Caller): Member {
        val profile = profiles.profileOf(caller)
        if (!profile.emailVerified) throw ForbiddenOperationException("Verifica tu correo en tu cuenta STUVVION antes de entrar.")
        val email = profile.email.trim().lowercase()
        return tx.inTenant(caller.tenantId) {
            val invited = members.findByEmail(caller.tenantId, email)?.takeIf { it.joinable }
                ?: throw ForbiddenOperationException("No hay una invitación pendiente para tu correo.")
            requireAllowedDomain(email)
            val after = save(caller, invited.copy(status = MemberStatus.ACTIVE, subject = caller.subject, activatedAt = invited.activatedAt ?: clock.instant(), companySubject = false))
            audit.record(after.toActor().entry(caller, if (invited.status == MemberStatus.INVITED) "member.activated" else "member.account_linked", "member", after.id, snapshot(invited), snapshot(after)))
            after
        }
    }

    /** Quien entra con el proveedor de su empresa, que ya respondió por su correo. Dentro de la transacción del tenant. */
    suspend fun joinWithCompany(caller: Caller, invited: Member): Member {
        requireAllowedDomain(invited.email)
        val after = save(caller, invited.copy(status = MemberStatus.ACTIVE, subject = UUID.randomUUID(), activatedAt = clock.instant(), companySubject = true))
        audit.record(after.toActor().entry(caller, "member.activated", "member", after.id, snapshot(invited), snapshot(after)))
        return after
    }

    /** Quien perdió su teléfono y sus códigos de recuperación. Quien lo pide debe comprobar antes que es ella. */
    suspend fun resetSecondStep(caller: Caller, id: UUID) = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor ->
        manageable(caller, actor, id)
        if (id == actor.memberId) throw ConflictException("Desactiva el tuyo desde tu propia cuenta.")
        if (!security.secondStepActive(caller.tenantId, id)) throw ConflictException("Esa persona no tiene activa la verificación en dos pasos.")
        security.removeSecondStep(caller.tenantId, id)
        audit.record(actor.entry(caller, "second_step.reset", "member", id))
    }

    /** Olvida quién es la persona para el proveedor de su empresa y cierra las sesiones abiertas con él. La próxima vez se vuelve a reconocer por su correo. */
    suspend fun unlinkCompany(caller: Caller, id: UUID) = gate.allow(caller, Permission.MEMBERS_MANAGE) { actor ->
        manageable(caller, actor, id)
        security.unlink(caller.tenantId, id)
        security.revokeSessions(caller.tenantId, id, clock.instant())
        audit.record(actor.entry(caller, "member.company_unlinked", "member", id))
    }

    override val lockKind get() = LockKind.USER
    override val lockType get() = "member"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.MEMBERS_MANAGE)
        return manageable(caller, actor, lockId(id)).let { Lockable(it.id.toString(), it.displayName) }
    }

    private suspend fun save(caller: Caller, member: Member): Member {
        if (!members.update(caller.tenantId, member)) throw staleVersion()
        return member.copy(version = member.version + 1)
    }

    private suspend fun requireAllowedDomain(email: String) {
        val allowed = policy.allowedEmailDomains()
        if (allowed.isNotEmpty() && email.substringAfterLast('@') !in allowed) throw InvalidInputException("El dominio del correo no está permitido por la configuración del espacio.")
    }

    /** Nadie administra a quien puede más que él. */
    private suspend fun manageable(caller: Caller, actor: Actor, id: UUID): Member {
        val member = members.find(caller.tenantId, id)?.takeIf { !it.machine } ?: throw NotFoundException("No existe esa persona.")
        if (!actor.permissions.containsAll(member.permissions)) throw ForbiddenOperationException("Esa persona tiene permisos que tú no tienes.")
        return member
    }

    /** Nadie concede permisos que no tiene. */
    internal suspend fun grantable(caller: Caller, actor: Actor, ids: Set<UUID>): List<Role> {
        if (ids.isEmpty()) throw InvalidInputException("Elige al menos un rol.")
        val chosen = roles.all(caller.tenantId).filter { it.id in ids }
        if (chosen.size != ids.size) throw InvalidInputException("Alguno de los roles no existe.")
        // El rol Administrador recibirá también los permisos futuros: solo lo concede otro administrador.
        val administrator = chosen.any { it.system } && members.find(caller.tenantId, actor.memberId)?.administrator != true
        if (administrator || !actor.permissions.containsAll(chosen.flatMap { it.permissions })) throw ForbiddenOperationException("No puedes conceder permisos que tú no tienes.")
        return chosen
    }

    private suspend fun requireAdministrator(caller: Caller) {
        if (members.activeAdministrators(caller.tenantId) == 0) throw ConflictException("El espacio debe conservar al menos una persona administradora activa.")
    }

    private fun snapshot(m: Member) = mapOf("email" to m.email, "status" to m.status.name, "roles" to m.roles.map { it.name }.sorted())

    private companion object { val EMAIL = Regex("[^\\s@]+@[a-z0-9]([a-z0-9.-]*[a-z0-9])?\\.[a-z]{2,}") }
}
