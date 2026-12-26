package org.stuvvion.cx.intelligence.adapter

import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.intelligence.application.EntitySums
import org.stuvvion.cx.intelligence.application.MetricQuery
import org.stuvvion.cx.intelligence.application.MetricRepository
import org.stuvvion.cx.intelligence.application.QueueLoad
import org.stuvvion.cx.intelligence.application.Refresh
import org.stuvvion.cx.intelligence.application.SlotLoad
import org.stuvvion.cx.intelligence.application.Sums
import org.stuvvion.cx.intelligence.domain.DailySeries
import org.stuvvion.cx.intelligence.domain.Dimension
import org.stuvvion.cx.intelligence.domain.Metric
import org.stuvvion.cx.intelligence.domain.Period
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Un grupo de sumas que salen de las mismas filas. [source] debe dar day e institution_id; [split], por qué columnas se separa; [measures], qué se suma de cada fila. */
private class Family(val source: String, val split: Map<Dimension, String>, val measures: Map<Metric, String>)

private fun on(column: String) = "$column >= :start AND $column < :finish"
private fun day(column: String) = "($column AT TIME ZONE :zone)::date AS day"
private fun one(condition: String) = "CASE WHEN $condition THEN 1 ELSE 0 END"
private fun seconds(from: String, to: String) = "extract(epoch FROM $to - $from)"
private const val TODAY = "BETWEEN :first AND :last"

