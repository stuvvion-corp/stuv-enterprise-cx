package org.stuvvion.cx.backoffice.api

import java.util.UUID
import org.stuvvion.cx.operations.api.Priority

/** Caso que abre CX y no una persona. [kind]: CLAIM, REQUEST, QUESTION u OTHER. */
data class NewCase(val customerId: UUID, val operationId: UUID?, val kind: String, val title: String, val detail: String?, val priority: Priority, val queueId: UUID?, val runId: UUID?, val by: String, val correlationId: String)

/** Para otros contextos. Se llama dentro de la transacción del tenant. */
fun interface Cases {
    /** Devuelve el número del caso. */
    suspend fun open(tenantId: UUID, case: NewCase): Long
}
