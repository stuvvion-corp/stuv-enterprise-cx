package org.stuvvion.cx.locks.adapter

import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.application.LockFilter
import org.stuvvion.cx.locks.application.LockGuard
import org.stuvvion.cx.locks.application.LockRepository
import org.stuvvion.cx.locks.application.LockService
import org.stuvvion.cx.locks.application.LockTotals
import org.stuvvion.cx.locks.domain.LockAction
import org.stuvvion.cx.locks.domain.LockEvent
import org.stuvvion.cx.locks.domain.LockResource
import org.stuvvion.cx.locks.domain.LockStatus
import org.stuvvion.cx.locks.domain.ResourceLock
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller

@Repository
class R2dbcLockRepository(private val db: DatabaseClient, private val search: TenantSearch) : LockRepository {
    override suspend fun arrange(tenantId: UUID, resources: List<LockResource>) { for (r in resources) advisory("pg_advisory_xact_lock", tenantId, r) }
    override suspend fun arrangeChange(tenantId: UUID, resource: LockResource) = advisory("pg_advisory_xact_lock_shared", tenantId, resource)
    private suspend fun advisory(function: String, tenantId: UUID, r: LockResource) { db.sql("SELECT $function(hashtextextended(:key, 0))").bind("key", "lock:$tenantId:${r.type}:${r.id}").fetch().awaitRowsUpdated() }

    override suspend fun held(tenantId: UUID, resource: LockResource): ResourceLock? = db.sql("SELECT * FROM resource_lock WHERE tenant_id = :tenant AND type = :type AND resource_id = :id AND status = 'HELD'")
        .bind("tenant", tenantId).bind("type", resource.type).bind("id", resource.id).map { r -> r.toLock() }.awaitSingleOrNull()

