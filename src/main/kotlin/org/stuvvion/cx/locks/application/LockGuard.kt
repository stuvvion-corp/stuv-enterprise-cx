package org.stuvvion.cx.locks.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.locks.api.Lease
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.domain.LockAction
import org.stuvvion.cx.locks.domain.LockEvent
import org.stuvvion.cx.locks.domain.LockResource
import org.stuvvion.cx.locks.domain.LockStatus
import org.stuvvion.cx.locks.domain.ResourceLock
import org.stuvvion.cx.security.api.AlertSeverity
import org.stuvvion.cx.security.api.Alerts
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException

data class LockFilter(val kind: LockKind? = null, val held: Boolean = true, val memberId: UUID? = null)
data class LockTotals(val held: Map<LockKind, Int>, val expired: Int, val forced: Int)

interface LockRepository {
    /** Pone en fila a quien toma o suelta estos recursos y a quien los está cambiando. En orden, para que dos peticiones no se esperen una a la otra. */
    suspend fun arrange(tenantId: UUID, resources: List<LockResource>)
    /** Quien solo cambia el recurso convive con otros que también lo cambian, pero no con quien lo toma. */
    suspend fun arrangeChange(tenantId: UUID, resource: LockResource)
    suspend fun held(tenantId: UUID, resource: LockResource): ResourceLock?
    suspend fun find(tenantId: UUID, id: UUID): ResourceLock?
    suspend fun page(tenantId: UUID, filter: LockFilter, limit: Int): List<ResourceLock>
    suspend fun expired(tenantId: UUID, now: Instant): List<ResourceLock>
    suspend fun totals(tenantId: UUID, now: Instant, since: Instant): LockTotals
    /** Devuelve el número de orden que le tocó. */
    suspend fun insert(tenantId: UUID, lock: ResourceLock): Long
    /** Bloquea la fila hasta el fin de la transacción. false si ya no es suyo. */
    suspend fun stillHeld(tenantId: UUID, id: UUID, fence: Long, now: Instant): Boolean
    /** false si ya terminó. */
    suspend fun renew(tenantId: UUID, lock: ResourceLock): Boolean
    suspend fun end(tenantId: UUID, lock: ResourceLock): Boolean
    suspend fun append(tenantId: UUID, lockId: UUID, event: LockEvent)
    suspend fun history(tenantId: UUID, lockId: UUID): List<LockEvent>
    /** Recorre todos los espacios. */
    suspend fun tenantsWithExpired(): List<UUID>
}

class LockGuard(private val locks: LockRepository, private val alerts: Alerts, private val tx: TenantTransaction, private val clock: Clock) : Locks {
    override suspend fun requireFree(caller: Caller, actor: Actor, type: String, id: Any) {
        val resource = LockResource(type, id.toString())
        locks.arrangeChange(caller.tenantId, resource)
        locks.held(caller.tenantId, resource)?.takeIf { it.holds(clock.instant()) && it.memberId != actor.memberId }?.let { throw busy(it) }
    }

    override suspend fun <T : Any> exclusively(tenantId: UUID, process: String, reason: String, length: Duration, action: suspend (Lease) -> T): T? {
        val lock = tx.inTenant(tenantId) {
            val resource = LockResource("process", process)
            locks.arrange(tenantId, listOf(resource))
            val now = clock.instant()
            if (free(tenantId, resource, now) != null) null
            else take(tenantId, ResourceLock(UUID.randomUUID(), LockKind.DISTRIBUTED, resource, process, process.substringBefore('.'), process, null, SYSTEM, reason, 0, now, now + length))
        } ?: return null
        val lease = object : Lease {
            override suspend fun check() { if (!locks.stillHeld(tenantId, lock.id, lock.fence, clock.instant())) throw ConflictException("El proceso «$process» perdió su turno.") }
        }
        try { return action(lease) } finally {
            // Si se detiene el servidor a mitad, se suelta igual para no hacer esperar al siguiente.
            withContext(NonCancellable) { tx.inTenant(tenantId) { end(tenantId, lock, LockStatus.RELEASED, SYSTEM, null) } }
        }
    }

    /** null = está libre. Cierra antes el que haya caducado. */
    internal suspend fun free(tenantId: UUID, resource: LockResource, now: Instant): ResourceLock? {
        val current = locks.held(tenantId, resource) ?: return null
        if (current.holds(now)) return current
        expire(tenantId, current)
        return null
    }

    internal suspend fun take(tenantId: UUID, lock: ResourceLock): ResourceLock {
        val taken = lock.copy(fence = locks.insert(tenantId, lock))
        locks.append(tenantId, lock.id, LockEvent(LockAction.ACQUIRED, lock.acquiredAt, lock.requester, lock.reason))
        return taken
    }

    internal suspend fun end(tenantId: UUID, lock: ResourceLock, status: LockStatus, by: String, reason: String?): Boolean {
        val now = clock.instant()
        if (!locks.end(tenantId, lock.copy(status = status, endedAt = now, endedBy = by, endReason = reason))) return false
        locks.append(tenantId, lock.id, LockEvent(LockAction.valueOf(status.name), now, by, reason))
        return true
    }

    private suspend fun expire(tenantId: UUID, lock: ResourceLock) {
        if (!end(tenantId, lock, LockStatus.EXPIRED, SYSTEM, null)) return
        // Una persona que cierra la aplicación es lo normal; un proceso que no llegó a terminar, no.
        if (lock.kind == LockKind.DISTRIBUTED) alerts.raise(tenantId, "lock.process_lost", lock.process, AlertSeverity.WARNING, "Un proceso interno no terminó", "«${lock.process}» dejó su bloqueo sin liberar. Otro servidor lo retomará en su próxima vuelta.")
    }

    /** Cierra lo caducado en todos los espacios. */
    suspend fun sweep() {
        for (tenantId in locks.tenantsWithExpired()) tx.inTenant(tenantId) {
            val expired = locks.expired(tenantId, clock.instant())
            locks.arrange(tenantId, expired.map { it.resource }.sorted())
            expired.forEach { expire(tenantId, it) }
        }
    }

    internal fun busy(lock: ResourceLock) = ConflictException("${lock.requester} lo está usando: ${lock.reason}. Queda libre como máximo en ${Duration.between(clock.instant(), lock.expiresAt).toMinutes() + 1} min.")

    companion object { const val SYSTEM = "sistema" }
}
