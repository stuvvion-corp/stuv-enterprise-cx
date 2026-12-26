package org.stuvvion.cx.operations.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.operations.domain.Absence
import org.stuvvion.cx.operations.domain.AbsenceKind
import org.stuvvion.cx.operations.domain.Answer
import org.stuvvion.cx.operations.domain.HourCoverage
import org.stuvvion.cx.operations.domain.ItemStatus
import org.stuvvion.cx.operations.domain.Scorecard
import org.stuvvion.cx.operations.domain.ScorecardPlan
import org.stuvvion.cx.operations.domain.Shift
import org.stuvvion.cx.operations.domain.ShiftPlan
import org.stuvvion.cx.operations.domain.WorkReview
import org.stuvvion.cx.operations.domain.hourly
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class Roster(val people: List<PersonRef>, val shifts: List<Shift>, val absences: List<Absence>)
data class AbsenceDraft(val memberId: UUID, val firstDay: LocalDate, val lastDay: LocalDate, val kind: AbsenceKind, val note: String? = null)

interface WorkforceRepository {
    /** Pone en fila a quienes planifican, para que nadie quede en dos turnos a la vez. */
    suspend fun lockRoster(tenantId: UUID)
    /** [memberIds] null = todas las personas. Los que tocan el periodo, aunque empiecen antes. */
    suspend fun shifts(tenantId: UUID, from: Instant, to: Instant, memberIds: Set<UUID>?): List<Shift>
    suspend fun insertShifts(tenantId: UUID, shifts: List<Shift>, by: String, at: Instant)
    suspend fun removeShift(tenantId: UUID, id: UUID): Shift?
    /** Los que empiezan en el periodo; devuelve cuántos eran. */
    suspend fun removeShifts(tenantId: UUID, from: Instant, to: Instant, memberIds: Set<UUID>): Long
    suspend fun absences(tenantId: UUID, from: LocalDate, to: LocalDate, memberIds: Set<UUID>?): List<Absence>
    suspend fun insertAbsence(tenantId: UUID, absence: Absence, by: String, at: Instant)
    suspend fun removeAbsence(tenantId: UUID, id: UUID): Absence?
    suspend fun onShift(tenantId: UUID, at: Instant): Set<UUID>
    suspend fun absent(tenantId: UUID, day: LocalDate): Set<UUID>
    /** Tareas creadas por (día de la semana, hora local). */
    suspend fun arrivals(tenantId: UUID, queueId: UUID, from: Instant, to: Instant, zone: ZoneId): Map<Pair<Int, Int>, Long>

    suspend fun scorecards(tenantId: UUID): List<Scorecard>
    suspend fun insertScorecard(tenantId: UUID, card: Scorecard)
    suspend fun updateScorecard(tenantId: UUID, card: Scorecard): Boolean
    suspend fun review(tenantId: UUID, itemId: UUID): WorkReview?
    /** false = ya estaba evaluada. */
    suspend fun insertReview(tenantId: UUID, itemId: UUID, memberId: UUID, review: WorkReview): Boolean
}

