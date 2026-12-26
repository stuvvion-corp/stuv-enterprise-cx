package org.stuvvion.cx.operations.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.operations.application.AbsenceDraft
import org.stuvvion.cx.operations.application.WorkforceRepository
import org.stuvvion.cx.operations.application.WorkforceService
import org.stuvvion.cx.operations.domain.Absence
import org.stuvvion.cx.operations.domain.AbsenceKind
import org.stuvvion.cx.operations.domain.Answer
import org.stuvvion.cx.operations.domain.Criterion
import org.stuvvion.cx.operations.domain.Scorecard
import org.stuvvion.cx.operations.domain.ScorecardPlan
import org.stuvvion.cx.operations.domain.Shift
import org.stuvvion.cx.operations.domain.ShiftPlan
import org.stuvvion.cx.operations.domain.WorkReview
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcWorkforceRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : WorkforceRepository {
    override suspend fun lockRoster(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "work-roster:$tenantId").fetch().awaitRowsUpdated()
    }

    override suspend fun shifts(tenantId: UUID, from: Instant, to: Instant, memberIds: Set<UUID>?): List<Shift> = db.sql(
        "SELECT * FROM work_shift WHERE tenant_id = :tenant AND starts_at < :to AND ends_at > :from AND (:members::uuid[] IS NULL OR member_id = ANY(:members)) ORDER BY starts_at, member_id",
    ).bind("tenant", tenantId).bind("from", from.utc()).bind("to", to.utc()).bindMembers(memberIds).map { r -> r.toShift() }.flow().toList()

    override suspend fun insertShifts(tenantId: UUID, shifts: List<Shift>, by: String, at: Instant) = db.sql(
        """INSERT INTO work_shift (id, tenant_id, member_id, starts_at, ends_at, note, created_by, created_at)
           SELECT s.id, :tenant, s.member, s.starts, s.ends, :note, :by, :at FROM unnest(:ids::uuid[], :members::uuid[], :starts::timestamptz[], :ends::timestamptz[]) AS s(id, member, starts, ends)""",
    ).bind("tenant", tenantId).bindOrNull("note", shifts.first().note).bind("by", by).bind("at", at.utc()).bind("ids", shifts.map { it.id }.toTypedArray()).bind("members", shifts.map { it.memberId }.toTypedArray())
        .bind("starts", shifts.map { it.startsAt.utc() }.toTypedArray()).bind("ends", shifts.map { it.endsAt.utc() }.toTypedArray()).await()

    override suspend fun removeShift(tenantId: UUID, id: UUID): Shift? =
        db.sql("DELETE FROM work_shift WHERE tenant_id = :tenant AND id = :id RETURNING *").bind("tenant", tenantId).bind("id", id).map { r -> r.toShift() }.awaitSingleOrNull()

    override suspend fun removeShifts(tenantId: UUID, from: Instant, to: Instant, memberIds: Set<UUID>): Long =
        db.sql("DELETE FROM work_shift WHERE tenant_id = :tenant AND starts_at >= :from AND starts_at < :to AND member_id = ANY(:members)")
            .bind("tenant", tenantId).bind("from", from.utc()).bind("to", to.utc()).bindMembers(memberIds).fetch().awaitRowsUpdated()

    override suspend fun absences(tenantId: UUID, from: LocalDate, to: LocalDate, memberIds: Set<UUID>?): List<Absence> = db.sql(
        "SELECT * FROM work_absence WHERE tenant_id = :tenant AND first_day <= :to AND last_day >= :from AND (:members::uuid[] IS NULL OR member_id = ANY(:members)) ORDER BY first_day, member_id",
    ).bind("tenant", tenantId).bind("from", from).bind("to", to).bindMembers(memberIds).map { r -> r.toAbsence() }.flow().toList()

    override suspend fun insertAbsence(tenantId: UUID, absence: Absence, by: String, at: Instant) = db.sql(
        "INSERT INTO work_absence (id, tenant_id, member_id, first_day, last_day, kind, note, created_by, created_at) VALUES (:id, :tenant, :member, :first, :last, :kind, :note, :by, :at)",
    ).bind("id", absence.id).bind("tenant", tenantId).bind("member", absence.memberId).bind("first", absence.firstDay).bind("last", absence.lastDay).bind("kind", absence.kind.name)
        .bindOrNull("note", absence.note).bind("by", by).bind("at", at.utc()).await()

    override suspend fun removeAbsence(tenantId: UUID, id: UUID): Absence? =
        db.sql("DELETE FROM work_absence WHERE tenant_id = :tenant AND id = :id RETURNING *").bind("tenant", tenantId).bind("id", id).map { r -> r.toAbsence() }.awaitSingleOrNull()

    override suspend fun onShift(tenantId: UUID, at: Instant): Set<UUID> =
        db.sql("SELECT DISTINCT member_id FROM work_shift WHERE tenant_id = :tenant AND starts_at <= :at AND ends_at > :at").bind("tenant", tenantId).bind("at", at.utc()).map { r -> r.uuid("member_id") }.flow().toSet()

    override suspend fun absent(tenantId: UUID, day: LocalDate): Set<UUID> =
        db.sql("SELECT DISTINCT member_id FROM work_absence WHERE tenant_id = :tenant AND :day BETWEEN first_day AND last_day").bind("tenant", tenantId).bind("day", day).map { r -> r.uuid("member_id") }.flow().toSet()

    override suspend fun arrivals(tenantId: UUID, queueId: UUID, from: Instant, to: Instant, zone: ZoneId): Map<Pair<Int, Int>, Long> = db.sql(
        """SELECT extract(isodow FROM created_at AT TIME ZONE :zone)::int AS day, extract(hour FROM created_at AT TIME ZONE :zone)::int AS hour, count(*) AS total
           FROM work_item WHERE tenant_id = :tenant AND queue_id = :queue AND created_at >= :from AND created_at < :to GROUP BY 1, 2""",
    ).bind("tenant", tenantId).bind("queue", queueId).bind("from", from.utc()).bind("to", to.utc()).bind("zone", zone.id).map { r -> (r.int("day") to r.int("hour")) to r.long("total") }.flow().toList().toMap()

    override suspend fun scorecards(tenantId: UUID): List<Scorecard> = db.sql("SELECT * FROM work_scorecard WHERE tenant_id = :tenant ORDER BY lower(name)").bind("tenant", tenantId).map { r ->
        Scorecard(r.uuid("id"), ScorecardPlan(r.text("name"), r.uuidOrNull("queue_id"), mapper.readValue(r.get("criteria", Json::class.java)!!.asString(), Array<Criterion>::class.java).toList(), r.bool("active")), r.long("version"))
    }.flow().toList()

    override suspend fun insertScorecard(tenantId: UUID, card: Scorecard) =
        db.sql("INSERT INTO work_scorecard (id, tenant_id, queue_id, name, criteria, active) VALUES (:id, :tenant, :queue, :name, :criteria, :active)").bindCard(tenantId, card).await()

    override suspend fun updateScorecard(tenantId: UUID, card: Scorecard): Boolean =
        db.sql("UPDATE work_scorecard SET queue_id = :queue, name = :name, criteria = :criteria, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bindCard(tenantId, card).bind("version", card.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun review(tenantId: UUID, itemId: UUID): WorkReview? =
        db.sql("SELECT r.*, s.name FROM work_review r JOIN work_scorecard s ON s.tenant_id = r.tenant_id AND s.id = r.scorecard_id WHERE r.tenant_id = :tenant AND r.item_id = :item").bind("tenant", tenantId).bind("item", itemId).map { r ->
            WorkReview(
                r.uuid("scorecard_id"), r.text("name"), r.int("score"), mapper.readValue(r.get("answers", Json::class.java)!!.asString(), Array<Answer>::class.java).toList(), r.text("comment"),
                r.text("reviewed_by"), r.instant("reviewed_at"),
            )
        }.awaitSingleOrNull()

    override suspend fun insertReview(tenantId: UUID, itemId: UUID, memberId: UUID, review: WorkReview): Boolean = db.sql(
        """INSERT INTO work_review (tenant_id, item_id, scorecard_id, member_id, score, answers, comment, reviewed_by, reviewed_at)
           VALUES (:tenant, :item, :card, :member, :score, :answers, :comment, :by, :at) ON CONFLICT DO NOTHING""",
    ).bind("tenant", tenantId).bind("item", itemId).bind("card", review.scorecardId).bind("member", memberId).bind("score", review.score).bind("answers", mapper.toJson(review.answers))
        .bind("comment", review.comment).bind("by", review.reviewedBy).bind("at", review.reviewedAt.utc()).fetch().awaitRowsUpdated() == 1L

    private fun DatabaseClient.GenericExecuteSpec.bindMembers(ids: Set<UUID>?) = if (ids == null) bindNull("members", Array<UUID>::class.java) else bind("members", ids.toTypedArray())
    private fun DatabaseClient.GenericExecuteSpec.bindCard(tenantId: UUID, c: Scorecard) =
        bind("tenant", tenantId).bind("id", c.id).bindOrNull("queue", c.plan.queueId).bind("name", c.plan.name).bind("criteria", mapper.toJson(c.plan.criteria)).bind("active", c.plan.active)
    private fun Readable.toShift() = Shift(uuid("id"), uuid("member_id"), instant("starts_at"), instant("ends_at"), textOrNull("note"))
    private fun Readable.toAbsence() = Absence(uuid("id"), uuid("member_id"), dateOrNull("first_day")!!, dateOrNull("last_day")!!, AbsenceKind.valueOf(text("kind")), textOrNull("note"))
}

