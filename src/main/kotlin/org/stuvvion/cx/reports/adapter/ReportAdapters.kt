package org.stuvvion.cx.reports.adapter

import io.r2dbc.postgresql.codec.Json
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.reports.application.Dataset
import org.stuvvion.cx.reports.application.ReportDraft
import org.stuvvion.cx.reports.application.ReportRepository
import org.stuvvion.cx.reports.application.ReportService
import org.stuvvion.cx.reports.application.SavedReport
import org.stuvvion.cx.reports.domain.Calculation
import org.stuvvion.cx.reports.domain.Compare
import org.stuvvion.cx.reports.domain.FieldType
import org.stuvvion.cx.reports.domain.ReportField
import org.stuvvion.cx.reports.domain.ReportPlan
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

/** [sql] sale siempre de este archivo; lo que escribe una persona solo entra como parámetro. */
private class Column(val key: String, val label: String, val type: FieldType, val sql: String, vararg val options: String)
private class Source(val key: String, val label: String, val permission: Permission, val from: String, val institution: String, val columns: List<Column>)

private fun text(key: String, label: String, sql: String, vararg options: String) = Column(key, label, FieldType.TEXT, sql, *options)
private fun number(key: String, label: String, sql: String) = Column(key, label, FieldType.NUMBER, sql)
private fun moment(key: String, label: String, sql: String) = Column(key, label, FieldType.DATE, "($sql AT TIME ZONE :zone)::date")
private fun date(key: String, label: String, sql: String) = Column(key, label, FieldType.DATE, sql)

private const val INSTITUTION = "LEFT JOIN institution i ON i.tenant_id = t.tenant_id AND i.id = t.institution_id"
private val institution = text("institution", "Institución", "i.name")
/** El nombre es el de la ficha vigente si se unió a otra. */
private const val CUSTOMER = "LEFT JOIN customer cf ON cf.tenant_id = t.tenant_id AND cf.id = t.customer_id LEFT JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END"
private val customer = text("customer", "Cliente", "c.name")
private fun member(alias: String, column: String) = "LEFT JOIN member $alias ON $alias.tenant_id = t.tenant_id AND $alias.id = t.$column"
private const val CAMPAIGN = "LEFT JOIN campaign g ON g.tenant_id = t.tenant_id AND g.id = t.campaign_id"
private fun hours(to: String, from: String) = "round((extract(epoch FROM $to - $from) / 3600)::numeric, 2)"
private fun minutes(to: String, from: String) = "round((extract(epoch FROM $to - $from) / 60)::numeric, 2)"

