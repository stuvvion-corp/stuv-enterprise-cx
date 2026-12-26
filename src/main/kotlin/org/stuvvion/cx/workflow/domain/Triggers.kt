package org.stuvvion.cx.workflow.domain

enum class FactType { TEXT, NUMBER }

/** Dato del evento que se puede usar en condiciones y textos. [options] = valores posibles, si son una lista cerrada. */
data class Fact(val key: String, val label: String, val type: FactType = FactType.TEXT, val options: List<String> = emptyList())

/** Hecho que inicia un flujo. [type] es el del evento de negocio; [entityType], de qué registro trata. */
data class Trigger(val type: String, val label: String, val entityType: String, val facts: List<Fact>)

/** Catálogo cerrado. Un módulo nuevo añade aquí los hechos que publica, con los datos que lleva su evento. */
object Triggers {
    /** Lo inicia una persona sobre un cliente. */
    const val MANUAL = "Manual"
    /** Lo inicia el calendario. */
    const val SCHEDULE = "Schedule"
    const val TASK = "task"
    const val TASK_DONE = "WorkItemCompleted"
    const val TASK_CANCELLED = "WorkItemCancelled"

    private val lead = listOf(
        Fact("source", "Origen", options = listOf("CAMPAIGN", "WEB", "REFERRAL", "CALL", "EVENT", "OTHER")), Fact("campaign", "Campaña"), Fact("interest", "Interés"), Fact("score", "Puntaje", FactType.NUMBER),
    )
    private val opportunity = listOf(Fact("name", "Oportunidad"), Fact("amount", "Monto", FactType.NUMBER))
    private val sale = listOf(Fact("product", "Producto"), Fact("amount", "Monto", FactType.NUMBER), Fact("reference", "Número de operación"))
    private val task = listOf(Fact("queue", "Cola"), Fact("title", "Tarea"), Fact("priority", "Prioridad", options = listOf("LOW", "NORMAL", "HIGH", "URGENT")))
    private val reason = Fact("reason", "Motivo")
    private const val OPERATION = "bank_operation"
    private val operation = listOf(Fact("reference", "Número de operación"), Fact("product", "Producto"), Fact("amount", "Monto", FactType.NUMBER))
    private val bankStatus = Fact("bankStatus", "Estado según el banco")
    private val case = listOf(
        Fact("number", "Número de caso", FactType.NUMBER), Fact("kind", "Tipo", options = listOf("CLAIM", "REQUEST", "QUESTION", "OTHER")), Fact("title", "Asunto"),
        Fact("priority", "Prioridad", options = listOf("LOW", "NORMAL", "HIGH", "URGENT")),
    )

    private val revenue = listOf(Fact("reference", "Número de operación"), Fact("product", "Producto"), Fact("concept", "Concepto"), Fact("amount", "Monto", FactType.NUMBER))
    private val batch = listOf(Fact("batch", "Lote", FactType.NUMBER), Fact("contract", "Contrato"), Fact("amount", "Total", FactType.NUMBER))
    private val invoice = Fact("invoice", "Factura")

