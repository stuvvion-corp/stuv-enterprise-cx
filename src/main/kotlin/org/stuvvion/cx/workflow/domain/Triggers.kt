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
        Trigger("WorkItemCreated", "Se crea una tarea", TASK, task),
        Trigger("WorkItemOverdue", "Vence el plazo de una tarea", TASK, task),
        Trigger(TASK_DONE, "Se completa una tarea", TASK, task + Fact("result", "Resultado")),
        Trigger(TASK_CANCELLED, "Se cancela una tarea", TASK, task + Fact("result", "Motivo")),
        Trigger(MANUAL, "Lo inicia una persona", "customer", listOf(Fact("customer", "Cliente"), Fact("reason", "Motivo"))),
    )

    private val byType = all.associateBy { it.type }
    fun of(type: String): Trigger? = byType[type]
}
