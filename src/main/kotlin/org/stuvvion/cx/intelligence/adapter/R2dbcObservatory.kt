package org.stuvvion.cx.intelligence.adapter

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.intelligence.application.Observatory
import org.stuvvion.cx.intelligence.domain.AttemptTally
import org.stuvvion.cx.intelligence.domain.CampaignAttempts
import org.stuvvion.cx.intelligence.domain.CampaignHours
import org.stuvvion.cx.intelligence.domain.CampaignYield
import org.stuvvion.cx.intelligence.domain.CustomerHealth
import org.stuvvion.cx.intelligence.domain.HourTally
import org.stuvvion.cx.intelligence.domain.QueueFlow
import org.stuvvion.cx.intelligence.domain.ReconciliationRate
import org.stuvvion.cx.intelligence.domain.RepeatedGap
import org.stuvvion.cx.intelligence.domain.StatusDwell
import org.stuvvion.cx.intelligence.domain.TemplateRejects
import org.stuvvion.cx.intelligence.domain.Unbilled
import org.stuvvion.cx.intelligence.domain.Unmapped
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull

/** Llamada saliente que terminó. La que el marcador hizo y nadie contestó no llega a ninguna persona de la cola: queda cancelada, pero fue un intento. */
private const val DIALED = "i.direction = 'OUTBOUND' AND (i.status = 'CLOSED' OR (i.status = 'CANCELLED' AND i.node IS NOT NULL AND i.agent_id IS NULL))"
private const val REACHED = "count(*) FILTER (WHERE i.status = 'CLOSED' AND i.result NOT IN ('NOT_REACHED','WRONG_NUMBER'))"

@Repository
class R2dbcObservatory(private val db: DatabaseClient) : Observatory {
    override suspend fun callHours(tenantId: UUID, since: Instant, zone: ZoneId): List<CampaignHours> = sql(
        """SELECT k.id, k.institution_id, k.name, extract(hour FROM i.created_at AT TIME ZONE :zone)::int AS hour, count(*) AS calls, $REACHED AS reached FROM contact_campaign k
           JOIN interaction i ON i.tenant_id = k.tenant_id AND i.campaign_id = k.id WHERE k.tenant_id = :tenant AND k.status = 'ACTIVE' AND i.created_at >= :since AND $DIALED GROUP BY k.id, k.institution_id, k.name, 4""", tenantId,
    ).bind("since", since.utc()).bind("zone", zone.id).map { r -> Triple(r.uuid("id"), r.uuidOrNull("institution_id") to r.text("name"), HourTally(r.int("hour"), r.long("calls"), r.long("reached"))) }.flow().toList()
        .groupBy { it.first }.map { (id, rows) -> CampaignHours(id, rows.first().second.first, rows.first().second.second, rows.map { it.third }) }

    override suspend fun callAttempts(tenantId: UUID, since: Instant): List<CampaignAttempts> = sql(
        """SELECT k.id, k.institution_id, k.name, k.max_attempts, i.attempt, count(*) AS calls, $REACHED AS reached FROM contact_campaign k JOIN (
               SELECT i.*, row_number() OVER (PARTITION BY i.contact_id ORDER BY i.created_at, i.id)::int AS attempt FROM interaction i JOIN contact_campaign a ON a.tenant_id = i.tenant_id AND a.id = i.campaign_id AND a.status = 'ACTIVE'
               WHERE i.tenant_id = :tenant AND i.contact_id IS NOT NULL AND $DIALED
           ) i ON i.campaign_id = k.id WHERE k.tenant_id = :tenant AND i.created_at >= :since GROUP BY k.id, k.institution_id, k.name, k.max_attempts, i.attempt""", tenantId,
    ).bind("since", since.utc()).map { r -> CampaignAttempts(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.int("max_attempts"), listOf(AttemptTally(r.int("attempt"), r.long("calls"), r.long("reached")))) }.flow().toList()
        .groupBy { it.campaignId }.map { (_, rows) -> rows.first().copy(attempts = rows.flatMap { it.attempts }) }

    override suspend fun campaignYields(tenantId: UUID, since: Instant): List<CampaignYield> = sql(
        """SELECT c.id, c.institution_id, c.name, c.status = 'ACTIVE' AS active, c.budget, count(*) AS leads, count(*) FILTER (WHERE l.status = 'CONVERTED') AS converted FROM campaign c
           JOIN lead l ON l.tenant_id = c.tenant_id AND l.campaign_id = c.id WHERE c.tenant_id = :tenant AND l.created_at >= :since AND l.duplicate_of IS NULL AND l.status IN ('CONVERTED','DISCARDED') GROUP BY c.id""", tenantId,
    ).bind("since", since.utc()).map { r -> CampaignYield(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.bool("active"), r.decimal("budget"), r.long("leads"), r.long("converted")) }.flow().toList()