    val all = listOf(
        Trigger("LeadCreated", "Entra un lead", "lead", lead),
        Trigger("LeadQualified", "Se califica un lead", "lead", lead),
        Trigger("LeadConverted", "Un lead se convierte en cliente", "lead", lead),
        Trigger("OpportunityOpened", "Se abre una oportunidad", "opportunity", opportunity),
        Trigger("OpportunityWon", "Se gana una oportunidad", "opportunity", opportunity),
        Trigger("OpportunityLost", "Se pierde una oportunidad", "opportunity", opportunity + reason),
        Trigger("SaleRegistered", "Se registra una venta", "sale", sale),
        Trigger("SaleCancelled", "Se anula una venta", "sale", sale + reason),
        Trigger(
            "InteractionClosed", "Se tipifica una llamada", "interaction",
            listOf(
                Fact("campaign", "Campaña"), Fact("product", "Producto"), Fact("direction", "Dirección", options = listOf("INBOUND", "OUTBOUND")), Fact("disposition", "Tipificación"),
                Fact("subdisposition", "Subtipificación"), Fact("outcome", "Resultado", options = listOf("SUCCESS", "CALLBACK", "NOT_REACHED", "REFUSED", "WRONG_NUMBER", "DO_NOT_CALL", "OTHER")),
            ),
        ),
        Trigger("BankOperationReported", "Llega una operación nueva de un banco", OPERATION, operation + bankStatus),
        Trigger(
            "OperationStatusChanged", "Cambia el estado de una operación", OPERATION,
            operation + bankStatus + listOf(
                Fact("previous", "Estado anterior"), Fact("status", "Estado"), Fact("milestone", "Qué representa", options = listOf("NONE", "APPROVED", "DELIVERED", "RETURNED", "ACTIVATED", "REJECTED", "CANCELLED")),
                Fact("commercial", "Para la venta", options = listOf("PENDING", "WON", "LOST")), reason,
            ),
        ),
        Trigger("ProductDelivered", "Se entrega un producto", OPERATION, operation),
        Trigger("ProductActivated", "Se activa un producto", OPERATION, operation),
        Trigger("DeliveryFailed", "No se logra una entrega", OPERATION, operation + reason + Fact("attempt", "Intento", FactType.NUMBER)),
        Trigger("OperationExceptionOpened", "Una operación necesita revisión", OPERATION, operation + listOf(Fact("kind", "Tipo", options = listOf("UNEXPECTED_STATUS", "DATA_CHANGED", "OTHER_CUSTOMER")), Fact("problem", "Problema"))),
        Trigger("BankStatusUnknown", "Un banco usa un estado desconocido", "bank_status", listOf(bankStatus)),
        Trigger("CaseOpened", "Se abre un caso", "service_case", case),
        Trigger("CaseReopened", "Se reabre un caso", "service_case", case + reason),
        Trigger("CaseResolved", "Se resuelve un caso", "service_case", case + Fact("resolution", "Solución")),
        Trigger("BillingEligibilityGranted", "Una operación se puede cobrar", OPERATION, revenue),
        Trigger("RevenueReversed", "Se anula lo que se cobraba por una operación", OPERATION, revenue),
        Trigger("BillingBatchApproved", "Se aprueba un lote de facturación", "billing_batch", batch),
        Trigger("BillingBatchInvoiced", "Se factura un lote", "billing_batch", batch + invoice),
        Trigger("BillingBatchOverdue", "Vence una factura sin pagar", "billing_batch", batch + invoice),
        Trigger("ElectronicDocumentRejected", "El SRI rechaza una factura", "billing_batch", batch + reason),
        Trigger("BillingBatchPaid", "Se termina de pagar un lote", "billing_batch", batch + invoice),
        Trigger(
            "RevenueDisputeOpened", "Se objeta un cobro", "revenue_dispute",
            listOf(Fact("reference", "Número de operación"), Fact("concept", "Concepto"), Fact("amount", "Monto objetado", FactType.NUMBER), reason, Fact("batch", "Lote", FactType.NUMBER)),
        ),
        Trigger(
            "FindingOpened", "Se detecta un hallazgo", "finding",
            listOf(
                Fact("title", "Hallazgo"), Fact("severity", "Gravedad", options = listOf("LOW", "MEDIUM", "HIGH")),
                Fact("area", "Área", options = listOf("CONTACT_CENTER", "MARKETING", "SALES", "OPERATIONS", "REVENUE", "DATA_QUALITY")),
            ),
        ),
        Trigger("WorkItemCreated", "Se crea una tarea", TASK, task),
        Trigger("WorkItemOverdue", "Vence el plazo de una tarea", TASK, task),
        Trigger(TASK_DONE, "Se completa una tarea", TASK, task + Fact("result", "Resultado")),
        Trigger(TASK_CANCELLED, "Se cancela una tarea", TASK, task + Fact("result", "Motivo")),
        Trigger(SCHEDULE, "En una fecha u hora", "workflow", listOf(Fact("date", "Fecha"), Fact("day", "Día del mes", FactType.NUMBER))),
        Trigger(MANUAL, "Lo inicia una persona", "customer", listOf(Fact("customer", "Cliente"), Fact("reason", "Motivo"))),
    )

    private val byType = all.associateBy { it.type }
    fun of(type: String): Trigger? = byType[type]
}