private val SOURCES = listOf(
    Source(
        "customers", "Clientes", Permission.CUSTOMERS_READ, "customer t $INSTITUTION", "t.institution_id",
        listOf(text("kind", "Tipo", "t.kind", "PERSON", "COMPANY"), text("name", "Nombre", "t.name"), institution, moment("created", "Alta", "t.created_at"), text("merged", "Unida a otra ficha", "CASE WHEN t.merged_into IS NULL THEN 'No' ELSE 'Sí' END", "Sí", "No")),
    ),
    Source(
        "leads", "Leads", Permission.GROWTH_READ, "lead t $INSTITUTION $CAMPAIGN ${member("m", "owner_id")}", "t.institution_id",
        listOf(
            text("name", "Nombre", "t.name"), text("source", "Origen", "t.source", "CAMPAIGN", "WEB", "REFERRAL", "CALL", "EVENT", "OTHER"), text("status", "Estado", "t.status", "NEW", "CONTACTED", "QUALIFIED", "CONVERTED", "DISCARDED"),
            number("score", "Puntaje", "t.score"), text("interest", "Interés", "t.interest"), text("campaign", "Campaña", "g.name"), text("owner", "Responsable", "m.display_name"), text("reason", "Motivo de descarte", "t.discard_reason"), institution,
            moment("created", "Entrada", "t.created_at"),
        ),
    ),
    Source(
        "opportunities", "Oportunidades", Permission.GROWTH_READ, "opportunity t $INSTITUTION $CUSTOMER $CAMPAIGN ${member("m", "owner_id")} LEFT JOIN pipeline_stage s ON s.tenant_id = t.tenant_id AND s.id = t.stage_id", "t.institution_id",
        listOf(
            text("name", "Nombre", "t.name"), customer, text("status", "Estado", "t.status", "OPEN", "WON", "LOST"), text("stage", "Etapa", "s.name"), number("amount", "Monto", "t.amount"), text("campaign", "Campaña", "g.name"),
            text("owner", "Responsable", "m.display_name"), text("reason", "Motivo de pérdida", "t.lost_reason"), institution, moment("created", "Apertura", "t.created_at"), date("expected", "Cierre previsto", "t.expected_close"),
            moment("closed", "Cierre", "t.closed_at"),
        ),
    ),
    Source(
        "sales", "Ventas", Permission.GROWTH_READ, "sale t $INSTITUTION $CUSTOMER $CAMPAIGN", "t.institution_id",
        listOf(
            customer, text("product", "Producto", "t.product"), number("amount", "Monto", "t.amount"), text("status", "Estado", "t.status", "REGISTERED", "CANCELLED"), text("reference", "Número de operación", "t.external_reference"),
            text("campaign", "Campaña", "g.name"), text("seller", "Registrada por", "t.sold_by"), institution, moment("sold", "Fecha", "t.sold_at"),
        ),
    ),
    Source(
        "calls", "Llamadas", Permission.CONTACT_SUPERVISE,
        "interaction t $INSTITUTION $CUSTOMER ${member("m", "agent_id")} LEFT JOIN contact_campaign g ON g.tenant_id = t.tenant_id AND g.id = t.campaign_id LEFT JOIN contact_queue q ON q.tenant_id = t.tenant_id AND q.id = t.queue_id " +
            "LEFT JOIN disposition d ON d.tenant_id = t.tenant_id AND d.id = t.disposition_id LEFT JOIN quality_review r ON r.tenant_id = t.tenant_id AND r.interaction_id = t.id",
        "t.institution_id",
        listOf(
            text("direction", "Dirección", "t.direction", "INBOUND", "OUTBOUND"), text("status", "Estado", "t.status"), text("campaign", "Campaña", "g.name"), text("queue", "Cola", "q.name"), text("agent", "Agente", "m.display_name"), customer,
            text("disposition", "Tipificación", "d.name"), text("result", "Resultado", "t.result", "SUCCESS", "CALLBACK", "NOT_REACHED", "REFUSED", "WRONG_NUMBER", "DO_NOT_CALL", "OTHER"),
            number("talk", "Minutos hablados", minutes("t.ended_at", "t.started_at")), number("quality", "Calidad", "r.score"), institution, moment("created", "Fecha", "t.created_at"),
        ),
    ),
    Source(
        "conversations", "Conversaciones", Permission.CONTACT_SUPERVISE,
        "conversation t $INSTITUTION $CUSTOMER ${member("m", "agent_id")} JOIN channel_account a ON a.tenant_id = t.tenant_id AND a.id = t.channel_id LEFT JOIN disposition d ON d.tenant_id = t.tenant_id AND d.id = t.disposition_id", "t.institution_id",
        listOf(
            text("channel", "Canal", "a.name"), text("kind", "Tipo de canal", "a.kind", "WHATSAPP", "SMS", "EMAIL", "WEB_CHAT", "SOCIAL", "VIDEO"), text("origin", "Inicio", "t.origin", "INBOUND", "OUTBOUND"), text("status", "Estado", "t.status", "QUEUED", "ASSIGNED", "CLOSED"),
            text("agent", "Agente", "m.display_name"), customer, text("disposition", "Tipificación", "d.name"), text("result", "Resultado", "t.result"), number("reply", "Minutos hasta la primera respuesta", minutes("t.first_reply_at", "t.created_at")),
            institution, moment("created", "Fecha", "t.created_at"),
        ),
    ),
    Source(
        "tasks", "Tareas", Permission.TASKS_SUPERVISE, "work_item t $INSTITUTION $CUSTOMER ${member("m", "assignee_id")} JOIN work_queue q ON q.tenant_id = t.tenant_id AND q.id = t.queue_id LEFT JOIN work_review r ON r.tenant_id = t.tenant_id AND r.item_id = t.id", "t.institution_id",
        listOf(
            text("title", "Tarea", "t.title"), text("queue", "Cola", "q.name"), text("status", "Estado", "t.status", "OPEN", "IN_PROGRESS", "WAITING", "DONE", "CANCELLED"), text("priority", "Prioridad", "t.priority", "LOW", "NORMAL", "HIGH", "URGENT"),
            text("assignee", "Responsable", "m.display_name"), customer, text("late", "Venció", "CASE WHEN t.overdue_at IS NULL THEN 'No' ELSE 'Sí' END", "Sí", "No"), number("hours", "Horas hasta cerrarla", hours("t.closed_at", "t.created_at")),
            number("quality", "Evaluación", "r.score"), institution, moment("created", "Creación", "t.created_at"), moment("closed", "Cierre", "t.closed_at"),
        ),
    ),
    Source(
        "operations", "Operaciones de los bancos", Permission.BACKOFFICE_READ, "bank_operation t $INSTITUTION $CUSTOMER LEFT JOIN operation_status s ON s.tenant_id = t.tenant_id AND s.id = t.status_id", "t.institution_id",
        listOf(
            text("reference", "Número de operación", "t.reference"), text("product", "Producto", "t.product"), number("amount", "Monto", "t.amount"), text("status", "Estado", "s.name"), text("bankStatus", "Estado según el banco", "t.bank_text"), customer,
            text("sold", "Con venta", "CASE WHEN t.sale_id IS NULL THEN 'No' ELSE 'Sí' END", "Sí", "No"), institution, date("reported", "Reporte", "t.reported_on"), date("delivered", "Entrega", "t.delivered_on"), date("activated", "Activación", "t.activated_on"),
        ),
    ),
    Source(
        "cases", "Casos", Permission.BACKOFFICE_READ, "service_case t $INSTITUTION $CUSTOMER", "t.institution_id",
        listOf(
            number("number", "Número", "t.number"), text("title", "Asunto", "t.title"), text("kind", "Tipo", "t.kind", "CLAIM", "REQUEST", "QUESTION", "OTHER"), text("priority", "Prioridad", "t.priority", "LOW", "NORMAL", "HIGH", "URGENT"), customer,
            text("open", "Abierto", "CASE WHEN t.closed_at IS NULL THEN 'Sí' ELSE 'No' END", "Sí", "No"), number("hours", "Horas hasta resolverlo", hours("t.closed_at", "t.opened_at")), text("openedBy", "Abierto por", "t.opened_by"), institution,
            moment("opened", "Apertura", "t.opened_at"), moment("closed", "Solución", "t.closed_at"),
        ),
    ),
    Source(
        "revenue", "Cobros", Permission.REVENUE_READ,
        "revenue_line t JOIN contract k ON k.tenant_id = t.tenant_id AND k.id = t.contract_id LEFT JOIN institution i ON i.tenant_id = k.tenant_id AND i.id = k.institution_id LEFT JOIN bank_operation o ON o.tenant_id = t.tenant_id AND o.id = t.operation_id", "k.institution_id",
        listOf(
            text("concept", "Concepto", "t.concept"), text("kind", "Tipo", "t.kind", "CHARGE", "PENALTY", "REVERSAL", "CORRECTION", "CREDIT", "BONUS", "ADJUSTMENT"), number("amount", "Monto", "t.amount"), text("contract", "Contrato", "k.name"),
            text("product", "Producto", "o.product"), text("reference", "Número de operación", "o.reference"), text("billed", "En un lote", "CASE WHEN t.batch_id IS NULL THEN 'No' ELSE 'Sí' END", "Sí", "No"), institution, date("happened", "Fecha del hecho", "t.happened_on"),
        ),
    ),
)

