package org.stuvvion.cx.outreach.domain

import java.util.UUID

/** Hechos sobre los que se puede avisar al cliente. [event] es el evento de negocio; [fields], lo que la plantilla puede contar de él. */
enum class NoticeEvent(val event: String, val label: String, val fields: Set<String>) {
    SALE("SaleRegistered", "Se registró su venta", setOf("producto", "valor")),
    OPERATION_STATUS("OperationStatusChanged", "Cambió el estado de su operación en el banco", setOf("referencia", "producto", "estado")),
    PRODUCT_ACTIVATED("ProductActivated", "Su producto quedó activado", setOf("referencia", "producto")),
    DELIVERY_SCHEDULED("DeliveryScheduled", "Se programó su entrega", setOf("referencia", "producto")),
    DELIVERY_FAILED("DeliveryFailed", "No se pudo hacer su entrega", setOf("referencia", "producto", "motivo")),
    DELIVERY_COMPLETED("DeliveryCompleted", "Se hizo su entrega", setOf("referencia", "producto")),
    CASE_OPENED("CaseOpened", "Se abrió su caso", setOf("caso", "asunto")),
    CASE_RESOLVED("CaseResolved", "Se resolvió su caso", setOf("caso", "asunto", "solucion"));

    /** De los datos del evento a los de la plantilla. */
    fun values(payload: Map<String, Any?>): Map<String, String> = fields.associateWith { field -> (NAMES.getValue(field).firstNotNullOfOrNull { payload[it]?.toString()?.takeIf(String::isNotBlank) } ?: "—").take(300) }

    private companion object {
        val NAMES = mapOf(
            "producto" to listOf("product"), "valor" to listOf("amount"), "referencia" to listOf("reference"), "estado" to listOf("status"), "motivo" to listOf("reason"),
            "caso" to listOf("number"), "asunto" to listOf("title"), "solucion" to listOf("resolution"),
        )
    }
}

/** Aviso automático de servicio. [status] = solo cuando la operación llega a ese estado. [institutionId] null = lo propio del espacio. */
data class Notice(val id: UUID, val institutionId: UUID?, val event: NoticeEvent, val status: String?, val channelId: UUID, val templateId: UUID, val active: Boolean, val version: Long)