data class ClearShiftsRequest(val memberIds: Set<UUID>, val from: LocalDate, val to: LocalDate)
data class SaveScorecardRequest(val plan: ScorecardPlan, val version: Long)

/** [met] sigue el orden de los criterios de la pauta; null = no aplica. */
data class TaskReviewRequest(val scorecardId: UUID, val met: List<Boolean?>, val comment: String)

@RestController
@RequestMapping("/api/v1")
class WorkforceController(private val workforce: WorkforceService) {
    @GetMapping("/operations/shifts") suspend fun roster(caller: Caller, @RequestParam from: LocalDate, @RequestParam to: LocalDate) = workforce.roster(caller, from, to)
    @PostMapping("/operations/shifts") @ResponseStatus(HttpStatus.CREATED) suspend fun plan(caller: Caller, @RequestBody plan: ShiftPlan) = workforce.plan(caller, plan)
    @DeleteMapping("/operations/shifts/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun remove(caller: Caller, @PathVariable id: UUID) = workforce.removeShift(caller, id)
    @PostMapping("/operations/shifts/removal") suspend fun clear(caller: Caller, @RequestBody b: ClearShiftsRequest) = mapOf("removed" to workforce.clear(caller, b.memberIds, b.from, b.to))
    @PostMapping("/operations/absences") @ResponseStatus(HttpStatus.CREATED) suspend fun addAbsence(caller: Caller, @RequestBody draft: AbsenceDraft) = workforce.addAbsence(caller, draft)
    @DeleteMapping("/operations/absences/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun removeAbsence(caller: Caller, @PathVariable id: UUID) = workforce.removeAbsence(caller, id)
    @GetMapping("/operations/queues/{id}/coverage")
    suspend fun coverage(caller: Caller, @PathVariable id: UUID, @RequestParam from: LocalDate, @RequestParam(defaultValue = "7") days: Int) = workforce.coverage(caller, id, from, days)

    @GetMapping("/operations/scorecards") suspend fun scorecards(caller: Caller) = workforce.scorecards(caller)
    @PostMapping("/operations/scorecards") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody plan: ScorecardPlan) = workforce.createScorecard(caller, plan)
    @PutMapping("/operations/scorecards/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveScorecardRequest) = workforce.updateScorecard(caller, id, b.plan, b.version)
    @GetMapping("/tasks/{id}/review") suspend fun review(caller: Caller, @PathVariable id: UUID) = workforce.review(caller, id)
    @PostMapping("/tasks/{id}/review") @ResponseStatus(HttpStatus.CREATED) suspend fun evaluate(caller: Caller, @PathVariable id: UUID, @RequestBody b: TaskReviewRequest) =
        workforce.evaluate(caller, id, b.scorecardId, b.met, b.comment)
}
