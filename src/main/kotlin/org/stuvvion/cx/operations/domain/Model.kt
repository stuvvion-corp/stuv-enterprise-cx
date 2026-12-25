package org.stuvvion.cx.operations.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** MANUAL: cada persona toma tareas o alguien las asigna. ROUND_ROBIN: por turnos. LEAST_LOADED: a quien tiene menos abiertas. */
enum class Distribution { MANUAL, ROUND_ROBIN, LEAST_LOADED }

/** [days] van de 1 (lunes) a 7, en la zona horaria del espacio. */
data class Hours(val days: Set<Int>, val opensAt: LocalTime, val closesAt: LocalTime)

/**
 * [maxOpen] = tareas abiertas por persona en esta cola a partir de las cuales no se le reparten más. [slaMinutes] es el plazo y solo corre dentro de [hours];
 * sin horario corre siempre. Al vencer, la tarea pasa a [escalateTo] si está definido. Con [onShiftOnly] solo se reparte a quien está en su turno.
 * [minutesPerTask] es el trabajo que da una tarea: con él se calcula cuánta gente hace falta.
 */
data class QueuePlan(
    val name: String, val description: String? = null, val distribution: Distribution = Distribution.MANUAL, val memberIds: Set<UUID> = emptySet(), val maxOpen: Int? = null,
    val slaMinutes: Int? = null, val hours: Hours? = null, val escalateTo: UUID? = null, val evidenceRequired: Boolean = false, val active: Boolean = true,
    val onShiftOnly: Boolean = false, val minutesPerTask: Int? = null,
) {
    fun checked(): QueuePlan {
        if (maxOpen != null && maxOpen !in 1..500) throw InvalidInputException("El máximo de tareas por persona va de 1 a 500.")
        if (slaMinutes != null && slaMinutes !in 1..129_600) throw InvalidInputException("El plazo va de 1 a 129600 minutos.")
        if (minutesPerTask != null && minutesPerTask !in 1..960) throw InvalidInputException("El trabajo por tarea va de 1 a 960 minutos.")
        if (hours != null) {
            if (hours.days.isEmpty() || hours.days.any { it !in 1..7 }) throw InvalidInputException("Elige al menos un día de atención.")
            if (hours.closesAt <= hours.opensAt) throw InvalidInputException("La hora de cierre debe ser posterior a la de apertura.")
        }
        return copy(name = requiredText(name, "Nombre", 80), description = optionalText(description, "Descripción", 300), hours = hours?.copy(days = hours.days.toSortedSet()))
    }
}

data class WorkQueue(val id: UUID, val plan: QueuePlan, val version: Long)
data class QueueVersion(val version: Long, val plan: QueuePlan, val createdBy: String, val createdAt: Instant)
data class Holiday(val day: LocalDate, val name: String)

/** Cuenta el tiempo de atención de una cola. */
class WorkCalendar(private val hours: Hours?, private val holidays: Set<LocalDate>, private val zone: ZoneId) {
    /** Momento en que se cumplen [minutes] de atención desde [from]. */
    fun after(from: Instant, minutes: Int): Instant {
        var left = Duration.ofMinutes(minutes.toLong())
        if (hours == null) return from + left
        var day = LocalDate.ofInstant(from, zone)
        repeat(MAX_DAYS) {
            window(day)?.let { (opens, closes) ->
                val start = maxOf(from, opens)
                if (start < closes) {
                    val available = Duration.between(start, closes)
                    if (left <= available) return start + left
                    left -= available
                }
            }
            day = day.plusDays(1)
        }
        throw InvalidInputException("Con ese horario y esos feriados el plazo no se cumpliría nunca.")
    }

    /** Minutos de atención entre los dos momentos, redondeados hacia arriba; 0 si [to] ya pasó. */
    fun minutesBetween(from: Instant, to: Instant): Int {
        if (to <= from) return 0
        if (hours == null) return minutes(Duration.between(from, to))
        var total = Duration.ZERO
        var day = LocalDate.ofInstant(from, zone)
        val last = LocalDate.ofInstant(to, zone)
        while (day <= last) {
            window(day)?.let { (opens, closes) ->
                val start = maxOf(from, opens)
                val end = minOf(to, closes)
                if (start < end) total += Duration.between(start, end)
            }
            day = day.plusDays(1)
        }
        return minutes(total)
    }

    private fun minutes(d: Duration) = ((d.toMillis() + 59_999) / 60_000).toInt()

    private fun window(day: LocalDate): Pair<Instant, Instant>? =
        if (day.dayOfWeek.value !in hours!!.days || day in holidays) null else day.atTime(hours.opensAt).atZone(zone).toInstant() to day.atTime(hours.closesAt).atZone(zone).toInstant()

    private companion object { const val MAX_DAYS = 3660 }
}

enum class ItemStatus {
    OPEN, IN_PROGRESS, WAITING, DONE, CANCELLED;

    val closed get() = this == DONE || this == CANCELLED
}

/** [dueAt] null = sin plazo, o detenido mientras espera: entonces [slaLeft] son los minutos que quedaban. [overdueAt] = cuándo se avisó de que venció. */
data class WorkItem(
    val id: UUID, val institutionId: UUID?, val queueId: UUID, val title: String, val detail: String?, val priority: Priority, val status: ItemStatus,
    val assigneeId: UUID?, val assignedAt: Instant?, val customerId: UUID?, val subjectType: String?, val subjectId: UUID?, val runId: UUID?,
    val dueAt: Instant?, val slaLeft: Int?, val overdueAt: Instant?, val result: String?, val createdAt: Instant, val createdBy: String, val closedAt: Instant?, val version: Long,
) {
    /** Quien la recibe la empieza de nuevo; si estaba en espera, el plazo vuelve a correr. */
    fun assignedTo(memberId: UUID?, now: Instant, calendar: WorkCalendar) = resumed(now, calendar).copy(status = ItemStatus.OPEN, assigneeId = memberId, assignedAt = now.takeIf { memberId != null })

    fun paused(now: Instant, calendar: WorkCalendar) = copy(status = ItemStatus.WAITING, dueAt = null, slaLeft = dueAt?.let { calendar.minutesBetween(now, it) })

    fun resumed(now: Instant, calendar: WorkCalendar) = if (status != ItemStatus.WAITING) this else copy(status = ItemStatus.IN_PROGRESS, dueAt = slaLeft?.let { calendar.after(now, it) }, slaLeft = null)

    fun closed(status: ItemStatus, result: String, now: Instant) = copy(status = status, result = result, closedAt = now, slaLeft = null)
}

enum class EntryKind { CHANGE, NOTE, EVIDENCE }

data class Entry(val seq: Long, val kind: EntryKind, val text: String, val at: Instant, val actor: String)

/** Cuántas tareas abiertas tiene una persona en una cola y cuándo recibió la última. */
data class Load(val memberId: UUID, val open: Int, val lastAssigned: Instant?)

/** A quién le toca, entre quienes pueden recibirla. Mismo estado, mismo resultado. */
fun QueuePlan.pick(loads: List<Load>): UUID? {
    val able = loads.filter { maxOpen == null || it.open < maxOpen }
    val turn = compareBy<Load, Instant?>(nullsFirst()) { it.lastAssigned }.thenBy { it.memberId }
    return when (distribution) {
        Distribution.MANUAL -> null
        Distribution.ROUND_ROBIN -> able.minWithOrNull(turn)
        Distribution.LEAST_LOADED -> able.minWithOrNull(compareBy<Load> { it.open }.then(turn))
    }?.memberId
}