@Repository
class R2dbcReportRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : ReportRepository {
    override val datasets = SOURCES.map { s -> Dataset(s.key, s.label, s.permission, s.columns.map { ReportField(it.key, it.label, it.type, it.options.toList()) }) }

    override suspend fun visible(tenantId: UUID, memberId: UUID): List<SavedReport> =
        db.sql("SELECT r.*, m.display_name FROM saved_report r JOIN member m ON m.tenant_id = r.tenant_id AND m.id = r.owner_id WHERE r.tenant_id = :tenant AND (r.shared OR r.owner_id = :member) ORDER BY lower(r.name), r.id")
            .bind("tenant", tenantId).bind("member", memberId).map { r ->
                SavedReport(r.uuid("id"), r.uuid("owner_id"), r.text("display_name"), r.text("name"), r.bool("shared"), mapper.readValue(r.get("plan", Json::class.java)!!.asString(), ReportPlan::class.java), r.instant("created_at"), r.long("version"))
            }.flow().toList()

    override suspend fun insert(tenantId: UUID, report: SavedReport) = db.sql("INSERT INTO saved_report (id, tenant_id, owner_id, name, shared, plan, created_at) VALUES (:id, :tenant, :owner, :name, :shared, :plan, :at)")
        .bind("id", report.id).bind("tenant", tenantId).bind("owner", report.ownerId).bind("name", report.name).bind("shared", report.shared).bind("plan", mapper.toJson(report.plan)).bind("at", report.createdAt.utc()).await()

    override suspend fun update(tenantId: UUID, report: SavedReport): Boolean =
        db.sql("UPDATE saved_report SET name = :name, shared = :shared, plan = :plan, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bind("name", report.name).bind("shared", report.shared).bind("plan", mapper.toJson(report.plan)).bind("tenant", tenantId).bind("id", report.id).bind("version", report.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun delete(tenantId: UUID, id: UUID) = db.sql("DELETE FROM saved_report WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).await()