    override suspend fun queueFlows(tenantId: UUID, since: Instant, now: Instant): List<QueueFlow> = sql(
        """SELECT q.id, w.institution_id, q.name, count(*) FILTER (WHERE w.created_at >= :since) AS created, count(*) FILTER (WHERE w.closed_at >= :since) AS closed, count(*) FILTER (WHERE w.closed_at IS NULL) AS open,
           count(*) FILTER (WHERE w.closed_at IS NULL AND w.due_at <= :now) AS overdue FROM work_queue q JOIN work_item w ON w.tenant_id = q.tenant_id AND w.queue_id = q.id
           WHERE q.tenant_id = :tenant AND q.active AND (w.closed_at IS NULL OR w.closed_at >= :since) GROUP BY q.id, w.institution_id""", tenantId,
    ).bind("since", since.utc()).bind("now", now.utc())
        .map { r -> QueueFlow(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.long("created"), r.long("closed"), r.long("open"), r.long("overdue")) }.flow().toList()

    override suspend fun statusDwells(tenantId: UUID, today: LocalDate): List<StatusDwell> = sql(
        """WITH step AS (
               SELECT e.operation_id, e.status_id, e.happened_on, e.seq, lag(e.status_id) OVER w IS DISTINCT FROM e.status_id AS changed FROM operation_event e
               WHERE e.tenant_id = :tenant AND e.applied AND e.status_id IS NOT NULL AND e.happened_on >= :today::date - 365 WINDOW w AS (PARTITION BY e.operation_id ORDER BY e.seq)
           ), stay AS (
               SELECT o.institution_id, s.status_id, s.next_on - s.happened_on AS days FROM (SELECT *, lead(happened_on) OVER (PARTITION BY operation_id ORDER BY seq) AS next_on FROM step WHERE changed) s
               JOIN bank_operation o ON o.tenant_id = :tenant AND o.id = s.operation_id WHERE s.next_on IS NOT NULL
           ), usual AS (SELECT institution_id, status_id, greatest(percentile_disc(0.9) WITHIN GROUP (ORDER BY days), 1)::float8 AS days, count(*) AS n FROM stay GROUP BY institution_id, status_id)
           SELECT t.id, u.institution_id, t.name, u.days, u.n, count(*) AS open, count(*) FILTER (WHERE :today::date - o.status_on > 2 * u.days) AS stuck, max(:today::date - o.status_on)::bigint AS oldest FROM usual u
           JOIN operation_status t ON t.tenant_id = :tenant AND t.id = u.status_id AND NOT coalesce((t.plan->>'closes')::boolean, false)
           JOIN bank_operation o ON o.tenant_id = :tenant AND o.status_id = u.status_id AND o.institution_id IS NOT DISTINCT FROM u.institution_id GROUP BY t.id, u.institution_id, u.days, u.n""", tenantId,
    ).bind("today", today).map { r ->
        StatusDwell(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.get("days", Double::class.javaObjectType)!!, r.long("n"), r.long("open"), r.long("stuck"), r.long("oldest"))
    }.flow().toList()

    override suspend fun unmapped(tenantId: UUID, now: Instant): List<Unmapped> = sql(
        """SELECT b.institution_id, array_agg(DISTINCT b.original) AS texts, count(o.id) AS operations, floor(extract(epoch FROM :now - min(b.first_seen_at)) / 86400)::bigint AS days FROM bank_status b
           JOIN bank_operation o ON o.tenant_id = b.tenant_id AND o.waiting_id = b.id WHERE b.tenant_id = :tenant AND b.status_id IS NULL GROUP BY b.institution_id""", tenantId,
    ).bind("now", now.utc()).map { r -> Unmapped(r.uuidOrNull("institution_id"), r.texts("texts"), r.long("operations"), r.long("days")) }.flow().toList()

    override suspend fun reconciliations(tenantId: UUID, since: LocalDate): List<ReconciliationRate> = sql(
        """SELECT r.id, r.institution_id, r.last_day, count(*) AS items, count(*) FILTER (WHERE k.result NOT IN ('MATCHED','PENDING')) AS differences FROM reconciliation r
           JOIN reconciliation_item k ON k.tenant_id = r.tenant_id AND k.reconciliation_id = r.id WHERE r.tenant_id = :tenant AND r.last_day >= :since GROUP BY r.id ORDER BY r.last_day DESC, r.calculated_at DESC""", tenantId,
    ).bind("since", since).map { r -> ReconciliationRate(r.uuid("id"), r.uuidOrNull("institution_id"), r.dateOrNull("last_day")!!, r.long("items"), r.long("differences")) }.flow().toList()

