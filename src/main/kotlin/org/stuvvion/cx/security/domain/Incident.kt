package org.stuvvion.cx.security.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.security.api.AlertSeverity
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

data class SecurityAlert(
    val id: UUID, val kind: String, val subject: String, val severity: AlertSeverity, val title: String, val detail: String?, val firstAt: Instant, val lastAt: Instant, val times: Int,
    val closedAt: Instant? = null, val closedBy: String? = null, val note: String? = null, val incidentId: UUID? = null,
)

enum class IncidentSeverity { LOW, MEDIUM, HIGH, CRITICAL }
enum class IncidentStatus { OPEN, CONTAINED, CLOSED }

/** [knownAt]: cuándo se supo; desde ahí cuentan los plazos. [affected]: personas afectadas, si se sabe. */
data class IncidentPlan(
    val title: String, val description: String, val severity: IncidentSeverity, val occurredAt: Instant? = null, val knownAt: Instant, val personalData: Boolean = false, val riskToPeople: Boolean = false, val affected: Int? = null,
    val ownerId: UUID? = null,
) {
    fun checked(now: Instant): IncidentPlan {
        if (knownAt > now || (occurredAt != null && occurredAt > knownAt)) throw InvalidInputException("Revisa las fechas: primero ocurre, después se conoce, y ninguna puede ser futura.")
        if (riskToPeople && !personalData) throw InvalidInputException("El riesgo para las personas solo aplica si hubo datos personales.")
        if (affected != null && affected < 0) throw InvalidInputException("El número de personas afectadas no es válido.")
        return copy(title = requiredText(title, "Título", 160), description = requiredText(description, "Descripción", 4000))
    }
}

/** [authorityDue]: hasta cuándo avisar a la Superintendencia de Protección de Datos Personales. [peopleDue]: a las personas afectadas. null = no hace falta. */
data class NoticeDeadlines(val authorityDue: LocalDate?, val peopleDue: LocalDate?)

data class Incident(
    val id: UUID, val number: Int, val plan: IncidentPlan, val status: IncidentStatus, val authorityNotifiedAt: Instant?, val peopleNotifiedAt: Instant?, val openedBy: String, val openedAt: Instant,
    val closedAt: Instant?, val rootCause: String?, val version: Long,
) {
    /** LOPDP, artículos 43 y 46: cinco días hábiles para la autoridad y tres para las personas si hay riesgo para ellas. */
    fun deadlines(zone: ZoneId, holidays: Set<LocalDate>): NoticeDeadlines {
        val known = plan.knownAt.atZone(zone).toLocalDate()
        return NoticeDeadlines(if (plan.personalData) workingDays(known, 5, holidays) else null, if (plan.riskToPeople) workingDays(known, 3, holidays) else null)
    }

    fun closing(cause: String, now: Instant): Incident {
        if (status == IncidentStatus.OPEN) throw InvalidInputException("Primero marca el incidente como contenido.")
        if (plan.personalData && authorityNotifiedAt == null) throw InvalidInputException("Registra cuándo se avisó a la autoridad de protección de datos.")
        if (plan.riskToPeople && peopleNotifiedAt == null) throw InvalidInputException("Registra cuándo se avisó a las personas afectadas.")
        return copy(status = IncidentStatus.CLOSED, closedAt = now, rootCause = requiredText(cause, "Causa", 4000))
    }
}

data class IncidentEntry(val at: Instant, val by: String, val text: String)

/** Un «término» legal cuenta solo días hábiles, a partir del siguiente. */
fun workingDays(from: LocalDate, days: Int, holidays: Set<LocalDate>): LocalDate =
    generateSequence(from.plusDays(1)) { it.plusDays(1) }.filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY && it !in holidays }.elementAt(days - 1)

fun incidentNote(text: String) = requiredText(text, "Anotación", 4000)
fun closingNote(text: String?) = optionalText(text, "Observación", 500)
