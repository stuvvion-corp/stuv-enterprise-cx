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

/** [from] incluido, [to] excluido. */
data class AuditFilter(val action: String? = null, val actor: String? = null, val entityType: String? = null, val from: Instant? = null, val to: Instant? = null) {
    fun normalized() = copy(
        action = action?.trim()?.takeIf { it.isNotEmpty() }, actor = actor?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
        entityType = entityType?.trim()?.takeIf { it.isNotEmpty() },
    )
}

interface AuditRepository {
    suspend fun append(entry: AuditEntry, at: Instant)
    suspend fun page(tenantId: UUID, filter: AuditFilter, before: Long?, limit: Int): List<AuditEvent>
}

class AuditRecorder(private val repository: AuditRepository, private val clock: Clock) : AuditTrail {
    override suspend fun record(entry: AuditEntry) = repository.append(entry, clock.instant())
}

class AuditService(private val repository: AuditRepository, private val gate: AccessGate, private val recorder: AuditTrail) {
    suspend fun page(caller: Caller, filter: AuditFilter, before: Long?, limit: Int): List<AuditEvent> =
        gate.allow(caller, Permission.AUDIT_READ) { repository.page(caller.tenantId, filter.normalized(), before, limit.coerceIn(1, 200)) }

    /** Exportar deja su propio rastro. Devuelve como mucho [EXPORT_LIMIT] eventos, los más recientes. */
    suspend fun export(caller: Caller, filter: AuditFilter): String = gate.allow(caller, Permission.AUDIT_READ) { actor ->
        val events = repository.page(caller.tenantId, filter.normalized(), null, EXPORT_LIMIT)
        recorder.record(
            AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "audit.exported", "audit", caller.tenantId.toString(), after = mapOf("rows" to events.size)),
        )
        auditCsv(events)
    }

    private companion object { const val EXPORT_LIMIT = 10_000 }
}

/** Las celdas que una hoja de cálculo tomaría por fórmula se neutralizan con un apóstrofo. */
internal fun auditCsv(events: List<AuditEvent>): String {
    fun cell(value: Any?): String {
        val text = value?.toString().orEmpty()
        val safe = if (text.isNotEmpty() && text[0] in "=+-@\t\r") "'$text" else text
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }
    val header = "seq,fecha,actor,accion,resultado,entidad,id,antes,despues,correlacion"
    val rows = events.map {
        listOf(it.seq, it.occurredAt, it.actorEmail, it.action, it.outcome, it.entityType, it.entityId, it.before, it.after, it.correlationId).joinToString(",", transform = ::cell)
    }
    return (listOf(header) + rows).joinToString("\r\n", postfix = "\r\n")
}
