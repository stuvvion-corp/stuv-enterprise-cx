package org.stuvvion.cx.omnichannel.api

import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel

/** Un canal por el que se puede escribir primero a alguien: WhatsApp, SMS o correo. */
data class SendChannel(val id: UUID, val kind: ContactChannel, val name: String, val institutionId: UUID?, val active: Boolean, val maxText: Int)

/** [ready] = se puede usar para escribir primero: activa y, en WhatsApp, aprobada por el proveedor. [render] falla si falta el valor de alguna variable. */
class SendTemplate(val id: UUID, val name: String, val kinds: Set<ContactChannel>, val subject: String?, val variables: List<String>, val ready: Boolean, val render: (Map<String, String>) -> String)

/** [reference] identifica el mensaje también si se envía otra vez. [unsubscribe] = enlace de baja, solo para el correo. */
class Outbound(
    val reference: UUID, val channelId: UUID, val to: String, val subject: String?, val text: String, val html: String?, val templateId: UUID?, val templateValues: Map<String, String>, val unsubscribe: String?,
)

sealed interface SendResult {
    data class Sent(val externalId: String?, val status: SentStatus) : SendResult
    data class Refused(val reason: String, val retry: Boolean) : SendResult
}
enum class SentStatus { SENT, DELIVERED, READ, FAILED }

/** Para otros contextos que escriben por los canales sin abrir una conversación. Lo que la persona conteste sí la abre. */
interface Messaging {
    // Dentro de la transacción del tenant.
    suspend fun channels(tenantId: UUID): List<SendChannel>
    suspend fun templates(tenantId: UUID): List<SendTemplate>
    /** Desde esa dirección pidieron no recibir más ofertas por ese canal. */
    suspend fun optedOut(tenantId: UUID, channelId: UUID, address: String): Boolean

    /** Fuera de toda transacción: llama al proveedor. */
    suspend fun send(tenantId: UUID, message: Outbound): SendResult
}

/** Se entera de cómo va lo enviado con [Messaging.send]. Dentro de la transacción del tenant. */
interface SentListener {
    /** [reference] = el identificador del proveedor o el que se le dio. */
    suspend fun changed(tenantId: UUID, channelId: UUID, reference: String, status: SentStatus, error: String?)
}
