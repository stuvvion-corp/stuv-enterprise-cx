package org.stuvvion.cx.identity.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditOutcome
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.Module
import org.stuvvion.cx.configuration.api.ModulePolicy
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.configuration.api.SecondStepPolicy
import org.stuvvion.cx.configuration.api.SecondStepRequirement
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Invitee
import org.stuvvion.cx.identity.api.Membership
import org.stuvvion.cx.identity.api.Memberships
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.SecondStepNeed
import org.stuvvion.cx.identity.api.Standing
import org.stuvvion.cx.identity.domain.AccessRule
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.Role
import org.stuvvion.cx.shared.application.Profile
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.SecondStepRequiredException
import org.stuvvion.cx.shared.domain.SessionEndedException

fun Member.toActor() = Actor(id, email, displayName, permissions)

fun Actor.entry(caller: Caller, action: String, type: String, id: Any, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null, outcome: AuditOutcome = AuditOutcome.SUCCESS) =
    AuditEntry(caller.tenantId, memberId, email, caller.correlationId, action, type, id.toString(), before, after, outcome)

/** Una persona activa en su sesión. [secondStepAt]: cuándo pasó el segundo paso, si todavía vale. [blocked]: permisos que ahora no puede usar y por qué; [stale]: los que solo esperan un segundo paso más reciente. */
class Access(val member: Member, val need: SecondStepNeed, val secondStep: Boolean, val secondStepAt: Instant?, val validUntil: Instant?, val companyCode: String?, val blocked: Map<Permission, String>, val stale: Set<Permission>)