/** Turnos, ausencias, cobertura y evaluación de lo que se hizo. */
class WorkforceService(
    private val workforce: WorkforceRepository, private val queues: WorkQueueRepository, private val tasks: TaskService, private val directory: Directory, private val region: RegionalPolicy,
    private val gate: AccessGate, private val notices: Notices, private val audit: AuditTrail, private val clock: Clock,
) {
    // ---- turnos ----
    /** Sin supervisar, cada quien ve lo suyo. */
    suspend fun roster(caller: Caller, from: LocalDate, to: LocalDate): Roster = gate.allowAny(caller, USERS) { actor ->
        if (to < from || from.until(to, ChronoUnit.DAYS) > 92) throw InvalidInputException("Consulta entre 1 y 92 días.")
        val only = if (Permission.TASKS_SUPERVISE in actor.permissions) null else setOf(actor.memberId)
        val zone = zone()
        val people = directory.peopleWith(caller.tenantId, Permission.TASKS_WORK).filter { only == null || it.id in only }
        Roster(people, workforce.shifts(caller.tenantId, from.start(zone), to.plusDays(1).start(zone), only), workforce.absences(caller.tenantId, from, to, only))
    }

    suspend fun plan(caller: Caller, plan: ShiftPlan): List<Shift> = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        val checked = plan.checked()
        requireWorkers(caller.tenantId, checked.memberIds)
        val zone = zone()
        val shifts = checked.shifts(queues.holidays(caller.tenantId).map { it.day }.toSet(), zone)
        if (shifts.isEmpty()) throw InvalidInputException("En esas fechas no hay ningún día que planificar.")
        if (shifts.size > MAX_SHIFTS) throw InvalidInputException("Planifica como máximo $MAX_SHIFTS turnos a la vez.")
        workforce.lockRoster(caller.tenantId)
        val taken = workforce.shifts(caller.tenantId, shifts.minOf { it.startsAt }, shifts.maxOf { it.endsAt }, checked.memberIds).groupBy { it.memberId }
        val clash = shifts.firstOrNull { s -> taken[s.memberId].orEmpty().any { it.startsAt < s.endsAt && it.endsAt > s.startsAt } } ?: consecutive(shifts)
        if (clash != null) throw ConflictException("${name(caller.tenantId, clash.memberId)} ya tiene un turno que se cruza el ${LocalDate.ofInstant(clash.startsAt, zone)}.")
        workforce.insertShifts(caller.tenantId, shifts, actor.email, clock.instant())
        record(caller, actor, "work_shift.planned", "work_shift", shifts.first().id, null, mapOf("people" to checked.memberIds, "from" to checked.from, "to" to checked.to, "startsAt" to checked.startsAt, "endsAt" to checked.endsAt, "count" to shifts.size))
        shifts
    }

    suspend fun removeShift(caller: Caller, id: UUID) = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        val shift = workforce.removeShift(caller.tenantId, id) ?: throw NotFoundException("No existe ese turno.")
        record(caller, actor, "work_shift.removed", "work_shift", id, mapOf("memberId" to shift.memberId, "startsAt" to shift.startsAt, "endsAt" to shift.endsAt), null)
    }

    /** Los turnos que empiezan entre los dos días. */
    suspend fun clear(caller: Caller, memberIds: Set<UUID>, from: LocalDate, to: LocalDate): Long = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        if (memberIds.isEmpty() || to < from) throw InvalidInputException("Elige las personas y los días.")
        val zone = zone()
        val removed = workforce.removeShifts(caller.tenantId, from.start(zone), to.plusDays(1).start(zone), memberIds)
        if (removed > 0) record(caller, actor, "work_shift.cleared", "work_shift", memberIds.first(), mapOf("people" to memberIds, "from" to from, "to" to to, "count" to removed), null)
        removed
    }

    suspend fun addAbsence(caller: Caller, draft: AbsenceDraft): Absence = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        if (draft.lastDay < draft.firstDay || draft.firstDay.until(draft.lastDay, ChronoUnit.DAYS) > 366) throw InvalidInputException("Una ausencia dura de 1 a 366 días.")
        requireWorkers(caller.tenantId, setOf(draft.memberId))
        workforce.lockRoster(caller.tenantId)
        if (workforce.absences(caller.tenantId, draft.firstDay, draft.lastDay, setOf(draft.memberId)).isNotEmpty()) throw ConflictException("Esa persona ya tiene una ausencia en esos días.")
        val absence = Absence(UUID.randomUUID(), draft.memberId, draft.firstDay, draft.lastDay, draft.kind, optionalText(draft.note, "Nota", 200))
        workforce.insertAbsence(caller.tenantId, absence, actor.email, clock.instant())
        // El motivo puede ser de salud: no se copia a la auditoría.
        record(caller, actor, "work_absence.added", "work_absence", absence.id, null, mapOf("memberId" to absence.memberId, "firstDay" to absence.firstDay, "lastDay" to absence.lastDay))
        absence
    }

    suspend fun removeAbsence(caller: Caller, id: UUID) = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        val absence = workforce.removeAbsence(caller.tenantId, id) ?: throw NotFoundException("No existe esa ausencia.")
        record(caller, actor, "work_absence.removed", "work_absence", id, mapOf("memberId" to absence.memberId, "firstDay" to absence.firstDay, "lastDay" to absence.lastDay), null)
    }

    suspend fun coverage(caller: Caller, queueId: UUID, from: LocalDate, days: Int): List<HourCoverage> = gate.allow(caller, Permission.TASKS_SUPERVISE) {
        if (days !in 1..14) throw InvalidInputException("La cobertura se consulta de 1 a 14 días.")
        val queue = queues.all(caller.tenantId).find { it.id == queueId } ?: throw NotFoundException("No existe esa cola.")
        val zone = zone()
        val today = LocalDate.ofInstant(clock.instant(), zone).start(zone)
        val shifts = workforce.shifts(caller.tenantId, from.start(zone), from.plusDays(days.toLong()).start(zone), queue.plan.memberIds)
        val absences = workforce.absences(caller.tenantId, from, from.plusDays(days.toLong()), queue.plan.memberIds)
        hourly(queue.plan, from, days, shifts, absences, workforce.arrivals(caller.tenantId, queueId, today - Duration.ofDays(7L * WEEKS), today, zone), WEEKS, zone)
    }

    // ---- evaluación ----
    suspend fun scorecards(caller: Caller): List<Scorecard> = gate.allowAny(caller, setOf(Permission.TASKS_SUPERVISE, Permission.TASKS_MANAGE)) { workforce.scorecards(caller.tenantId) }

    suspend fun createScorecard(caller: Caller, plan: ScorecardPlan): Scorecard = gate.allow(caller, Permission.TASKS_MANAGE) { actor ->
        val card = Scorecard(UUID.randomUUID(), checked(caller, plan), 1)
        workforce.insertScorecard(caller.tenantId, card)
        record(caller, actor, "work_scorecard.created", "work_scorecard", card.id, null, mapOf("name" to card.plan.name))
        card
    }

    suspend fun updateScorecard(caller: Caller, id: UUID, plan: ScorecardPlan, version: Long): Scorecard = gate.allow(caller, Permission.TASKS_MANAGE) { actor ->
        val before = workforce.scorecards(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa pauta.")
        val after = Scorecard(id, checked(caller, plan), version)
        if (!workforce.updateScorecard(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, "work_scorecard.updated", "work_scorecard", id, mapOf("criteria" to before.plan.criteria), mapOf("name" to after.plan.name, "criteria" to after.plan.criteria))
        after.copy(version = version + 1)
    }

    /** La ve quien supervisa y la persona evaluada. */
    suspend fun review(caller: Caller, taskId: UUID): WorkReview = gate.allowAny(caller, USERS) { actor ->
        val item = tasks.reachable(caller, actor, taskId)
        workforce.review(caller.tenantId, taskId)?.takeIf { Permission.TASKS_SUPERVISE in actor.permissions || item.assigneeId == actor.memberId } ?: throw NotFoundException("Esa tarea no tiene evaluación.")
    }

    suspend fun evaluate(caller: Caller, taskId: UUID, scorecardId: UUID, met: List<Boolean?>, comment: String): WorkReview = gate.allow(caller, Permission.TASKS_SUPERVISE) { actor ->
        val item = tasks.reachable(caller, actor, taskId)
        val member = item.assigneeId
        if (item.status != ItemStatus.DONE || member == null) throw ConflictException("Solo se evalúan las tareas que alguien completó.")
        if (member == actor.memberId) throw ForbiddenOperationException("No puedes evaluar tu propio trabajo.")
        val card = workforce.scorecards(caller.tenantId).find { it.id == scorecardId && it.plan.active && (it.plan.queueId == null || it.plan.queueId == item.queueId) } ?: throw InvalidInputException("Esa pauta no sirve para esta tarea.")
        val review = WorkReview(
            card.id, card.plan.name, card.plan.score(met), card.plan.criteria.zip(met) { c, m -> Answer(c.name, c.weight, c.critical, m) }, requiredText(comment, "Comentario", 1000), actor.email, clock.instant(),
        )
        if (!workforce.insertReview(caller.tenantId, taskId, member, review)) throw ConflictException("Esa tarea ya se evaluó.")
        notices.tell(caller.tenantId, setOf(member), "Evaluaron tu trabajo en «${item.title}»: ${review.score}", NoticeSubject("task", taskId))
        record(caller, actor, "task.reviewed", "task", taskId, null, mapOf("memberId" to member, "scorecardId" to card.id, "score" to review.score))
        review
    }

    // ---- interno ----
    private suspend fun checked(caller: Caller, plan: ScorecardPlan): ScorecardPlan {
        if (plan.queueId != null && queues.all(caller.tenantId).none { it.id == plan.queueId }) throw InvalidInputException("No existe esa cola.")
        return plan.checked()
    }

    private fun consecutive(shifts: List<Shift>) = shifts.groupBy { it.memberId }.values.firstNotNullOfOrNull { mine -> mine.sortedBy { it.startsAt }.zipWithNext().firstOrNull { (a, b) -> a.endsAt > b.startsAt }?.second }

    private suspend fun requireWorkers(tenantId: UUID, memberIds: Set<UUID>) {
        if ((memberIds - directory.peopleWith(tenantId, Permission.TASKS_WORK).map { it.id }.toSet()).isNotEmpty()) throw InvalidInputException("Alguna de las personas no puede recibir tareas. Revisa su rol.")
    }

    private suspend fun name(tenantId: UUID, id: UUID) = directory.peopleWith(tenantId, Permission.TASKS_WORK).find { it.id == id }?.name ?: "Esa persona"

    private suspend fun zone() = ZoneId.of(region.timezone())

    private fun LocalDate.start(zone: ZoneId) = atStartOfDay(zone).toInstant()

    private suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>?, after: Map<String, Any?>?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    private companion object {
        val USERS = setOf(Permission.TASKS_WORK, Permission.TASKS_SUPERVISE)
        const val WEEKS = 8
        const val MAX_SHIFTS = 2000
    }
}
