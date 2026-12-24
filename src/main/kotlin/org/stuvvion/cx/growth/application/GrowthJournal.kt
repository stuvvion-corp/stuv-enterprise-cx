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

    /** [facts] son los datos sobre los que un flujo puede decidir (ver Triggers en workflow). */
    suspend fun publish(caller: Caller, actor: Actor, type: String, id: UUID, institutionId: UUID?, customerId: UUID?, detail: String, facts: Map<String, Any?> = emptyMap()) =
        events.publish(DomainEvent(caller.tenantId, type, id, actor.email, caller.correlationId, facts + mapOf("institutionId" to institutionId, "customerId" to customerId, "detail" to detail)))

    suspend fun of(caller: Caller, id: UUID) = history.of(caller.tenantId, id)
}
