package org.stuvvion.cx.revenue.application

import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

/** Quién figura en lo que CX anota solo. */
const val SYSTEM = "sistema"

/** Auditoría de lo que deciden las personas y eventos para los demás módulos. */
class RevenueJournal(private val audit: AuditTrail, private val events: EventPublisher) {
    suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    /** Lo que CX termina solo de algo que pidió una persona. */
    suspend fun recordSystem(tenantId: UUID, memberId: UUID, email: String, correlationId: String, action: String, type: String, id: UUID, after: Map<String, Any?>) =
        audit.record(AuditEntry(tenantId, memberId, email, correlationId, action, type, id.toString(), null, after))

    /** [facts] son los datos sobre los que un flujo puede decidir (ver Triggers en workflow). */
    suspend fun publish(tenantId: UUID, type: String, entityId: UUID, institutionId: UUID?, customerId: UUID?, by: String, correlationId: String, facts: Map<String, Any?>) =
        events.publish(DomainEvent(tenantId, type, entityId, by, correlationId, facts + mapOf("institutionId" to institutionId, "customerId" to customerId)))
}
