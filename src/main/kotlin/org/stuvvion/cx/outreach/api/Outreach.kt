package org.stuvvion.cx.outreach.api

import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Purpose

/** A quién. Con [customerId] la dirección sale de su ficha; sin él, quien llama la da y responde de que la persona aceptó recibirlo. */
data class Recipient(val customerId: UUID?, val address: String? = null, val name: String? = null)

/** [values] completa las variables de la plantilla; nombre, primer_nombre y empresa se rellenan solas. [source] dice de dónde salió. Con la misma [key] solo se envía una vez. */
data class OutreachMessage(
    val institutionId: UUID?, val channelId: UUID, val templateId: UUID, val purpose: Purpose, val recipient: Recipient, val values: Map<String, String> = emptyMap(), val source: String, val key: String? = null,
)

sealed interface OutreachResult {
    data class Queued(val id: UUID) : OutreachResult
    /** No se le puede escribir. [reason] se muestra a quien configura. */
    data class Skipped(val reason: String) : OutreachResult
}

/** Para otros contextos: un mensaje a una persona, con sus permisos comprobados. Dentro de la transacción del tenant; sale después de confirmarla. */
interface Outreach {
    suspend fun send(tenantId: UUID, message: OutreachMessage): OutreachResult
    /** Por dónde escribe ese canal; null si no existe o está desactivado. */
    suspend fun channelOf(tenantId: UUID, channelId: UUID): ContactChannel?
    /** Falla si el canal o la plantilla no sirven para [institutionId], o si la plantilla pide algo que no está en [known]. */
    suspend fun check(tenantId: UUID, institutionId: UUID?, channelId: UUID, templateId: UUID, known: Set<String>)
}

/** Variables que CX rellena siempre. */
val STANDARD_FIELDS = setOf("nombre", "primer_nombre", "empresa")
