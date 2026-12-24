package org.stuvvion.cx.growth.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

/** Deja el rastro de cada cambio comercial: auditoría, recorrido visible y, si interesa a otros módulos, un evento. */
class GrowthJournal(private val audit: AuditTrail, private val history: HistoryRepository, private val events: EventPublisher, private val clock: Clock) {
    suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>?, after: Map<String, Any?>?, text: String) {
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))
        history.append(caller.tenantId, id, text, clock.instant(), actor.email)
    }

    /** Lo que ocurre sin una persona del espacio detrás. No va a la auditoría, que registra a personas; queda en el recorrido, firmado por [by]. */
    suspend fun note(tenantId: UUID, id: UUID, by: String, text: String) = history.append(tenantId, id, text, clock.instant(), by)

    suspend fun announceLead(tenantId: UUID, type: String, id: UUID, by: String, correlationId: String) = events.publish(DomainEvent(tenantId, type, id, by, correlationId, emptyMap()))

    suspend fun publish(caller: Caller, actor: Actor, type: String, id: UUID, customerId: UUID, detail: String) =
        events.publish(DomainEvent(caller.tenantId, type, id, actor.email, caller.correlationId, mapOf("customerId" to customerId, "detail" to detail)))

    suspend fun of(caller: Caller, id: UUID) = history.of(caller.tenantId, id)
}
