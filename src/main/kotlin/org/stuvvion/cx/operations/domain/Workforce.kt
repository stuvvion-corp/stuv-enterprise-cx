package org.stuvvion.cx.operations.domain

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** [endsAt] menor o igual que [startsAt] = el turno termina al día siguiente. [days] van de 1 (lunes) a 7. */
data class ShiftPlan(
    val memberIds: Set<UUID>, val from: LocalDate, val to: LocalDate, val days: Set<Int> = (1..7).toSet(), val startsAt: LocalTime, val endsAt: LocalTime,
    val skipHolidays: Boolean = true, val note: String? = null,
) {
    fun checked(): ShiftPlan {
        if (memberIds.isEmpty()) throw InvalidInputException("Elige al menos una persona.")
        if (to < from || from.until(to, ChronoUnit.DAYS) > MAX_DAYS) throw InvalidInputException("Planifica entre 1 y $MAX_DAYS días.")
        if (days.isEmpty() || days.any { it !in 1..7 }) throw InvalidInputException("Elige al menos un día de la semana.")
        val minutes = Math.floorMod(ChronoUnit.MINUTES.between(startsAt, endsAt) - 1, 1440L) + 1
        if (minutes > 960) throw InvalidInputException("Un turno dura como máximo 16 horas.")
        return copy(note = optionalText(note, "Nota", 200))
    }

    /** Los turnos de cada persona; [holidays] solo cuenta si [skipHolidays]. */
    fun shifts(holidays: Set<LocalDate>, zone: ZoneId): List<Shift> {
        val dates = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }.filter { it.dayOfWeek.value in days && (!skipHolidays || it !in holidays) }.toList()
        return memberIds.flatMap { member ->
            dates.map { d -> Shift(UUID.randomUUID(), member, d.atTime(startsAt).atZone(zone).toInstant(), (if (endsAt > startsAt) d else d.plusDays(1)).atTime(endsAt).atZone(zone).toInstant(), note) }
        }
    }

    private companion object { const val MAX_DAYS = 92L }
}

data class Shift(val id: UUID, val memberId: UUID, val startsAt: Instant, val endsAt: Instant, val note: String?)

enum class AbsenceKind { VACATION, SICKNESS, LEAVE, TRAINING, OTHER }

/** Días completos, los dos incluidos. */
data class Absence(val id: UUID, val memberId: UUID, val firstDay: LocalDate, val lastDay: LocalDate, val kind: AbsenceKind, val note: String?) {
    fun covers(day: LocalDate) = day in firstDay..lastDay
}

/** [expected] = tareas que suelen llegar en esa hora, por lo que pasó en las semanas anteriores. [needed] null = la cola no dice cuánto trabajo da una tarea. */
data class HourCoverage(val at: Instant, val people: Int, val expected: Double, val needed: Int?)

/** Compara, hora por hora, quién está de turno con lo que suele llegar. [arrivals] = tareas por (día de la semana, hora local) en las [weeks] anteriores. */
fun hourly(plan: QueuePlan, first: LocalDate, days: Int, shifts: List<Shift>, absences: List<Absence>, arrivals: Map<Pair<Int, Int>, Long>, weeks: Int, zone: ZoneId): List<HourCoverage> {
    val mine = shifts.filter { it.memberId in plan.memberIds }
    var at = first.atStartOfDay(zone)
    val end = first.plusDays(days.toLong()).atStartOfDay(zone)
    return buildList {
        while (at < end) {
            val from = at.toInstant()
            val to = at.plusHours(1).toInstant()
            val day = at.toLocalDate()
            val people = mine.filter { it.startsAt < to && it.endsAt > from }.map { it.memberId }.toSet().count { m -> absences.none { it.memberId == m && it.covers(day) } }
            val expected = (arrivals[at.dayOfWeek.value to at.hour] ?: 0L).toDouble() / weeks
            add(HourCoverage(from, people, (expected * 100).roundToLong() / 100.0, plan.minutesPerTask?.let { ceil(expected * it / 60).toInt() }))
            at = at.plusHours(1)
        }
    }
}

/** Si un criterio [critical] no se cumple, la nota es 0. */
data class Criterion(val name: String, val weight: Int = 1, val critical: Boolean = false)

/** [queueId] null = sirve para cualquier cola. */
data class ScorecardPlan(val name: String, val queueId: UUID? = null, val criteria: List<Criterion>, val active: Boolean = true) {
    fun checked(): ScorecardPlan {
        if (criteria.size !in 1..30) throw InvalidInputException("Una pauta tiene de 1 a 30 criterios.")
        val clean = criteria.map { it.copy(name = requiredText(it.name, "Criterio", 120)) }
        if (clean.any { it.weight !in 1..100 }) throw InvalidInputException("El peso de un criterio va de 1 a 100.")
        if (clean.distinctBy { it.name.lowercase() }.size != clean.size) throw InvalidInputException("Hay criterios repetidos.")
        return copy(name = requiredText(name, "Nombre", 80), criteria = clean)
    }

    /** [met] sigue el orden de los criterios; null = no aplica. */
    fun score(met: List<Boolean?>): Int {
        if (met.size != criteria.size) throw InvalidInputException("Responde todos los criterios de la pauta.")
        val answered = criteria.zip(met).filter { it.second != null }
        if (answered.isEmpty()) throw InvalidInputException("Al menos un criterio tiene que aplicar.")
        if (answered.any { (c, ok) -> c.critical && ok == false }) return 0
        return (100.0 * answered.filter { it.second == true }.sumOf { it.first.weight } / answered.sumOf { it.first.weight }).roundToInt()
    }
}

data class Scorecard(val id: UUID, val plan: ScorecardPlan, val version: Long)
data class Answer(val criterion: String, val weight: Int, val critical: Boolean, val met: Boolean?)
data class WorkReview(val scorecardId: UUID, val scorecard: String, val score: Int, val answers: List<Answer>, val comment: String, val reviewedBy: String, val reviewedAt: Instant)