private val FAMILIES = listOf(
    Family(
        """SELECT ${day("i.created_at")}, i.*, q.sla_seconds, r.score FROM interaction i JOIN contact_queue q ON q.tenant_id = i.tenant_id AND q.id = i.queue_id
           LEFT JOIN quality_review r ON r.tenant_id = i.tenant_id AND r.interaction_id = i.id WHERE i.tenant_id = :tenant AND ${on("i.created_at")} AND i.status NOT IN ('DIALING','CANCELLED')""",
        mapOf(Dimension.CONTACT_CAMPAIGN to "campaign_id", Dimension.QUEUE to "queue_id", Dimension.AGENT to "agent_id"),
        mapOf(
            Metric.CALLS to "1", Metric.CALLS_QUEUED to one("s.queued"), Metric.CALLS_ANSWERED to one("s.queued AND s.started_at IS NOT NULL"),
            Metric.CALLS_IN_TIME to one("s.queued AND s.started_at - s.created_at <= make_interval(secs => s.sla_seconds)"), Metric.CALLS_ABANDONED to one("s.queued AND s.status = 'ABANDONED'"),
            Metric.CALLS_HANDLED to one("s.status = 'CLOSED'"), Metric.CALLS_REACHED to one("s.status = 'CLOSED' AND s.result NOT IN ('NOT_REACHED','WRONG_NUMBER')"),
            Metric.CALLS_SUCCESS to one("s.status = 'CLOSED' AND s.result = 'SUCCESS'"), Metric.CALLS_TIMED to one("s.status = 'CLOSED' AND s.started_at IS NOT NULL"),
            Metric.HANDLE_SECONDS to "CASE WHEN s.status = 'CLOSED' THEN ${seconds("s.started_at", "s.closed_at")} END", Metric.WAIT_SECONDS to "CASE WHEN s.queued THEN ${seconds("s.created_at", "s.started_at")} END",
            Metric.QUALITY_POINTS to "s.score", Metric.QUALITY_REVIEWS to one("s.score IS NOT NULL"),
        ),
    ),
    Family(
        "SELECT ${day("c.created_at")}, c.* FROM conversation c WHERE c.tenant_id = :tenant AND ${on("c.created_at")} AND c.origin = 'INBOUND'",
        mapOf(Dimension.CHANNEL to "channel_id", Dimension.QUEUE to "queue_id", Dimension.AGENT to "agent_id"),
        mapOf(
            Metric.CHATS to "1", Metric.CHATS_REPLIED to one("s.first_reply_at IS NOT NULL"), Metric.CHATS_DUE to one("s.first_due_at IS NOT NULL AND (s.first_reply_at IS NOT NULL OR s.first_due_at < now())"),
            Metric.CHATS_IN_TIME to one("s.first_reply_at <= s.first_due_at"), Metric.CHATS_ESCALATED to one("s.escalated_at IS NOT NULL"), Metric.REPLY_SECONDS to seconds("s.created_at", "s.first_reply_at"),
        ),
    ),
    Family(
        "SELECT v.day, p.institution_id, p.campaign_id, v.visits FROM landing_visit v JOIN landing_page p ON p.tenant_id = v.tenant_id AND p.id = v.page_id WHERE v.tenant_id = :tenant AND v.day $TODAY",
        mapOf(Dimension.CAMPAIGN to "campaign_id"), mapOf(Metric.VISITS to "s.visits"),
    ),
    Family(
        "SELECT ${day("l.created_at")}, l.* FROM lead l WHERE l.tenant_id = :tenant AND ${on("l.created_at")} AND l.duplicate_of IS NULL", mapOf(Dimension.CAMPAIGN to "campaign_id"),
        mapOf(Metric.LEADS to "1", Metric.LEADS_QUALIFIED to one("s.status IN ('QUALIFIED','CONVERTED')"), Metric.LEADS_CONVERTED to one("s.status = 'CONVERTED'")),
    ),
    Family("SELECT ${day("o.created_at")}, o.* FROM opportunity o WHERE o.tenant_id = :tenant AND ${on("o.created_at")}", mapOf(Dimension.OWNER to "owner_id"), mapOf(Metric.OPPORTUNITIES to "1")),
    Family(
        "SELECT ${day("o.closed_at")}, o.* FROM opportunity o WHERE o.tenant_id = :tenant AND ${on("o.closed_at")}", mapOf(Dimension.OWNER to "owner_id"),
        mapOf(Metric.OPPORTUNITIES_CLOSED to "1", Metric.OPPORTUNITIES_WON to one("s.status = 'WON'")),
    ),
    Family(
        "SELECT ${day("v.sold_at")}, v.* FROM sale v WHERE v.tenant_id = :tenant AND ${on("v.sold_at")}", mapOf(Dimension.PRODUCT to "product", Dimension.CAMPAIGN to "campaign_id"),
        mapOf(Metric.SALES_ALL to "1", Metric.SALES to one("s.status = 'REGISTERED'"), Metric.SALES_CANCELLED to one("s.status = 'CANCELLED'"), Metric.SALES_AMOUNT to "CASE WHEN s.status = 'REGISTERED' THEN s.amount END"),
    ),
    Family("SELECT ${day("w.created_at")}, w.* FROM work_item w WHERE w.tenant_id = :tenant AND ${on("w.created_at")}", mapOf(Dimension.WORK_QUEUE to "queue_id"), mapOf(Metric.TASKS_CREATED to "1")),
    Family(
        "SELECT ${day("w.closed_at")}, w.* FROM work_item w WHERE w.tenant_id = :tenant AND ${on("w.closed_at")} AND w.status = 'DONE'", mapOf(Dimension.WORK_QUEUE to "queue_id", Dimension.OWNER to "assignee_id"),
        mapOf(Metric.TASKS_DONE to "1", Metric.TASKS_DUE to one("s.due_at IS NOT NULL"), Metric.TASKS_IN_TIME to one("s.closed_at <= s.due_at"), Metric.TASK_SECONDS to seconds("s.created_at", "s.closed_at")),
    ),
    Family("SELECT b.reported_on AS day, b.institution_id FROM bank_operation b WHERE b.tenant_id = :tenant AND b.reported_on $TODAY", emptyMap(), mapOf(Metric.OPERATIONS to "1")),
    Family("SELECT b.delivered_on AS day, b.institution_id FROM bank_operation b WHERE b.tenant_id = :tenant AND b.delivered_on $TODAY", emptyMap(), mapOf(Metric.OPERATIONS_DELIVERED to "1")),
    Family("SELECT b.activated_on AS day, b.institution_id FROM bank_operation b WHERE b.tenant_id = :tenant AND b.activated_on $TODAY", emptyMap(), mapOf(Metric.OPERATIONS_ACTIVATED to "1")),
    Family(
        "SELECT ${day("d.closed_at")}, b.institution_id, d.status FROM delivery d JOIN bank_operation b ON b.tenant_id = d.tenant_id AND b.id = d.operation_id WHERE d.tenant_id = :tenant AND ${on("d.closed_at")} AND d.status IN ('DELIVERED','FAILED')",
        emptyMap(), mapOf(Metric.DELIVERIES to "1", Metric.DELIVERIES_FAILED to one("s.status = 'FAILED'")),
    ),
    Family(
        "SELECT ${day("e.opened_at")}, b.institution_id FROM operation_exception e JOIN bank_operation b ON b.tenant_id = e.tenant_id AND b.id = e.operation_id WHERE e.tenant_id = :tenant AND ${on("e.opened_at")}",
        emptyMap(), mapOf(Metric.EXCEPTIONS to "1"),
    ),
    Family("SELECT ${day("k.opened_at")}, k.institution_id FROM service_case k WHERE k.tenant_id = :tenant AND ${on("k.opened_at")}", emptyMap(), mapOf(Metric.CASES to "1")),
    Family(
        """SELECT l.happened_on AS day, c.institution_id, l.contract_id, l.amount FROM revenue_line l JOIN contract c ON c.tenant_id = l.tenant_id AND c.id = l.contract_id
           LEFT JOIN billing_batch b ON b.tenant_id = l.tenant_id AND b.id = l.batch_id WHERE l.tenant_id = :tenant AND l.happened_on $TODAY AND b.status IS DISTINCT FROM 'CANCELLED'""",
        mapOf(Dimension.CONTRACT to "contract_id"), mapOf(Metric.CHARGED to "s.amount"),
    ),
    Family(
        "SELECT b.issued_on AS day, c.institution_id, b.contract_id, b.invoice_total FROM billing_batch b JOIN contract c ON c.tenant_id = b.tenant_id AND c.id = b.contract_id WHERE b.tenant_id = :tenant AND b.issued_on $TODAY",
        mapOf(Dimension.CONTRACT to "contract_id"), mapOf(Metric.INVOICED to "s.invoice_total"),
    ),
    Family(
        """SELECT p.received_on AS day, c.institution_id, b.contract_id, p.amount FROM billing_payment p JOIN billing_batch b ON b.tenant_id = p.tenant_id AND b.id = p.batch_id
           JOIN contract c ON c.tenant_id = b.tenant_id AND c.id = b.contract_id WHERE p.tenant_id = :tenant AND p.received_on $TODAY AND p.voided_at IS NULL""",
        mapOf(Dimension.CONTRACT to "contract_id"), mapOf(Metric.COLLECTED to "s.amount"),
    ),
    Family(
        "SELECT ${day("b.created_at")}, b.* FROM import_batch b WHERE b.tenant_id = :tenant AND ${on("b.created_at")} AND b.status IN ('REVIEW','APPLYING','COMPLETED')", mapOf(Dimension.TEMPLATE to "template_id"),
        mapOf(Metric.IMPORT_ROWS to "s.total", Metric.IMPORT_REJECTED to "s.rejected"),
    ),
).map { family ->
    val names = family.measures.keys.toList()
    """INSERT INTO metric_day (tenant_id, day, institution_id, metric, dimension, entity, value)
       SELECT :tenant, g.day, g.institution_id, m.metric, g.dimension, g.entity, m.value FROM (
           SELECT s.day, s.institution_id, d.dimension, d.entity, ${names.withIndex().joinToString { (i, name) -> "sum(${family.measures.getValue(name)})::numeric AS v$i" }} FROM (${family.source}) s
           CROSS JOIN LATERAL (VALUES ('TOTAL', NULL::text)${family.split.entries.joinToString("") { (dimension, column) -> ", ('$dimension', s.$column::text)" }}) d(dimension, entity)
           WHERE d.dimension = 'TOTAL' OR d.entity IS NOT NULL GROUP BY s.day, s.institution_id, d.dimension, d.entity
       ) g CROSS JOIN LATERAL (VALUES ${names.withIndex().joinToString { (i, name) -> "('$name', g.v$i)" }}) m(metric, value) WHERE m.value <> 0"""
}

