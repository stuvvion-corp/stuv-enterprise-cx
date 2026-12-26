package org.stuvvion.cx.audit.api

import java.util.UUID

enum class AuditOutcome { SUCCESS, DENIED }

/** Un hecho auditado. [before] y [after] guardan solo lo que cambió, sin secretos. */
data class AuditEntry(
    val tenantId: UUID, val actorId: UUID, val actorEmail: String, val correlationId: String,
    val action: String, val entityType: String, val entityId: String,
    val before: Map<String, Any?>? = null, val after: Map<String, Any?>? = null, val outcome: AuditOutcome = AuditOutcome.SUCCESS,
)

/** Se escribe en la misma transacción que el cambio: o quedan los dos, o ninguno. */
interface AuditTrail {
    suspend fun record(entry: AuditEntry)
}

data class Denials(val tenantId: UUID, val actorId: UUID, val actorEmail: String, val times: Int)

/** Para vigilar todos los espacios. Fuera de una transacción de tenant. */
interface AuditSignals {
    /** Personas con [threshold] rechazos o más desde [since]. */
    suspend fun frequentDenials(since: java.time.Instant, threshold: Int): List<Denials>
}
