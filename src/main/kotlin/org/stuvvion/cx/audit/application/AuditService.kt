package org.stuvvion.cx.audit.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditOutcome
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.Caller

data class AuditEvent(
    val seq: Long, val occurredAt: Instant, val actorId: UUID, val actorEmail: String, val action: String, val outcome: AuditOutcome,
    val entityType: String, val entityId: String, val before: Any?, val after: Any?, val correlationId: String,
)

interface AuditRepository {
    suspend fun append(entry: AuditEntry, at: Instant)
    suspend fun page(tenantId: UUID, before: Long?, action: String?, limit: Int): List<AuditEvent>
}

class AuditRecorder(private val repository: AuditRepository, private val clock: Clock) : AuditTrail {
    override suspend fun record(entry: AuditEntry) = repository.append(entry, clock.instant())
}

class AuditService(private val repository: AuditRepository, private val gate: AccessGate) {
    suspend fun page(caller: Caller, before: Long?, action: String?, limit: Int): List<AuditEvent> =
        gate.allow(caller, Permission.AUDIT_READ) { repository.page(caller.tenantId, before, action?.takeIf { it.isNotBlank() }, limit.coerceIn(1, 200)) }
}