    // Un mismo registro puede salir en dos conciliaciones: cuenta una vez.
    override suspend fun repeatedGaps(tenantId: UUID, since: LocalDate): List<RepeatedGap> = sql(
        """SELECT DISTINCT ON (institution_id) institution_id, gap, n, sum(n) OVER (PARTITION BY institution_id)::bigint AS total FROM (
               SELECT institution_id, gap, count(*) AS n FROM (
                   SELECT DISTINCT r.institution_id, k.item_key, k.bank_amount - k.sale_amount AS gap FROM reconciliation r JOIN reconciliation_item k ON k.tenant_id = r.tenant_id AND k.reconciliation_id = r.id
                   WHERE r.tenant_id = :tenant AND r.last_day >= :since AND k.result = 'AMOUNT_DIFFERS') d GROUP BY institution_id, gap) g ORDER BY institution_id, n DESC, gap""", tenantId,
    ).bind("since", since).map { r -> RepeatedGap(r.uuidOrNull("institution_id"), r.decimal("gap"), r.long("n"), r.long("total")) }.flow().toList()

    override suspend fun unbilled(tenantId: UUID, activatedBefore: LocalDate): List<Unbilled> = sql(
        """SELECT o.institution_id, v.obstacle, count(*) AS n, coalesce(sum(o.amount), 0)::numeric(20,2) AS amount FROM revenue_operation v JOIN bank_operation o ON o.tenant_id = v.tenant_id AND o.id = v.operation_id
           WHERE v.tenant_id = :tenant AND v.obstacle IS NOT NULL AND v.obstacle <> 'WAITING' AND o.activated_on < :before GROUP BY o.institution_id, v.obstacle""", tenantId,
    ).bind("before", activatedBefore).map { r -> Unbilled(r.uuidOrNull("institution_id"), r.text("obstacle"), r.long("n"), r.decimal("amount")) }.flow().toList()

    override suspend fun templateRejects(tenantId: UUID, since: Instant): List<TemplateRejects> {
        val recent = "b.tenant_id = :tenant AND b.created_at >= :since AND b.template_id IS NOT NULL AND b.status IN ('REVIEW','APPLYING','COMPLETED')"
        val fields = sql(
            """SELECT b.template_id, e.issue->>'field' AS field, count(*) AS n FROM import_batch b JOIN import_row r ON r.tenant_id = b.tenant_id AND r.batch_id = b.id AND r.status = 'REJECTED'
               CROSS JOIN LATERAL jsonb_array_elements(r.issues) AS e(issue) WHERE $recent AND e.issue->>'field' IS NOT NULL GROUP BY 1, 2 ORDER BY n DESC, field""", tenantId,
        ).bind("since", since.utc()).map { r -> r.uuid("template_id") to (r.text("field") to r.long("n")) }.flow().toList().groupBy({ it.first }, { it.second })
        return sql("SELECT t.id, t.institution_id, t.name, sum(b.total)::bigint AS rows, sum(b.rejected)::bigint AS rejected FROM import_batch b JOIN import_template t ON t.tenant_id = b.tenant_id AND t.id = b.template_id WHERE $recent GROUP BY t.id", tenantId)
            .bind("since", since.utc()).map { r -> TemplateRejects(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.long("rows"), r.long("rejected"), fields[r.uuid("id")].orEmpty()) }.flow().toList()
    }

    override suspend fun customerHealth(tenantId: UUID, duplicatesBefore: Instant): List<CustomerHealth> {
        val duplicates = sql(
            "SELECT c.institution_id, count(*) AS n FROM customer_match m JOIN customer c ON c.tenant_id = m.tenant_id AND c.id = m.customer_a WHERE m.tenant_id = :tenant AND m.status = 'PENDING' AND m.created_at < :before GROUP BY c.institution_id",
            tenantId,
        ).bind("before", duplicatesBefore.utc()).map { r -> listOf(r.uuidOrNull("institution_id")) to r.long("n") }.flow().toList().toMap()
        // Los datos de una ficha unida a otra se quedan en ella: también cuentan.
        return sql(
            """WITH reachable AS (SELECT DISTINCT coalesce(f.merged_into, f.id) AS id FROM customer_contact k JOIN customer f ON f.tenant_id = k.tenant_id AND f.id = k.customer_id WHERE k.tenant_id = :tenant AND k.active AND k.type IN ('EMAIL','PHONE'))
               SELECT c.institution_id, count(*) AS n, count(*) FILTER (WHERE r.id IS NULL) AS unreachable FROM customer c LEFT JOIN reachable r ON r.id = c.id WHERE c.tenant_id = :tenant AND c.merged_into IS NULL GROUP BY c.institution_id""", tenantId,
        ).map { r -> CustomerHealth(r.uuidOrNull("institution_id"), r.long("n"), r.long("unreachable"), duplicates[listOf(r.uuidOrNull("institution_id"))] ?: 0) }.flow().toList()
    }

    private fun sql(text: String, tenantId: UUID) = db.sql(text).bind("tenant", tenantId)
}