/** Dónde está el nombre de cada entidad. */
private val LABELS = mapOf(
    Dimension.CONTACT_CAMPAIGN to ("contact_campaign" to "n.name"), Dimension.QUEUE to ("contact_queue" to "n.name"), Dimension.AGENT to ("member" to "n.display_name"), Dimension.OWNER to ("member" to "n.display_name"),
    Dimension.CHANNEL to ("channel_account" to "n.name"), Dimension.CAMPAIGN to ("campaign" to "n.name"), Dimension.WORK_QUEUE to ("work_queue" to "n.name"), Dimension.CONTRACT to ("contract" to "n.code || ' · ' || n.name"),
    Dimension.TEMPLATE to ("import_template" to "n.name"), Dimension.INSTITUTION to ("institution" to "n.name"),
)

/** Lee las tablas de los demás módulos, siempre sin escribir en ellas (docs/arquitectura.md, decisión 41). */
@Repository
class R2dbcMetricRepository(private val db: DatabaseClient, private val search: TenantSearch) : MetricRepository {
    override suspend fun tenants(): List<UUID> = search.withWork("intelligence_tenants()")

    override suspend fun tryLock(tenantId: UUID): Boolean =
        db.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:key, 0)) AS locked").bind("key", "intelligence:$tenantId").map { r -> r.bool("locked") }.awaitOne()

    override suspend fun refreshed(tenantId: UUID): Refresh? =
        db.sql("SELECT * FROM metric_refresh WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> Refresh(r.dateOrNull("reviewed_on")!!, r.instant("refreshed_at")) }.awaitSingleOrNull()

    override suspend fun saveRefresh(tenantId: UUID, refresh: Refresh) = db.sql(
        "INSERT INTO metric_refresh (tenant_id, reviewed_on, refreshed_at) VALUES (:tenant, :day, :at) ON CONFLICT (tenant_id) DO UPDATE SET reviewed_on = excluded.reviewed_on, refreshed_at = excluded.refreshed_at",
    ).bind("tenant", tenantId).bind("day", refresh.reviewedOn).bind("at", refresh.refreshedAt.utc()).await()

    override suspend fun firstDay(tenantId: UUID, zone: ZoneId): LocalDate? {
        val moments = listOf("interaction" to "created_at", "conversation" to "created_at", "lead" to "created_at", "opportunity" to "created_at", "sale" to "sold_at", "work_item" to "created_at", "import_batch" to "created_at", "service_case" to "opened_at")
        val days = listOf("bank_operation" to "reported_on", "landing_visit" to "day", "revenue_line" to "happened_on")
        val each = moments.map { (table, column) -> "(SELECT (min($column) AT TIME ZONE :zone)::date FROM $table WHERE tenant_id = :tenant)" } + days.map { (table, column) -> "(SELECT min($column) FROM $table WHERE tenant_id = :tenant)" }
        return db.sql("SELECT coalesce(least(${each.joinToString()}), 'infinity'::date) AS day, least(${each.joinToString()}) IS NOT NULL AS known").bind("tenant", tenantId).bind("zone", zone.id)
            .map { r -> r.takeIf { it.bool("known") }?.dateOrNull("day").let(::listOfNotNull) }.awaitOne().firstOrNull()
    }

    override suspend fun rebuild(tenantId: UUID, period: Period, zone: ZoneId) {
        db.sql("DELETE FROM metric_day WHERE tenant_id = :tenant AND day BETWEEN :first AND :last").bind("tenant", tenantId).bind("first", period.from).bind("last", period.to).await()
        val start = period.from.atStartOfDay(zone).toInstant().utc()
        val finish = period.to.plusDays(1).atStartOfDay(zone).toInstant().utc()
        for (sql in FAMILIES) {
            val statement = db.sql(sql).bind("tenant", tenantId)
            (if (":start" in sql) statement.bind("start", start).bind("finish", finish).bind("zone", zone.id) else statement.bind("first", period.from).bind("last", period.to)).await()
        }
    }

    override suspend fun totals(tenantId: UUID, query: MetricQuery): Sums =
        select("metric, sum(value)::numeric(20,2) AS value", query, "GROUP BY metric").on(tenantId, query).map { r -> Metric.valueOf(r.text("metric")) to r.decimal("value") }.flow().toList().toMap()

    override suspend fun daily(tenantId: UUID, query: MetricQuery, metrics: Set<Metric>): Map<LocalDate, Sums> =
        select("day, metric, sum(value)::numeric(20,2) AS value", query, "AND metric = ANY(:metrics) GROUP BY day, metric").on(tenantId, query).bind("metrics", metrics.names())
            .map { r -> Triple(r.dateOrNull("day")!!, Metric.valueOf(r.text("metric")), r.decimal("value")) }.flow().toList().groupBy({ it.first }, { it.second to it.third }).mapValues { it.value.toMap() }

    override suspend fun by(tenantId: UUID, query: MetricQuery, dimension: Dimension, metrics: Set<Metric>): List<EntitySums> {
        val institution = dimension == Dimension.INSTITUTION
        val entity = if (institution) "institution_id::text" else "entity"
        val sums = select("$entity AS entity, metric, sum(value)::numeric(20,2) AS value", query, "AND metric = ANY(:metrics) GROUP BY 1, 2", if (institution) Dimension.TOTAL else dimension).on(tenantId, query).bind("metrics", metrics.names())
            .map { r -> Triple(r.textOrNull("entity").orEmpty(), Metric.valueOf(r.text("metric")), r.decimal("value")) }.flow().toList().groupBy({ it.first }, { it.second to it.third })
        val label = LABELS[dimension] ?: return sums.map { (key, values) -> EntitySums(key, key, values.toMap()) }
        val ids = sums.keys.filter { it.isNotEmpty() }.map(UUID::fromString)
        val names = db.sql("SELECT n.id::text AS id, ${label.second} AS label FROM ${label.first} n WHERE n.tenant_id = :tenant AND n.id = ANY(:ids)").bind("tenant", tenantId).bind("ids", ids.toTypedArray())
            .map { r -> r.text("id") to r.text("label") }.flow().toList().toMap()
        return sums.map { (key, values) -> EntitySums(key.ifEmpty { null }, names[key], values.toMap()) }
    }

    override suspend fun series(tenantId: UUID, period: Period, metrics: Set<Metric>): List<DailySeries> =
        db.sql("SELECT institution_id, day, metric, value FROM metric_day WHERE tenant_id = :tenant AND dimension = 'TOTAL' AND day BETWEEN :first AND :last AND metric = ANY(:metrics)").bind("tenant", tenantId)
            .bind("first", period.from).bind("last", period.to).bind("metrics", metrics.names())
            .map { r -> listOf(r.uuidOrNull("institution_id"), r.dateOrNull("day")!!, Metric.valueOf(r.text("metric")), r.decimal("value")) }.flow().toList().groupBy { it[0] as UUID? }
            .map { (institution, rows) -> DailySeries(institution, rows.groupBy({ it[1] as LocalDate }, { (it[2] as Metric) to (it[3] as BigDecimal) }).mapValues { it.value.toMap() }) }

    override suspend fun load(tenantId: UUID, queueId: UUID, scope: InstitutionScope, period: Period, zone: ZoneId): QueueLoad? {
        val calls = "i.tenant_id = :tenant AND i.queue_id = :queue AND i.queued AND i.created_at >= :start AND i.created_at < :finish AND i.status NOT IN ('DIALING','CANCELLED') AND ${inScope("i.institution_id")}"
        fun query(sql: String) = db.sql(sql).bind("tenant", tenantId).bind("queue", queueId).bind("zone", zone.id).bind("start", period.from.atStartOfDay(zone).toInstant().utc())
            .bind("finish", period.to.plusDays(1).atStartOfDay(zone).toInstant().utc()).bindScope(scope)
        val slots = query(
            """SELECT extract(isodow FROM i.created_at AT TIME ZONE :zone)::int AS weekday, (extract(hour FROM i.created_at AT TIME ZONE :zone) * 2 + floor(extract(minute FROM i.created_at AT TIME ZONE :zone) / 30))::int AS slot, count(*) AS n
               FROM interaction i WHERE $calls GROUP BY 1, 2""",
        ).map { r -> SlotLoad(r.int("weekday"), r.int("slot"), r.long("n")) }.flow().toList()
        return query(
            """SELECT q.name, q.sla_seconds, q.sla_target, s.seconds, s.first_day FROM contact_queue q CROSS JOIN LATERAL (
                   SELECT avg(extract(epoch FROM i.closed_at - i.started_at)) FILTER (WHERE i.status = 'CLOSED')::float8 AS seconds, (min(i.created_at) AT TIME ZONE :zone)::date AS first_day FROM interaction i WHERE $calls) s
               WHERE q.tenant_id = :tenant AND q.id = :queue""",
        ).map { r -> QueueLoad(r.text("name"), r.int("sla_seconds"), r.int("sla_target"), r.get("seconds", Double::class.javaObjectType), r.dateOrNull("first_day"), slots) }.awaitSingleOrNull()
    }

    private fun select(columns: String, query: MetricQuery, rest: String, dimension: Dimension = Dimension.TOTAL) = db.sql(
        """SELECT $columns FROM metric_day WHERE tenant_id = :tenant AND dimension = '$dimension' AND day BETWEEN :first AND :last AND ${inScope("institution_id")}
           AND (:institution::uuid IS NULL OR institution_id = :institution) AND (NOT :own OR institution_id IS NULL) $rest""",
    )
    private fun DatabaseClient.GenericExecuteSpec.on(tenantId: UUID, query: MetricQuery) = bind("tenant", tenantId).bind("first", query.period.from).bind("last", query.period.to).bindScope(query.scope)
        .bindOrNull("institution", query.institutionId).bind("own", query.ownOnly)
    private fun Set<Metric>.names() = map { it.name }.toTypedArray()
}
