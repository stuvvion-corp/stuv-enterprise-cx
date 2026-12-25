package org.stuvvion.cx.backoffice.application

import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.backoffice.domain.BankOperation
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

/** Auditoría de lo que deciden las personas y eventos para los demás módulos. */
class BackofficeJournal(private val audit: AuditTrail, private val events: EventPublisher) {
    suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    /** [facts] son los datos sobre los que un flujo puede decidir (ver Triggers en workflow). [detail] va al historial del cliente. */
    suspend fun publish(tenantId: UUID, type: String, entityId: UUID, institutionId: UUID?, customerId: UUID?, by: String, correlationId: String, detail: String, facts: Map<String, Any?>) =
        events.publish(DomainEvent(tenantId, type, entityId, by, correlationId, facts + mapOf("institutionId" to institutionId, "customerId" to customerId, "detail" to detail)))

    suspend fun publish(tenantId: UUID, type: String, operation: BankOperation, by: String, correlationId: String, detail: String, facts: Map<String, Any?> = emptyMap()) = publish(
        tenantId, type, operation.id, operation.institutionId, operation.customerId, by, correlationId, "${operation.reference}: $detail",
        mapOf("reference" to operation.reference, "product" to operation.product, "amount" to operation.amount?.toPlainString()) + facts,
    )
}
