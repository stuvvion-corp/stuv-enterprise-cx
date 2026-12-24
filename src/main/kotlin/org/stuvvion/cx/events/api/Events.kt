package org.stuvvion.cx.events.api

import java.time.Instant
import java.util.UUID

/** Hecho de negocio ya ocurrido. [payload] lleva lo mínimo que un consumidor necesita, sin documentos ni datos de contacto. */
data class DomainEvent(
    val tenantId: UUID, val type: String, val entityId: UUID, val actorEmail: String, val correlationId: String, val payload: Map<String, Any?>,
    val id: UUID = UUID.randomUUID(), val causationId: UUID? = null, val schemaVersion: Int = 1, val occurredAt: Instant? = null,
)

/** Se llama dentro de la transacción del cambio: o quedan los dos, o ninguno. */
interface EventPublisher {
    suspend fun publish(event: DomainEvent)
}

/** Recibe cada evento al menos una vez; la bandeja de entrada evita aplicarlo dos veces. Corre dentro de la transacción del tenant. */
interface EventConsumer {
    val name: String
    val types: Set<String>
    suspend fun handle(event: DomainEvent)
}
