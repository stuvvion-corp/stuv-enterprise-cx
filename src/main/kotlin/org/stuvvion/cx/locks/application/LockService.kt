package org.stuvvion.cx.locks.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.domain.LockAction
import org.stuvvion.cx.locks.domain.LockEvent
import org.stuvvion.cx.locks.domain.LockResource
import org.stuvvion.cx.locks.domain.LockStatus
import org.stuvvion.cx.locks.domain.ResourceLock
import org.stuvvion.cx.security.api.AlertSeverity
import org.stuvvion.cx.security.api.Alerts
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText

/** [holder] null = está libre. */
data class LockState(val mine: Boolean, val holder: String?, val reason: String?, val expiresAt: Instant?, val lock: ResourceLock?)
data class LockDetail(val lock: ResourceLock, val history: List<LockEvent>)

/** Lo que las personas hacen con los bloqueos. */
class LockService(
    private val guard: LockGuard, private val locks: LockRepository, targets: List<LockTarget>, private val gate: AccessGate, private val alerts: Alerts, private val audit: AuditTrail, private val clock: Clock,
) {
    private val targets = targets.associateBy { it.lockType }

    suspend fun all(caller: Caller, filter: LockFilter, limit: Int): List<ResourceLock> = gate.allow(caller, Permission.LOCKS_READ) { locks.page(caller.tenantId, filter, limit.coerceIn(1, 200)) }

    suspend fun totals(caller: Caller): LockTotals = gate.allow(caller, Permission.LOCKS_READ) { clock.instant().let { locks.totals(caller.tenantId, it, it - Duration.ofHours(24)) } }

    suspend fun detail(caller: Caller, id: UUID): LockDetail = gate.allow(caller, Permission.LOCKS_READ) { LockDetail(find(caller, id), locks.history(caller.tenantId, id)) }

    /** Para mostrar antes de editar. Lo ve quien puede cambiar el recurso. */
    suspend fun state(caller: Caller, type: String, id: String): LockState = anyone(caller) { actor ->
        val lock = locks.held(caller.tenantId, LockResource(type, target(type).lockable(caller, actor, id).id))?.takeIf { it.holds(clock.instant()) }
        LockState(lock?.memberId == actor.memberId, lock?.requester, lock?.reason, lock?.expiresAt, lock?.takeIf { it.memberId == actor.memberId })
    }

    /** Todos o ninguno, sin esperar: así dos personas no se bloquean entre sí. Lo que ya era suyo se renueva. */
    suspend fun acquire(caller: Caller, resources: Set<LockResource>, reason: String, minutes: Int): List<ResourceLock> = anyone(caller) { actor ->
        if (resources.isEmpty() || resources.size > ResourceLock.MAX_RESOURCES) throw InvalidInputException("Elige de 1 a ${ResourceLock.MAX_RESOURCES} recursos.")
        val why = requiredText(reason, "Motivo", 200)
        val length = ResourceLock.length(minutes)
        val labels = resources.associate { r -> target(r.type).lockable(caller, actor, r.id).let { LockResource(r.type, it.id) to it.label } }
        val sorted = labels.keys.sorted()
        locks.arrange(caller.tenantId, sorted)
        val now = clock.instant()
        sorted.map { resource ->
            val current = guard.free(caller.tenantId, resource, now)
            if (current != null && current.memberId != actor.memberId) throw guard.busy(current)
            if (current != null) return@map extend(caller, actor, current, minutes)
            val target = target(resource.type)
            val lock = guard.take(
                caller.tenantId, ResourceLock(UUID.randomUUID(), target.lockKind, resource, labels.getValue(resource).take(200), target.javaClass.packageName.removePrefix(ROOT).substringBefore('.'), "edición", actor.memberId, actor.displayName, why, 0, now, now + length),
            )
            record(caller, actor, "lock.acquired", lock)
            lock
        }
    }

    suspend fun renew(caller: Caller, id: UUID, fence: Long, minutes: Int): ResourceLock = anyone(caller) { actor -> extend(caller, actor, own(caller, actor, id, fence), minutes) }

    suspend fun release(caller: Caller, id: UUID, fence: Long) { anyone(caller) { actor ->
        val lock = own(caller, actor, id, fence)
        if (!guard.end(caller.tenantId, lock, LockStatus.RELEASED, actor.displayName, null)) throw lost()
        record(caller, actor, "lock.released", lock)
    } }

    /** Quita el bloqueo de otra persona. Lo que tuviera sin guardar se rechazará si alguien más lo cambió. */
    suspend fun force(caller: Caller, id: UUID, reason: String): ResourceLock = gate.allow(caller, Permission.LOCKS_MANAGE) { actor ->
        val why = requiredText(reason, "Motivo", 200)
        val lock = find(caller, id)
        locks.arrange(caller.tenantId, listOf(lock.resource))
        if (!guard.end(caller.tenantId, lock, LockStatus.FORCED, actor.displayName, why)) throw ConflictException("El bloqueo ya terminó.")
        record(caller, actor, "lock.forced", lock, why)
        alerts.raise(caller.tenantId, "lock.forced", lock.resource.id, AlertSeverity.INFO, "Se quitó un bloqueo a la fuerza", "${actor.displayName} quitó a ${lock.requester} un bloqueo de tipo «${lock.resource.type}»: $why")
        find(caller, id)
    }

    private suspend fun extend(caller: Caller, actor: Actor, lock: ResourceLock, minutes: Int): ResourceLock {
        val now = clock.instant()
        val renewed = lock.copy(expiresAt = maxOf(lock.renewedUntil(now, minutes), lock.expiresAt), renewals = lock.renewals + 1)
        if (!locks.renew(caller.tenantId, renewed)) throw lost()
        locks.append(caller.tenantId, lock.id, LockEvent(LockAction.RENEWED, now, actor.displayName, null))
        return renewed
    }

    private suspend fun own(caller: Caller, actor: Actor, id: UUID, fence: Long): ResourceLock {
        val lock = find(caller, id)
        if (lock.memberId != actor.memberId) throw NotFoundException("No existe ese bloqueo.")
        locks.arrange(caller.tenantId, listOf(lock.resource))
        if (!locks.stillHeld(caller.tenantId, id, fence, clock.instant())) throw lost()
        return lock
    }

    private suspend fun find(caller: Caller, id: UUID) = locks.find(caller.tenantId, id) ?: throw NotFoundException("No existe ese bloqueo.")
    private fun target(type: String) = targets[type] ?: throw InvalidInputException("Eso no se puede bloquear. Tipos: ${targets.keys.sorted().joinToString()}.")
    private fun lost() = ConflictException("Tu bloqueo ya terminó. Vuelve a cargar los datos antes de seguir.")

    /** Cada recurso decide después qué permiso hace falta. */
    private suspend fun <T> anyone(caller: Caller, action: suspend (Actor) -> T) = gate.allowAny(caller, EVERY, action)

    private suspend fun record(caller: Caller, actor: Actor, action: String, lock: ResourceLock, reason: String = lock.reason) = audit.record(
        AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, lock.resource.type, lock.resource.id, after = mapOf("lock" to lock.id, "holder" to lock.requester, "reason" to reason)),
    )

    private companion object {
        val EVERY = Permission.entries.toSet()
        const val ROOT = "org.stuvvion.cx."
    }
}
