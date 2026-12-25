package org.stuvvion.cx.growth.domain

import java.util.UUID
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** Lo que pone en marcha una regla. [event] es el evento de negocio que lo anuncia; LEAD_IDLE no tiene: lo descubre un repaso periódico. */
enum class RuleTrigger(val event: String?) {
    LEAD_CREATED("LeadCreated"), LEAD_QUALIFIED("LeadQualified"), LEAD_IDLE(null), OPPORTUNITY_LOST("OpportunityLost"), SALE_REGISTERED("SaleRegistered");

    val aboutLead get() = this == LEAD_CREATED || this == LEAD_QUALIFIED || this == LEAD_IDLE
}

/** Actividad que la regla programa para dentro de [days] días. */
data class RuleTask(val type: ActivityType, val subject: String, val days: Int)

/** Mensaje al cliente o al lead. */
data class RuleMessage(val channelId: UUID, val templateId: UUID, val purpose: Purpose)

/**
 * Cuando ocurre [trigger] y se cumplen las condiciones, asigna responsable, programa una actividad, envía un mensaje, o varias de esas cosas.
 * [assignees] se turnan; quien ya es responsable no se cambia. Hacen falta salvo que la regla solo escriba.
 */
data class RulePlan(
    val name: String, val trigger: RuleTrigger, val campaignId: UUID?, val minScore: Int?, val assignees: List<UUID>, val assignOwner: Boolean, val task: RuleTask?, val active: Boolean, val message: RuleMessage? = null,
    /** Días sin que nadie haga nada con el lead. */
    val idleDays: Int? = null,
) {
    fun checked(): RulePlan {
        if (!assignOwner && task == null && message == null) throw InvalidInputException("Elige qué hace la regla: asignar responsable, programar una actividad o enviar un mensaje.")
        if (message?.purpose == Purpose.DATA_SHARING) throw InvalidInputException("Se escribe para publicidad, ventas o atención.")
        if (assignOwner && !trigger.aboutLead) throw InvalidInputException("Solo se asigna responsable a los leads.")
        if (minScore != null && (!trigger.aboutLead || minScore !in 0..100)) throw InvalidInputException("El puntaje mínimo va de 0 a 100 y solo vale para leads.")
        if ((assignees.isEmpty() && (assignOwner || task != null)) || assignees.size > 50) throw InvalidInputException("Elige entre 1 y 50 personas.")
        if ((trigger == RuleTrigger.LEAD_IDLE) != (idleDays != null) || (idleDays != null && idleDays !in 1..365)) throw InvalidInputException("Los días sin actividad van de 1 a 365 y solo valen para leads sin atender.")
        if (task != null && task.days !in 0..730) throw InvalidInputException("La actividad se programa para dentro de 0 a 730 días.")
        return copy(name = requiredText(name, "Nombre"), assignees = assignees.distinct(), task = task?.copy(subject = requiredText(task.subject, "Asunto", 200)))
    }

    fun matches(campaign: UUID?, score: Int?) = (campaignId == null || campaignId == campaign) && (minScore == null || (score != null && score >= minScore))
}

/** [institutionId] null = solo datos propios del espacio. [runs] = veces que se aplicó. */
data class AutomationRule(val id: UUID, val institutionId: UUID?, val plan: RulePlan, val runs: Long, val version: Long)