/** Lee a la persona en cada petición: suspenderla, quitarle un rol o cambiar una regla de acceso surte efecto de inmediato, aunque su token siga vigente. */
class AccessService(
    private val members: MemberRepository, private val roles: RoleRepository, private val security: AccessSecurityRepository, private val policy: SecondStepPolicy, private val region: RegionalPolicy, private val modules: ModulePolicy,
    private val audit: AuditTrail, private val tx: TenantTransaction, private val clock: Clock,
) : AccessGate, Memberships, Directory {

    override suspend fun pendingInvitation(tenantId: UUID, memberId: UUID) =
        members.find(tenantId, memberId)?.takeIf { it.status == MemberStatus.INVITED }?.let { Invitee(it.email, it.displayName) }

    override suspend fun othersWith(tenantId: UUID, permission: Permission, except: UUID) = members.othersWith(tenantId, permission, except)

    override suspend fun permissionsOf(tenantId: UUID, memberId: UUID) = members.find(tenantId, memberId)?.takeIf { it.status != MemberStatus.SUSPENDED }?.permissions

    override suspend fun peopleWith(tenantId: UUID, permission: Permission) = members.peopleWith(tenantId, permission)

    override suspend fun present(tenantId: UUID) = members.present(tenantId)

    override suspend fun canLead(tenantId: UUID, memberId: UUID) = permissionsOf(tenantId, memberId) != null

    override suspend fun secondStepActive(tenantId: UUID, memberId: UUID) = security.secondStepActive(tenantId, memberId)

    override suspend fun <T> allow(caller: Caller, permission: Permission, action: suspend (Actor) -> T): T = allowAny(caller, setOf(permission), action)

    override suspend fun <T> allowAny(caller: Caller, permissions: Set<Permission>, action: suspend (Actor) -> T): T {
        var actor: Actor? = null
        try {
            return tx.inTenant(caller.tenantId) {
                val access = access(caller) ?: throw ForbiddenOperationException("No tienes acceso activo a este espacio.")
                actor = access.member.toActor()
                requireCompany(access)
                if (access.need != SecondStepNeed.NONE) throw SecondStepRequiredException(access.need == SecondStepNeed.VERIFY)
                val usable = (access.member.permissions - access.blocked.keys - access.stale).enabled()
                if (permissions.none { it in usable }) {
                    if (permissions.any { it in access.stale }) throw SecondStepRequiredException(access.secondStep)
                    permissions.firstNotNullOfOrNull { access.blocked[it] }?.let { throw ForbiddenOperationException("Una regla de acceso lo impide. $it") }
                    throw ForbiddenOperationException("Te falta el permiso «${permissions.first().description}».")
                }
                action(access.member.toActor().copy(permissions = usable))
            }
        } catch (e: ForbiddenOperationException) {
            // La transacción ya se deshizo: el rechazo se registra en otra.
            actor?.let { tx.inTenant(caller.tenantId) { audit.record(it.entry(caller, "access.denied", "permission", permissions.first().code, outcome = AuditOutcome.DENIED)) } }
            throw e
        }
    }

    /** Para lo que la persona hace con su propia sesión, incluido pasar el segundo paso. No comprueba permisos ni ese paso. */
    suspend fun <T> own(caller: Caller, action: suspend (Access) -> T): T = tx.inTenant(caller.tenantId) {
        val access = access(caller) ?: throw ForbiddenOperationException("No tienes acceso activo a este espacio.")
        requireCompany(access)
        action(access)
    }

    /** Los permisos de un módulo apagado no valen para nadie. */
    private suspend fun Set<Permission>.enabled(): Set<Permission> {
        val off = modules.disabledModules().mapNotNull(Module::of)
        return if (off.isEmpty()) this else filterNot { p -> off.any { it.covers(p.code) } }.toSet()
    }

    private fun requireCompany(access: Access) {
        if (access.companyCode != null) throw ForbiddenOperationException("Tu empresa pide entrar con su propio inicio de sesión.")
    }

    /** null = no es una persona activa. Los procesos internos no tienen sesión y no pasan por el segundo paso ni por las reglas. */
    private suspend fun access(caller: Caller): Access? {
        val session = caller.session
        val member = members.findBySubject(caller.tenantId, caller.subject)
        // Su sujeto pudo cambiar al vincular su cuenta STUVVION: al renovar recibe el nuevo.
        if (member == null && session?.company != null) throw SessionEndedException()
        if (member?.status != MemberStatus.ACTIVE) return null
        if (session == null) return Access(member, SecondStepNeed.NONE, false, null, null, null, emptyMap(), emptySet())

        val now = clock.instant()
        val facts = security.facts(caller.tenantId, member.id, session.key, session.company)
        if (session.company != null && facts.companySession?.takeIf { it.memberId == member.id }?.alive(now) != true) throw SessionEndedException()
        val required = policy.secondStep()
        // El proveedor de la empresa ya pidió un segundo paso y el espacio confía en él: cuenta como uno hecho al entrar.
        val trusted = facts.companySession?.takeIf { it.strong && facts.provider?.plan?.trustSecondStep == true }?.createdAt
        val provenAt = listOfNotNull(facts.provenAt, trusted).maxOrNull()?.takeIf { it + Duration.ofHours(required.hours.toLong()) > now }
        // Una clave de API no puede escribir un código ni entrar con la empresa. Sí le valen las reglas; y lo que exige un segundo paso reciente, no lo puede hacer.
        val demanded = !member.machine && (facts.secondStep || required.scope == SecondStepRequirement.Scope.ALL || (required.scope == SecondStepRequirement.Scope.PRIVILEGED && member.permissions.any { it.privileged }))
        val need = when { !demanded || provenAt != null -> SecondStepNeed.NONE; facts.secondStep -> SecondStepNeed.VERIFY; else -> SecondStepNeed.ENROLL }

        val provider = facts.provider?.takeIf { it.plan.required && session.company == null && !member.machine && !caller.owner && it.plan.covers(member.email) }
        val rules = facts.rules.filter { it.covers(member) }
        val (blocked, stale) = if (rules.isEmpty()) emptyMap<Permission, String>() to emptySet() else restrictions(caller, member, rules, provenAt, now)
        if (member.machine) return Access(member, SecondStepNeed.NONE, false, null, null, null, blocked + stale.associateWith { "Pide verificación en dos pasos, y una clave de API no puede hacerla." }, emptySet())
        return Access(member, need, facts.secondStep, provenAt, provenAt?.plus(Duration.ofHours(required.hours.toLong())), provider?.code, blocked, stale)
    }

    private suspend fun restrictions(caller: Caller, member: Member, rules: List<AccessRule>, provenAt: Instant?, now: Instant): Pair<Map<Permission, String>, Set<Permission>> {
        val at = now.atZone(ZoneId.of(region.timezone()))
        val blocked = mutableMapOf<Permission, String>()
        val stale = mutableSetOf<Permission>()
        for (rule in rules) {
            // La propietaria de la organización siempre puede corregir las reglas: si no, una mala dejaría el espacio sin salida.
            val covered = rule.plan.permissions.mapNotNull(Permission::of).filter { it in member.permissions && !(caller.owner && it in RESCUE) }
            rule.obstacle(caller.session?.address, caller.session?.company != null, at)?.let { reason -> covered.forEach { blocked.putIfAbsent(it, reason) } }
            val minutes = rule.plan.secondStepMinutes ?: continue
            if (provenAt == null || provenAt + Duration.ofMinutes(minutes.toLong()) <= now) stale += covered
        }
        return blocked to (stale - blocked.keys)
    }

    /** true = con [rule] guardada, quien la escribe conservaría el permiso para corregirla ahora mismo. */
    suspend fun survives(caller: Caller, rule: AccessRule): Boolean {
        val access = access(caller) ?: return false
        if (!rule.active || !rule.covers(access.member)) return true
        val (blocked, stale) = restrictions(caller, access.member, listOf(rule), access.secondStepAt, clock.instant())
        return Permission.SECURITY_MANAGE !in blocked && (Permission.SECURITY_MANAGE !in stale || access.secondStep)
    }

    override suspend fun standing(caller: Caller): Standing {
        val access = access(caller) ?: return Standing(if (members.findBySubject(caller.tenantId, caller.subject) == null) Membership.NONE else Membership.SUSPENDED)
        // Los que solo esperan un segundo paso más reciente se muestran: la persona puede usarlos.
        return Standing(Membership.ACTIVE, access.member.toActor().copy(permissions = (access.member.permissions - access.blocked.keys).enabled()), access.need, access.companyCode)
    }

    /** También quien ya entra con su empresa y todavía no vinculó su cuenta STUVVION. */
    override suspend fun isInvited(tenantId: UUID, email: String) = members.findByEmail(tenantId, email)?.joinable == true

    override suspend fun enrollFirstAdministrator(caller: Caller, profile: Profile): Actor {
        val now = clock.instant()
        val role = Role(UUID.randomUUID(), "Administrador", "Acceso completo al espacio", true, emptySet(), 1)
        val member = Member(UUID.randomUUID(), profile.email.trim().lowercase(), profile.displayName, caller.subject, MemberStatus.ACTIVE, now, now, 1, listOf(role))
        roles.insert(caller.tenantId, role)
        members.insert(caller.tenantId, member)
        members.replaceRoles(caller.tenantId, member.id, setOf(role.id))
        return member.toActor()
    }

    private companion object { val RESCUE = setOf(Permission.SECURITY_READ, Permission.SECURITY_MANAGE) }
}