    override suspend fun find(tenantId: UUID, id: UUID): ResourceLock? = db.sql("SELECT * FROM resource_lock WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toLock() }.awaitSingleOrNull()

    override suspend fun page(tenantId: UUID, filter: LockFilter, limit: Int): List<ResourceLock> = db.sql(
        """SELECT * FROM resource_lock WHERE tenant_id = :tenant AND (NOT :held OR (status = 'HELD' AND expires_at > now())) AND (:kind::text IS NULL OR kind = :kind) AND (:member::uuid IS NULL OR member_id = :member)
           ORDER BY acquired_at DESC, id LIMIT :limit""",
    ).bind("tenant", tenantId).bind("held", filter.held).bindOrNull("kind", filter.kind?.name).bindOrNull("member", filter.memberId).bind("limit", limit).map { r -> r.toLock() }.flow().toList()

    override suspend fun expired(tenantId: UUID, now: Instant): List<ResourceLock> =
        db.sql("SELECT * FROM resource_lock WHERE tenant_id = :tenant AND status = 'HELD' AND expires_at <= :now LIMIT 500").bind("tenant", tenantId).bind("now", now.utc()).map { r -> r.toLock() }.flow().toList()

    override suspend fun totals(tenantId: UUID, now: Instant, since: Instant): LockTotals {
        val held = db.sql("SELECT kind, count(*)::int AS n FROM resource_lock WHERE tenant_id = :tenant AND status = 'HELD' AND expires_at > :now GROUP BY kind").bind("tenant", tenantId).bind("now", now.utc())
            .map { r -> LockKind.valueOf(r.text("kind")) to r.int("n") }.flow().toList().toMap()
        return db.sql("SELECT (count(*) FILTER (WHERE status = 'EXPIRED'))::int AS expired, (count(*) FILTER (WHERE status = 'FORCED'))::int AS forced FROM resource_lock WHERE tenant_id = :tenant AND ended_at >= :since")
            .bind("tenant", tenantId).bind("since", since.utc()).map { r -> LockTotals(held, r.int("expired"), r.int("forced")) }.awaitOne()
    }

    override suspend fun insert(tenantId: UUID, lock: ResourceLock): Long = db.sql(
        """INSERT INTO resource_lock (id, tenant_id, kind, type, resource_id, label, service, process, member_id, requester, reason, acquired_at, expires_at)
           VALUES (:id, :tenant, :kind, :type, :resource, :label, :service, :process, :member, :requester, :reason, :acquired, :expires) RETURNING fence""",
    ).bind("id", lock.id).bind("tenant", tenantId).bind("kind", lock.kind.name).bind("type", lock.resource.type).bind("resource", lock.resource.id).bind("label", lock.label).bind("service", lock.service).bind("process", lock.process)
        .bindOrNull("member", lock.memberId).bind("requester", lock.requester).bind("reason", lock.reason).bind("acquired", lock.acquiredAt.utc()).bind("expires", lock.expiresAt.utc()).map { r -> r.long("fence") }.awaitOne()

    override suspend fun stillHeld(tenantId: UUID, id: UUID, fence: Long, now: Instant): Boolean =
        db.sql("SELECT id FROM resource_lock WHERE tenant_id = :tenant AND id = :id AND fence = :fence AND status = 'HELD' AND expires_at > :now FOR UPDATE")
            .bind("tenant", tenantId).bind("id", id).bind("fence", fence).bind("now", now.utc()).map { r -> r.uuid("id") }.awaitSingleOrNull() != null

    override suspend fun renew(tenantId: UUID, lock: ResourceLock): Boolean = db.sql("UPDATE resource_lock SET expires_at = :expires, renewals = :renewals WHERE tenant_id = :tenant AND id = :id AND fence = :fence AND status = 'HELD'")
        .bind("expires", lock.expiresAt.utc()).bind("renewals", lock.renewals).bind("tenant", tenantId).bind("id", lock.id).bind("fence", lock.fence).fetch().awaitRowsUpdated() == 1L

    override suspend fun end(tenantId: UUID, lock: ResourceLock): Boolean = db.sql("UPDATE resource_lock SET status = :status, ended_at = :at, ended_by = :by, end_reason = :reason WHERE tenant_id = :tenant AND id = :id AND fence = :fence AND status = 'HELD'")
        .bind("status", lock.status.name).bind("at", lock.endedAt!!.utc()).bindOrNull("by", lock.endedBy).bindOrNull("reason", lock.endReason).bind("tenant", tenantId).bind("id", lock.id).bind("fence", lock.fence).fetch().awaitRowsUpdated() == 1L

    override suspend fun append(tenantId: UUID, lockId: UUID, event: LockEvent) = db.sql("INSERT INTO lock_event (tenant_id, lock_id, action, at, by, detail) VALUES (:tenant, :lock, :action, :at, :by, :detail)")
        .bind("tenant", tenantId).bind("lock", lockId).bind("action", event.action.name).bind("at", event.at.utc()).bind("by", event.by).bindOrNull("detail", event.detail).await()

    override suspend fun history(tenantId: UUID, lockId: UUID): List<LockEvent> = db.sql("SELECT * FROM lock_event WHERE tenant_id = :tenant AND lock_id = :lock ORDER BY id")
        .bind("tenant", tenantId).bind("lock", lockId).map { r -> LockEvent(LockAction.valueOf(r.text("action")), r.instant("at"), r.text("by"), r.textOrNull("detail")) }.flow().toList()

    override suspend fun tenantsWithExpired(): List<UUID> = search.withWork("tenants_with_expired_locks()")

    private fun Readable.toLock() = ResourceLock(
        uuid("id"), LockKind.valueOf(text("kind")), LockResource(text("type"), text("resource_id")), text("label"), text("service"), text("process"), uuidOrNull("member_id"), text("requester"), text("reason"), long("fence"),
        instant("acquired_at"), instant("expires_at"), int("renewals"), LockStatus.valueOf(text("status")), instantOrNull("ended_at"), textOrNull("ended_by"), textOrNull("end_reason"),
    )
}

data class AcquireRequest(val resources: Set<LockResource>, val reason: String, val minutes: Int = 15)
/** [fence]: el número que recibió al tomarlo. Si el bloqueo cambió de manos, ya no coincide. */
data class RenewRequest(val fence: Long, val minutes: Int = 15)
data class ReleaseRequest(val fence: Long)
data class ForceRequest(val reason: String)

@RestController
@RequestMapping("/api/v1/locks")
class LockController(private val locks: LockService) {
    /** [held] false incluye los terminados. */
    @GetMapping suspend fun all(caller: Caller, @RequestParam kind: LockKind?, @RequestParam memberId: UUID?, @RequestParam(defaultValue = "true") held: Boolean, @RequestParam(defaultValue = "100") limit: Int) = locks.all(caller, LockFilter(kind, held, memberId), limit)
    @GetMapping("/totals") suspend fun totals(caller: Caller) = locks.totals(caller)
    @GetMapping("/state") suspend fun state(caller: Caller, @RequestParam type: String, @RequestParam id: String) = locks.state(caller, type, id)
    @GetMapping("/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = locks.detail(caller, id)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun acquire(caller: Caller, @RequestBody b: AcquireRequest) = locks.acquire(caller, b.resources, b.reason, b.minutes)
    @PostMapping("/{id}/renewal") suspend fun renew(caller: Caller, @PathVariable id: UUID, @RequestBody b: RenewRequest) = locks.renew(caller, id, b.fence, b.minutes)
    @PostMapping("/{id}/release") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun release(caller: Caller, @PathVariable id: UUID, @RequestBody b: ReleaseRequest) = locks.release(caller, id, b.fence)
    @PostMapping("/{id}/forced-release") suspend fun force(caller: Caller, @PathVariable id: UUID, @RequestBody b: ForceRequest) = locks.force(caller, id, b.reason)
}

@Component
@RunsIn(ProcessRole.JOBS)
class LockSweep(private val guard: LockGuard) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.locks.sweep-interval}")
    suspend fun sweep() {
        try { guard.sweep() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("lock sweep failed: {}", e.javaClass.name) }
    }
}
