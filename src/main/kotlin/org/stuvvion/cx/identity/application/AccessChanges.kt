package org.stuvvion.cx.identity.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText

enum class AccessChangeKind { MEMBER_ROLES, ROLE }
enum class AccessChangeStatus { PENDING, APPROVED, REJECTED, WITHDRAWN }

/** [before] y [after]: nombres para leerlos; [content] es lo que se aplicará. */
data class AccessChange(
    val id: UUID, val kind: AccessChangeKind, val targetId: UUID, val targetName: String, val before: List<String>, val after: List<String>, val content: AccessContent, val baseVersion: Long,
    val status: AccessChangeStatus, val requestedBy: UUID, val requestedEmail: String, val requestedAt: Instant, val decidedEmail: String? = null, val decidedAt: Instant? = null, val note: String? = null,
)

/** [roleIds] para una persona; [name], [description] y [permissions] para un rol. */
data class AccessContent(val roleIds: Set<UUID> = emptySet(), val name: String = "", val description: String = "", val permissions: Set<String> = emptySet())

/** [pending] = espera a otra persona; [value] sigue como estaba. */
data class Submitted<T>(val value: T, val pending: Boolean)

interface AccessChangeRepository {
    suspend fun recent(tenantId: UUID, limit: Int): List<AccessChange>
    suspend fun find(tenantId: UUID, id: UUID): AccessChange?
    /** false si ya había uno pendiente para lo mismo. */
    suspend fun insert(tenantId: UUID, change: AccessChange): Boolean
    /** false si ya se resolvió. */
    suspend fun decide(tenantId: UUID, change: AccessChange): Boolean
}

/** Deja propuesto un cambio de acceso cuando el espacio exige una segunda persona. */
class AccessChangeDesk(
    private val changes: AccessChangeRepository, private val policy: ApprovalPolicy, private val directory: Directory, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun required() = policy.secondPersonRequired()

    suspend fun propose(caller: Caller, actor: Actor, kind: AccessChangeKind, targetId: UUID, name: String, before: List<String>, after: List<String>, content: AccessContent, version: Long) {
        val permission = if (kind == AccessChangeKind.ROLE) Permission.ROLES_MANAGE else Permission.MEMBERS_MANAGE
        if (directory.othersWith(caller.tenantId, permission, actor.memberId) == 0) throw ConflictException("Hace falta otra persona activa que pueda aprobar este cambio.")
        val change = AccessChange(UUID.randomUUID(), kind, targetId, name, before.sorted(), after.sorted(), content, version, AccessChangeStatus.PENDING, actor.memberId, actor.email, clock.instant())
        if (!changes.insert(caller.tenantId, change)) throw ConflictException("Ya hay un cambio de acceso pendiente para «$name».")
        audit.record(actor.entry(caller, "access.change_requested", kind.name.lowercase(), targetId, mapOf("value" to change.before), mapOf("value" to change.after)))
    }
}

/** Decisiones. Al aprobar se comprueba todo otra vez, con los permisos de quien aprueba: nadie concede lo que no tiene. */
class AccessChangeService(
    private val changes: AccessChangeRepository, private val members: MemberService, private val roles: RoleService, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun recent(caller: Caller): List<AccessChange> = gate.allowAny(caller, DECIDERS) { changes.recent(caller.tenantId, 100) }

    suspend fun approve(caller: Caller, id: UUID): AccessChange = deciding(caller, id) { actor, change ->
        if (change.requestedBy == actor.memberId) throw ForbiddenOperationException("No puedes aprobar tu propio cambio.")
        when (change.kind) {
            AccessChangeKind.MEMBER_ROLES -> members.applyRoles(caller, actor, change.targetId, change.content.roleIds, change.baseVersion)
            AccessChangeKind.ROLE -> change.content.let { roles.apply(caller, actor, change.targetId, it.name, it.description, it.permissions, change.baseVersion) }
        }
        AccessChangeStatus.APPROVED to null
    }

    suspend fun reject(caller: Caller, id: UUID, note: String): AccessChange = deciding(caller, id) { actor, change ->
        if (change.requestedBy == actor.memberId) throw ForbiddenOperationException("Tu propio cambio se retira, no se rechaza.")
        AccessChangeStatus.REJECTED to requiredText(note, "Motivo", 300)
    }

    suspend fun withdraw(caller: Caller, id: UUID): AccessChange = deciding(caller, id) { actor, change ->
        if (change.requestedBy != actor.memberId) throw ForbiddenOperationException("Solo quien propuso el cambio puede retirarlo.")
        AccessChangeStatus.WITHDRAWN to null
    }

    private suspend fun deciding(caller: Caller, id: UUID, decide: suspend (Actor, AccessChange) -> Pair<AccessChangeStatus, String?>): AccessChange = gate.allowAny(caller, DECIDERS) { actor ->
        val change = changes.find(caller.tenantId, id) ?: throw NotFoundException("No existe esa solicitud.")
        if ((if (change.kind == AccessChangeKind.ROLE) Permission.ROLES_MANAGE else Permission.MEMBERS_MANAGE) !in actor.permissions) throw ForbiddenOperationException("Te falta permiso para decidir este cambio.")
        if (change.status != AccessChangeStatus.PENDING) throw ConflictException("La solicitud ya se resolvió.")
        val (status, note) = decide(actor, change)
        val decided = change.copy(status = status, decidedEmail = actor.email, decidedAt = clock.instant(), note = note)
        if (!changes.decide(caller.tenantId, decided)) throw ConflictException("La solicitud ya se resolvió.")
        audit.record(actor.entry(caller, "access.change_${status.name.lowercase()}", change.kind.name.lowercase(), change.targetId, after = mapOf("requestedBy" to change.requestedEmail, "note" to note)))
        decided
    }

    private companion object { val DECIDERS = setOf(Permission.MEMBERS_MANAGE, Permission.ROLES_MANAGE) }
}