    override suspend fun run(tenantId: UUID, plan: ReportPlan, scope: InstitutionScope, zone: ZoneId, today: LocalDate, limit: Int): List<List<Any?>> {
        val source = SOURCES.first { it.key == plan.dataset }
        val columns = source.columns.associateBy { it.key }
        fun sql(key: String) = columns.getValue(key).sql
        val groups = plan.groups.map { g -> g.dates?.let { "date_trunc('${it.name.lowercase()}', ${sql(g.field)}::timestamp)::date" } ?: sql(g.field) }
        val selected = if (!plan.summary) plan.columns.map(::sql) else groups + plan.measures.map { m ->
            when (m.calculation) {
                Calculation.COUNT -> "count(*)"
                Calculation.SUM -> "coalesce(sum(${sql(m.field!!)}), 0)"
                Calculation.AVERAGE -> "round(avg(${sql(m.field!!)})::numeric, 2)"
                Calculation.MIN -> "min(${sql(m.field!!)})"
                Calculation.MAX -> "max(${sql(m.field!!)})"
            }
        }
        val values = mutableMapOf<String, Any>()
        val conditions = mutableListOf("t.tenant_id = :tenant", inScope(source.institution))
        plan.filters.forEachIndexed { n, f ->
            val column = columns.getValue(f.field)
            val name = "f$n"
            conditions += when (f.compare) {
                Compare.PRESENT -> "${column.sql} IS NOT NULL"
                Compare.ABSENT -> "${column.sql} IS NULL"
                Compare.CONTAINS -> "position(lower(:$name) in lower(${column.sql})) > 0"
                else -> {
                    val (left, right) = if (column.type == FieldType.TEXT) "lower(${column.sql})" to "lower(:$name)" else column.sql to ":$name"
                    when (f.compare) { Compare.EQUALS -> "$left = $right"; Compare.NOT_EQUALS -> "$left IS DISTINCT FROM $right"; Compare.AT_LEAST -> "$left >= $right"; else -> "$left <= $right" }
                }
            }
            if (f.compare.needsValue) values[name] = when (column.type) { FieldType.TEXT -> f.value.trim(); FieldType.NUMBER -> f.value.trim().toBigDecimal(); FieldType.DATE -> LocalDate.parse(f.value.trim()) }
        }
        (plan.lastDays?.let { today.minusDays(it - 1L) } ?: plan.from)?.let { conditions += "${sql(plan.dateField!!)} >= :from"; values["from"] = it }
        plan.to?.let { conditions += "${sql(plan.dateField!!)} <= :to"; values["to"] = it }
        val order = plan.sortBy?.let { "$it ${if (plan.descending) "DESC" else "ASC"} NULLS LAST" } ?: "1 NULLS LAST"
        val statement = "SELECT ${selected.mapIndexed { n, s -> "$s AS c$n" }.joinToString()} FROM ${source.from} WHERE ${conditions.joinToString(" AND ")}" +
            (if (groups.isEmpty()) "" else " GROUP BY ${groups.indices.joinToString { "${it + 1}" }}") + " ORDER BY $order LIMIT :limit"
        // Un reporte no debe frenar la operación.
        db.sql("SET LOCAL statement_timeout = '20s'").await()
        var query = db.sql(statement).bind("tenant", tenantId).bindScope(scope).bind("limit", limit)
        if (":zone" in statement) query = query.bind("zone", zone.id)
        values.forEach { (name, value) -> query = query.bind(name, value) }
        return query.map { r -> selected.indices.map { r.get("c$it") } }.flow().toList()
    }
}

data class SaveReportRequest(val report: ReportDraft, val version: Long)

@RestController
@RequestMapping("/api/v1/reports")
class ReportController(private val reports: ReportService) {
    @GetMapping suspend fun all(caller: Caller) = reports.all(caller)
    @GetMapping("/datasets") suspend fun datasets(caller: Caller) = reports.datasets(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody draft: ReportDraft) = reports.create(caller, draft)
    @PutMapping("/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveReportRequest) = reports.update(caller, id, b.report, b.version)
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun delete(caller: Caller, @PathVariable id: UUID) = reports.delete(caller, id)
    @PostMapping("/result") suspend fun run(caller: Caller, @RequestBody plan: ReportPlan) = reports.run(caller, plan)
    @PostMapping("/export", produces = ["text/csv;charset=UTF-8"]) suspend fun export(caller: Caller, @RequestBody plan: ReportPlan) = reports.export(caller, plan)
}
