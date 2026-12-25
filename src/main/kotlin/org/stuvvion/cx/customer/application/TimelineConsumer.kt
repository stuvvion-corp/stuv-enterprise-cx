package org.stuvvion.cx.customer.application

import java.util.UUID
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer

/** Lleva al historial del cliente lo que ocurre en otros módulos. */
class TimelineConsumer(private val customers: CustomerRepository) : EventConsumer {
    override val name = "customer.timeline"
    override val types = TITLES.keys

    override suspend fun handle(event: DomainEvent) {
        val customerId = UUID.fromString(event.payload["customerId"] as? String ?: return) // una tarea puede no ser de ningún cliente
        val detail = event.payload["detail"] as? String
        customers.append(event.tenantId, customerId, event.type, TITLES.getValue(event.type) + if (detail == null) "" else ": $detail", event.occurredAt!!, event.actorEmail)
    }

    private companion object {
        val TITLES = mapOf(
            "LeadConverted" to "Llegó como lead", "OpportunityOpened" to "Se abrió una oportunidad", "OpportunityWon" to "Oportunidad ganada",
            "OpportunityLost" to "Oportunidad perdida", "SaleRegistered" to "Venta registrada", "SaleCancelled" to "Venta anulada", "ActivityCompleted" to "Actividad realizada",
            "InteractionClosed" to "Contacto", "ConversationClosed" to "Conversación", "OperationStatusChanged" to "Operación del banco", "DeliveryScheduled" to "Entrega", "DeliveryFailed" to "Entrega",
            "DeliveryCompleted" to "Entrega", "CaseOpened" to "Se abrió un caso", "CaseResolved" to "Se resolvió un caso", "CaseReopened" to "Se reabrió un caso", "WorkItemCompleted" to "Tarea realizada", "WorkflowNote" to "Nota", "DocumentAttached" to "Se guardó un documento",
        )
    }
}
