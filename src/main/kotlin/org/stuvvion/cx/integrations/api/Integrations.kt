package org.stuvvion.cx.integrations.api

import java.util.UUID

/** Otros sistemas a los que CX envía datos. Se llaman dentro de la transacción del tenant. */
interface Integrations {
    /** Las activas, por id, que sirven para [institutionId]. */
    suspend fun usable(tenantId: UUID, institutionId: UUID?): Map<UUID, String>
    /** Deja el envío en cola. false si la integración ya no está activa. */
    suspend fun send(tenantId: UUID, id: UUID, type: String, entityId: UUID, data: Map<String, Any?>): Boolean
}
