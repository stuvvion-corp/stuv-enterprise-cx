package org.stuvvion.cx.backoffice.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.backoffice.api.Milestone
import org.stuvvion.cx.backoffice.api.OperationFact
import org.stuvvion.cx.backoffice.api.OperationHistories
import org.stuvvion.cx.backoffice.api.OperationHistory
import org.stuvvion.cx.backoffice.api.SaleLink
import org.stuvvion.cx.backoffice.application.BackofficeSummary
import org.stuvvion.cx.backoffice.application.BankStatusView
import org.stuvvion.cx.backoffice.application.CaseFilter
import org.stuvvion.cx.backoffice.application.CaseRepository
import org.stuvvion.cx.backoffice.application.CaseView
import org.stuvvion.cx.backoffice.application.DeliveryRepository
import org.stuvvion.cx.backoffice.application.DeliveryView
import org.stuvvion.cx.backoffice.application.EventView
import org.stuvvion.cx.backoffice.application.ExceptionView
import org.stuvvion.cx.backoffice.application.OperationFilter
import org.stuvvion.cx.backoffice.application.OperationRepository
import org.stuvvion.cx.backoffice.application.OperationView
import org.stuvvion.cx.backoffice.application.Reach
import org.stuvvion.cx.backoffice.application.ReconciliationRepository
import org.stuvvion.cx.backoffice.application.ReconciliationView
import org.stuvvion.cx.backoffice.application.ResultTotals
import org.stuvvion.cx.backoffice.application.StatusRepository
import org.stuvvion.cx.backoffice.application.StatusTotal
import org.stuvvion.cx.backoffice.domain.BankOperation
import org.stuvvion.cx.backoffice.domain.BankSide
import org.stuvvion.cx.backoffice.domain.BankStatus
import org.stuvvion.cx.backoffice.domain.CaseEntry
import org.stuvvion.cx.backoffice.domain.CaseKind
import org.stuvvion.cx.backoffice.domain.Delivery
import org.stuvvion.cx.backoffice.domain.DeliveryPlan
import org.stuvvion.cx.backoffice.domain.DeliveryStatus
import org.stuvvion.cx.backoffice.domain.ExceptionKind
import org.stuvvion.cx.backoffice.domain.MatchResult
import org.stuvvion.cx.backoffice.domain.OperationEvent
import org.stuvvion.cx.backoffice.domain.OperationException
import org.stuvvion.cx.backoffice.domain.OperationStatus
import org.stuvvion.cx.backoffice.domain.Proposal
import org.stuvvion.cx.backoffice.domain.ReconciledItem
import org.stuvvion.cx.backoffice.domain.Reconciliation
import org.stuvvion.cx.backoffice.domain.ServiceCase
import org.stuvvion.cx.backoffice.domain.StatusPlan
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

private typealias Query = DatabaseClient.GenericExecuteSpec

private inline fun <reified T : Any> Readable.json(name: String, mapper: JsonMapper): T = mapper.readValue<T>(get(name, Json::class.java)!!.asString())
private fun Readable.decimalOrNull(name: String): BigDecimal? = get(name, BigDecimal::class.java)
private fun Readable.date(name: String): LocalDate = dateOrNull(name)!!
private fun Query.bindIds(name: String, ids: Set<UUID>?): Query = if (ids == null) bindNull(name, Array<UUID>::class.java) else bind(name, ids.toTypedArray())
/** El texto buscado, sin que sus comodines cuenten como tales. */
private fun literal(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
/** Lo mismo que [Reach.sees], en la consulta. */
private fun reached(column: String) = "(($column IS NULL AND :staff) OR ($column IS NOT NULL AND (:scope_all OR $column = ANY(:scope_ids))))"
private fun Query.bindReach(reach: Reach) = bindScope(reach.scope).bind("staff", reach.staff)

/** El nombre es el de la ficha vigente si la del cliente se unió a otra. */
private fun customer(column: String, tenant: String) = "LEFT JOIN customer cf ON cf.tenant_id = $tenant AND cf.id = $column LEFT JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END"

@Repository
class R2dbcStatusRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : StatusRepository {
    override suspend fun all(tenantId: UUID): List<OperationStatus> =
        db.sql("SELECT * FROM operation_status WHERE tenant_id = :tenant ORDER BY active DESC, (plan->>'position')::int, lower(name)").bind("tenant", tenantId)
            .map { r -> OperationStatus(r.uuid("id"), r.json<StatusPlan>("plan", mapper), r.long("version")) }.flow().toList()

    override suspend fun insert(tenantId: UUID, status: OperationStatus) = db.sql("INSERT INTO operation_status (id, tenant_id, name, plan, active) VALUES (:id, :tenant, :name, :plan, :active)")
        .bind("id", status.id).bind("tenant", tenantId).bindPlan(status.plan).await()

    override suspend fun update(tenantId: UUID, status: OperationStatus): Boolean =
        db.sql("UPDATE operation_status SET name = :name, plan = :plan, active = :active, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bindPlan(status.plan).bind("tenant", tenantId).bind("id", status.id).bind("version", status.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun bankStatuses(tenantId: UUID, scope: InstitutionScope): List<BankStatusView> = db.sql(
        """SELECT s.*, i.name AS institution_name, (SELECT count(*) FROM bank_operation o WHERE o.tenant_id = s.tenant_id AND o.waiting_id = s.id) AS waiting FROM bank_status s
           LEFT JOIN institution i ON i.tenant_id = s.tenant_id AND i.id = s.institution_id WHERE s.tenant_id = :tenant AND ${inScope("s.institution_id")}
           ORDER BY s.status_id IS NOT NULL AND s.proposed_id IS NULL, lower(i.name) NULLS FIRST, s.code""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> BankStatusView(r.toBankStatus(), r.textOrNull("institution_name"), r.long("waiting")) }.flow().toList()

    override suspend fun bankStatus(tenantId: UUID, id: UUID): BankStatus? =
        db.sql("SELECT * FROM bank_status WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toBankStatus() }.awaitSingleOrNull()

    override suspend fun bankStatus(tenantId: UUID, institutionId: UUID?, code: String): BankStatus? =
        db.sql("SELECT * FROM bank_status WHERE tenant_id = :tenant AND institution_id IS NOT DISTINCT FROM :institution::uuid AND code = :code")
            .bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("code", code).map { r -> r.toBankStatus() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, status: BankStatus): Boolean =
        db.sql("INSERT INTO bank_status (id, tenant_id, institution_id, code, original, first_seen_at) VALUES (:id, :tenant, :institution, :code, :original, :at) ON CONFLICT DO NOTHING")
            .bind("id", status.id).bind("tenant", tenantId).bindOrNull("institution", status.institutionId).bind("code", status.code).bind("original", status.original).bind("at", status.firstSeenAt.utc())
            .fetch().awaitRowsUpdated() == 1L

    override suspend fun update(tenantId: UUID, status: BankStatus): Boolean = db.sql(
        """UPDATE bank_status SET status_id = :status, proposed_id = :proposed, proposed_by = :by, proposed_email = :email, decided_email = :decided, decided_at = :at, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindOrNull("status", status.statusId).bindOrNull("proposed", status.proposedId).bindOrNull("by", status.proposedBy).bindOrNull("email", status.proposedEmail).bindOrNull("decided", status.decidedEmail)
        .bindOrNull<OffsetDateTime>("at", status.decidedAt?.utc()).bind("tenant", tenantId).bind("id", status.id).bind("version", status.version).fetch().awaitRowsUpdated() == 1L

    private fun Query.bindPlan(p: StatusPlan) = bind("name", p.name).bind("plan", mapper.toJson(p)).bind("active", p.active)
}

private fun Readable.toBankStatus() = BankStatus(
    uuid("id"), uuidOrNull("institution_id"), text("code"), text("original"), uuidOrNull("status_id"), uuidOrNull("proposed_id"), uuidOrNull("proposed_by"), textOrNull("proposed_email"), textOrNull("decided_email"),
    instantOrNull("decided_at"), instant("first_seen_at"), long("version"),
)

@Repository
class R2dbcOperationRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : OperationRepository {
    override suspend fun page(tenantId: UUID, reach: Reach, filter: OperationFilter, after: UUID?, limit: Int): List<OperationView> = db.sql(
        """$VIEW WHERE t.tenant_id = :tenant AND ${reached("t.institution_id")} AND (:search::text IS NULL OR t.reference LIKE :search OR c.name ILIKE '%' || :search)
           AND (:status::uuid IS NULL OR t.status_id = :status) AND (:institution::uuid IS NULL OR t.institution_id = :institution) AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (NOT :waiting OR t.waiting_id IS NOT NULL) AND (NOT :exceptions OR EXISTS (SELECT 1 FROM operation_exception x WHERE x.tenant_id = t.tenant_id AND x.operation_id = t.id AND x.closed_at IS NULL))
           AND (:after::uuid IS NULL OR (t.updated_at, t.id) < (SELECT a.updated_at, a.id FROM bank_operation a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY t.updated_at DESC, t.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindReach(reach).bindOrNull("search", filter.search?.let { literal(it) + "%" }).bindOrNull("status", filter.statusId).bindOrNull("institution", filter.institutionId)
        .bindIds("customers", filter.customers).bind("waiting", filter.waiting).bind("exceptions", filter.exceptions).bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): OperationView? = db.sql("$VIEW WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun lock(tenantId: UUID, id: UUID): BankOperation? =
        db.sql("SELECT * FROM bank_operation WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toOperation() }.awaitSingleOrNull()

    override suspend fun lock(tenantId: UUID, institutionId: UUID?, reference: String): BankOperation? =
        db.sql("SELECT * FROM bank_operation WHERE tenant_id = :tenant AND institution_id IS NOT DISTINCT FROM :institution::uuid AND reference = :reference FOR UPDATE")
            .bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("reference", reference).map { r -> r.toOperation() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, operation: BankOperation): Boolean = db.sql(
        """INSERT INTO bank_operation (id, tenant_id, institution_id, reference, product, amount, data, reported_on, created_at, updated_at)
           VALUES (:id, :tenant, :institution, :reference, :product, :amount, :data, :day, :at, :at) ON CONFLICT (tenant_id, institution_id, reference) DO NOTHING""",
    ).bind("id", operation.id).bind("tenant", tenantId).bindOrNull("institution", operation.institutionId).bind("reference", operation.reference).bindOrNull("product", operation.product).bindOrNull("amount", operation.amount)
        .bind("data", mapper.toJson(operation.data)).bind("day", operation.reportedOn).bind("at", operation.createdAt.utc()).fetch().awaitRowsUpdated() == 1L

    override suspend fun update(tenantId: UUID, operation: BankOperation, at: Instant) = db.sql(
        """UPDATE bank_operation SET product = :product, amount = :amount, customer_id = :customer, sale_id = :sale, bank_text = :bank, bank_on = :bank_on, status_id = :status, status_on = :status_on, waiting_id = :waiting,
           rejected_sale_id = :rejected, delivered_on = :delivered, activated_on = :activated, data = :data, updated_at = :at, version = version + 1 WHERE tenant_id = :tenant AND id = :id""",
    ).bindOrNull("product", operation.product).bindOrNull("amount", operation.amount).bindOrNull("customer", operation.customerId).bindOrNull("sale", operation.saleId).bindOrNull("rejected", operation.rejectedSaleId).bindOrNull("bank", operation.bankText)
        .bindOrNull("bank_on", operation.bankOn).bindOrNull("status", operation.statusId).bindOrNull("status_on", operation.statusOn).bindOrNull("waiting", operation.waitingId).bindOrNull("delivered", operation.deliveredOn)
        .bindOrNull("activated", operation.activatedOn).bind("data", mapper.toJson(operation.data)).bind("at", at.utc()).bind("tenant", tenantId).bind("id", operation.id).await()

    override suspend fun saleTaken(tenantId: UUID, saleId: UUID): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM bank_operation WHERE tenant_id = :tenant AND sale_id = :sale) AS found").bind("tenant", tenantId).bind("sale", saleId).map { r -> r.bool("found") }.awaitOne()

    override suspend fun append(tenantId: UUID, operationId: UUID, event: OperationEvent) = db.sql(
        """INSERT INTO operation_event (tenant_id, operation_id, bank_text, status_id, applied, happened_on, text, batch_id, row_number, at, actor, milestone)
           VALUES (:tenant, :operation, :bank, :status, :applied, :day, :text, :batch, :row, :at, :actor, :milestone)""",
    ).bind("tenant", tenantId).bind("operation", operationId).bindOrNull("bank", event.bankText).bindOrNull("status", event.statusId).bind("applied", event.applied).bind("day", event.happenedOn).bind("text", event.text)
        .bindOrNull("batch", event.batchId).bindOrNull("row", event.row).bind("at", event.at.utc()).bind("actor", event.actor).bindOrNull("milestone", event.milestone?.name).await()

    override suspend fun events(tenantId: UUID, operationId: UUID): List<EventView> = db.sql(
        "SELECT e.*, s.name AS status_name FROM operation_event e LEFT JOIN operation_status s ON s.tenant_id = e.tenant_id AND s.id = e.status_id WHERE e.tenant_id = :tenant AND e.operation_id = :operation ORDER BY e.seq",
    ).bind("tenant", tenantId).bind("operation", operationId).map { r ->
        EventView(
            OperationEvent(r.textOrNull("bank_text"), r.uuidOrNull("status_id"), r.bool("applied"), r.date("happened_on"), r.text("text"), r.uuidOrNull("batch_id"), r.intOrNull("row_number"), r.instant("at"), r.text("actor"), r.long("seq"), r.textOrNull("milestone")?.let(Milestone::valueOf)),
            r.textOrNull("status_name"),
        )
    }.flow().toList()

    override suspend fun lockDecided(tenantId: UUID, limit: Int): List<Pair<BankOperation, BankStatus>> {
        val waiting = db.sql(
            """SELECT o.* FROM bank_operation o JOIN bank_status s ON s.tenant_id = o.tenant_id AND s.id = o.waiting_id
               WHERE o.tenant_id = :tenant AND s.status_id IS NOT NULL ORDER BY o.id LIMIT :limit FOR UPDATE OF o SKIP LOCKED""",
        ).bind("tenant", tenantId).bind("limit", limit).map { r -> r.toOperation() }.flow().toList()
        if (waiting.isEmpty()) return emptyList()
        val decided = db.sql("SELECT * FROM bank_status WHERE tenant_id = :tenant AND id = ANY(:ids)").bind("tenant", tenantId).bindIds("ids", waiting.map { it.waitingId!! }.toSet())
            .map { r -> r.toBankStatus() }.flow().toList().associateBy { it.id }
        return waiting.map { it to decided.getValue(it.waitingId!!) }
    }

    override suspend fun tenantsWithDecided(): List<UUID> = search.withWork("tenants_with_decided_statuses()")

    // ---- excepciones ----
    override suspend fun exceptions(tenantId: UUID, scope: InstitutionScope, limit: Int): List<ExceptionView> = db.sql(
        """SELECT x.*, o.reference, c.name AS customer_name, i.name AS institution_name FROM operation_exception x JOIN bank_operation o ON o.tenant_id = x.tenant_id AND o.id = x.operation_id
           ${customer("o.customer_id", "x.tenant_id")} LEFT JOIN institution i ON i.tenant_id = x.tenant_id AND i.id = o.institution_id
           WHERE x.tenant_id = :tenant AND x.closed_at IS NULL AND ${inScope("o.institution_id")} ORDER BY x.opened_at, x.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("limit", limit).map { r -> ExceptionView(r.toException(), r.text("reference"), r.textOrNull("customer_name"), r.textOrNull("institution_name")) }.flow().toList()

    override suspend fun exceptionsOf(tenantId: UUID, operationId: UUID): List<OperationException> =
        db.sql("SELECT * FROM operation_exception WHERE tenant_id = :tenant AND operation_id = :operation ORDER BY closed_at IS NOT NULL, opened_at DESC, id").bind("tenant", tenantId).bind("operation", operationId)
            .map { r -> r.toException() }.flow().toList()

    override suspend fun exception(tenantId: UUID, id: UUID): OperationException? =
        db.sql("SELECT * FROM operation_exception WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toException() }.awaitSingleOrNull()

    override suspend fun lastException(tenantId: UUID, operationId: UUID, kind: ExceptionKind): OperationException? =
        db.sql("SELECT * FROM operation_exception WHERE tenant_id = :tenant AND operation_id = :operation AND kind = :kind ORDER BY opened_at DESC, closed_at DESC NULLS FIRST LIMIT 1")
            .bind("tenant", tenantId).bind("operation", operationId).bind("kind", kind.name).map { r -> r.toException() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, exception: OperationException) = db.sql(
        "INSERT INTO operation_exception (id, tenant_id, operation_id, kind, detail, proposal, opened_at) VALUES (:id, :tenant, :operation, :kind, :detail, :proposal, :at)",
    ).bind("id", exception.id).bind("tenant", tenantId).bind("operation", exception.operationId).bind("kind", exception.kind.name).bind("detail", exception.detail).bind("proposal", mapper.toJson(exception.proposal))
        .bind("at", exception.openedAt.utc()).await()

    override suspend fun update(tenantId: UUID, exception: OperationException) = db.sql(
        "UPDATE operation_exception SET detail = :detail, proposal = :proposal, accepted = :accepted, note = :note, closed_at = :at, closed_by = :by WHERE tenant_id = :tenant AND id = :id",
    ).bind("detail", exception.detail).bind("proposal", mapper.toJson(exception.proposal)).bindOrNull("accepted", exception.accepted).bindOrNull("note", exception.note).bindOrNull<OffsetDateTime>("at", exception.closedAt?.utc())
        .bindOrNull("by", exception.closedBy).bind("tenant", tenantId).bind("id", exception.id).await()

    // ---- resumen ----
    override suspend fun summary(tenantId: UUID, scope: InstitutionScope, today: LocalDate): BackofficeSummary {
        val statuses = db.sql(
            """SELECT o.status_id, s.name, count(*) AS n, count(o.waiting_id) AS waiting FROM bank_operation o LEFT JOIN operation_status s ON s.tenant_id = o.tenant_id AND s.id = o.status_id
               WHERE o.tenant_id = :tenant AND ${inScope("o.institution_id")} GROUP BY o.status_id, s.name, s.plan ORDER BY (s.plan->>'position')::int NULLS FIRST, s.name""",
        ).bind("tenant", tenantId).bindScope(scope).map { r -> StatusTotal(r.uuidOrNull("status_id"), r.textOrNull("name"), r.long("n")) to r.long("waiting") }.flow().toList()
        return db.sql(
            """SELECT (SELECT count(*) FROM operation_exception x JOIN bank_operation o ON o.tenant_id = x.tenant_id AND o.id = x.operation_id WHERE x.tenant_id = :tenant AND x.closed_at IS NULL AND ${inScope("o.institution_id")}) AS exceptions,
               d.today, d.late, (SELECT count(*) FROM service_case k WHERE k.tenant_id = :tenant AND k.closed_at IS NULL AND ${inScope("k.institution_id")}) AS cases
               FROM (SELECT count(*) FILTER (WHERE d.planned_on = :today) AS today, count(*) FILTER (WHERE d.planned_on < :today) AS late FROM delivery d JOIN bank_operation o ON o.tenant_id = d.tenant_id AND o.id = d.operation_id
                     WHERE d.tenant_id = :tenant AND d.closed_at IS NULL AND ${inScope("o.institution_id")}) d""",
        ).bind("tenant", tenantId).bindScope(scope).bind("today", today)
            .map { r -> BackofficeSummary(statuses.map { it.first }, statuses.sumOf { it.second }, r.long("exceptions"), r.long("today"), r.long("late"), r.long("cases")) }.awaitOne()
    }

    private fun Readable.toView() = OperationView(toOperation(), textOrNull("status_name"), textOrNull("customer_name"), textOrNull("institution_name"), int("open_exceptions"))
    private fun Readable.toOperation() = BankOperation(
        uuid("id"), uuidOrNull("institution_id"), text("reference"), textOrNull("product"), decimalOrNull("amount"), uuidOrNull("customer_id"), uuidOrNull("sale_id"), textOrNull("bank_text"), dateOrNull("bank_on"),
        uuidOrNull("status_id"), dateOrNull("status_on"), uuidOrNull("waiting_id"), dateOrNull("delivered_on"), dateOrNull("activated_on"), json("data", mapper), date("reported_on"), instant("created_at"), long("version"),
        uuidOrNull("rejected_sale_id"),
    )
    private fun Readable.toException() = OperationException(
        uuid("id"), uuid("operation_id"), ExceptionKind.valueOf(text("kind")), text("detail"), json<Proposal>("proposal", mapper), instant("opened_at"), get("accepted", Boolean::class.javaObjectType), textOrNull("note"),
        instantOrNull("closed_at"), textOrNull("closed_by"),
    )

    private companion object {
        val VIEW = """SELECT t.*, s.name AS status_name, c.name AS customer_name, i.name AS institution_name,
            (SELECT count(*)::int FROM operation_exception x WHERE x.tenant_id = t.tenant_id AND x.operation_id = t.id AND x.closed_at IS NULL) AS open_exceptions
            FROM bank_operation t LEFT JOIN operation_status s ON s.tenant_id = t.tenant_id AND s.id = t.status_id ${customer("t.customer_id", "t.tenant_id")}
            LEFT JOIN institution i ON i.tenant_id = t.tenant_id AND i.id = t.institution_id"""
    }
}

/** Las entregas del equipo cuentan como hecho solo si el banco no dijo lo mismo. */
@Repository
class R2dbcOperationHistories(private val db: DatabaseClient) : OperationHistories {
    override suspend fun of(tenantId: UUID, ids: Set<UUID>): List<OperationHistory> {
        val facts = db.sql(
            """SELECT f.* FROM (
                 SELECT e.operation_id, e.milestone, e.status_id, e.happened_on, e.at, e.seq FROM operation_event e
                 WHERE e.tenant_id = :tenant AND e.operation_id = ANY(:ids) AND e.applied AND e.status_id IS NOT NULL
                 UNION ALL
                 SELECT o.id, 'DELIVERED', NULL, o.delivered_on, max(d.closed_at), 0 FROM bank_operation o JOIN delivery d ON d.tenant_id = o.tenant_id AND d.operation_id = o.id AND d.status = 'DELIVERED'
                 WHERE o.tenant_id = :tenant AND o.id = ANY(:ids) AND o.delivered_on IS NOT NULL
                 AND NOT EXISTS (SELECT 1 FROM operation_event e WHERE e.tenant_id = o.tenant_id AND e.operation_id = o.id AND e.applied AND e.milestone = 'DELIVERED' AND e.happened_on <= o.delivered_on) GROUP BY o.id
               ) f ORDER BY f.at, f.seq""",
        ).bind("tenant", tenantId).bindIds("ids", ids)
            .map { r -> r.uuid("operation_id") to OperationFact(Milestone.valueOf(r.text("milestone")), r.uuidOrNull("status_id"), r.date("happened_on"), r.instant("at")) }.flow().toList().groupBy({ it.first }, { it.second })
        return db.sql(
            """SELECT o.*, CASE s.status WHEN 'REGISTERED' THEN 'VALID' WHEN 'CANCELLED' THEN 'CANCELLED' ELSE 'NONE' END AS sale_link FROM bank_operation o LEFT JOIN sale s ON s.tenant_id = o.tenant_id AND s.id = o.sale_id
               WHERE o.tenant_id = :tenant AND o.id = ANY(:ids) ORDER BY o.id""",
        ).bind("tenant", tenantId).bindIds("ids", ids).map { r ->
            val id = r.uuid("id")
            OperationHistory(id, r.uuidOrNull("institution_id"), r.text("reference"), r.textOrNull("product"), r.decimalOrNull("amount"), r.uuidOrNull("customer_id"), SaleLink.valueOf(r.text("sale_link")), facts[id].orEmpty())
        }.flow().toList()
    }

    override suspend fun statuses(tenantId: UUID): Map<UUID, String> =
        db.sql("SELECT id, name FROM operation_status WHERE tenant_id = :tenant ORDER BY (plan->>'position')::int, lower(name)").bind("tenant", tenantId).map { r -> r.uuid("id") to r.text("name") }.flow().toList().toMap()
}

@Repository
class R2dbcDeliveryRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : DeliveryRepository {
    override suspend fun agenda(tenantId: UUID, scope: InstitutionScope, open: Boolean, from: LocalDate?, to: LocalDate?, limit: Int): List<DeliveryView> = db.sql(
        """SELECT d.*, o.reference, o.product, c.name AS customer_name FROM delivery d JOIN bank_operation o ON o.tenant_id = d.tenant_id AND o.id = d.operation_id ${customer("o.customer_id", "d.tenant_id")}
           WHERE d.tenant_id = :tenant AND ${inScope("o.institution_id")} AND (d.closed_at IS NULL) = :open AND (:from::date IS NULL OR d.planned_on >= :from) AND (:to::date IS NULL OR d.planned_on <= :to)
           ORDER BY CASE WHEN :open THEN d.planned_on END, d.closed_at DESC, d.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("open", open).bindOrNull("from", from).bindOrNull("to", to).bind("limit", limit)
        .map { r -> DeliveryView(r.toDelivery(), r.text("reference"), r.textOrNull("product"), r.textOrNull("customer_name")) }.flow().toList()

    override suspend fun of(tenantId: UUID, operationId: UUID): List<Delivery> =
        db.sql("SELECT * FROM delivery WHERE tenant_id = :tenant AND operation_id = :operation ORDER BY attempt DESC").bind("tenant", tenantId).bind("operation", operationId).map { r -> r.toDelivery() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): Delivery? = db.sql("SELECT * FROM delivery WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toDelivery() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, delivery: Delivery) = db.sql(
        "INSERT INTO delivery (id, tenant_id, operation_id, attempt, plan, planned_on, status, created_at, created_by) VALUES (:id, :tenant, :operation, :attempt, :plan, :day, :status, :at, :by)",
    ).bind("id", delivery.id).bind("tenant", tenantId).bind("operation", delivery.operationId).bind("attempt", delivery.attempt).bind("plan", mapper.toJson(delivery.plan)).bind("day", delivery.plan.day)
        .bind("status", delivery.status.name).bind("at", delivery.createdAt.utc()).bind("by", delivery.createdBy).await()

    override suspend fun update(tenantId: UUID, delivery: Delivery): Boolean = db.sql(
        """UPDATE delivery SET status = :status, result = :result, dispatched_at = :dispatched, closed_at = :closed, closed_by = :by, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version AND closed_at IS NULL""",
    ).bind("status", delivery.status.name).bindOrNull("result", delivery.result).bindOrNull<OffsetDateTime>("dispatched", delivery.dispatchedAt?.utc()).bindOrNull<OffsetDateTime>("closed", delivery.closedAt?.utc())
        .bindOrNull("by", delivery.closedBy).bind("tenant", tenantId).bind("id", delivery.id).bind("version", delivery.version).fetch().awaitRowsUpdated() == 1L

    private fun Readable.toDelivery() = Delivery(
        uuid("id"), uuid("operation_id"), int("attempt"), json<DeliveryPlan>("plan", mapper), DeliveryStatus.valueOf(text("status")), textOrNull("result"), instant("created_at"), text("created_by"),
        instantOrNull("dispatched_at"), instantOrNull("closed_at"), textOrNull("closed_by"), long("version"),
    )
}

@Repository
class R2dbcCaseRepository(private val db: DatabaseClient) : CaseRepository {
    override suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: CaseFilter, after: UUID?, limit: Int): List<CaseView> = db.sql(
        """$VIEW WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:open::boolean IS NULL OR (t.closed_at IS NULL) = :open) AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (:operation::uuid IS NULL OR t.operation_id = :operation) AND (:search::text IS NULL OR t.number::text = :search OR t.title ILIKE :pattern OR c.name ILIKE :pattern)
           AND (:after::uuid IS NULL OR t.number < (SELECT a.number FROM service_case a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY t.number DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("open", filter.open).bindIds("customers", filter.customers).bindOrNull("operation", filter.operationId).bindOrNull("search", filter.search)
        .bindOrNull("pattern", filter.search?.let { "%${literal(it)}%" }).bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): CaseView? = db.sql("$VIEW WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun lock(tenantId: UUID, id: UUID): ServiceCase? =
        db.sql("SELECT * FROM service_case WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toCase() }.awaitSingleOrNull()

    override suspend fun nextNumber(tenantId: UUID): Long {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "service-case:$tenantId").fetch().awaitRowsUpdated()
        return db.sql("SELECT coalesce(max(number), 0) + 1 AS n FROM service_case WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> r.long("n") }.awaitOne()
    }

    override suspend fun insert(tenantId: UUID, case: ServiceCase) = db.sql(
        """INSERT INTO service_case (id, tenant_id, institution_id, number, customer_id, operation_id, kind, title, detail, priority, work_item_id, opened_at, opened_by)
           VALUES (:id, :tenant, :institution, :number, :customer, :operation, :kind, :title, :detail, :priority, :task, :at, :by)""",
    ).bind("id", case.id).bind("tenant", tenantId).bindOrNull("institution", case.institutionId).bind("number", case.number).bind("customer", case.customerId).bindOrNull("operation", case.operationId)
        .bind("kind", case.kind.name).bind("title", case.title).bindOrNull("detail", case.detail).bind("priority", case.priority.name).bindOrNull("task", case.workItemId).bind("at", case.openedAt.utc()).bind("by", case.openedBy).await()

    override suspend fun update(tenantId: UUID, case: ServiceCase) = db.sql("UPDATE service_case SET resolution = :resolution, closed_at = :at, closed_by = :by, reopened = :reopened, work_item_id = :task WHERE tenant_id = :tenant AND id = :id")
        .bindOrNull("resolution", case.resolution).bindOrNull<OffsetDateTime>("at", case.closedAt?.utc()).bindOrNull("by", case.closedBy).bind("reopened", case.reopened).bindOrNull("task", case.workItemId).bind("tenant", tenantId).bind("id", case.id).await()

    override suspend fun append(tenantId: UUID, caseId: UUID, text: String, at: Instant, actor: String) =
        db.sql("INSERT INTO service_case_entry (tenant_id, case_id, text, at, actor) VALUES (:tenant, :case, :text, :at, :actor)").bind("tenant", tenantId).bind("case", caseId).bind("text", text).bind("at", at.utc()).bind("actor", actor).await()

    override suspend fun entries(tenantId: UUID, caseId: UUID): List<CaseEntry> = db.sql("SELECT * FROM service_case_entry WHERE tenant_id = :tenant AND case_id = :case ORDER BY seq").bind("tenant", tenantId).bind("case", caseId)
        .map { r -> CaseEntry(r.long("seq"), r.text("text"), r.instant("at"), r.text("actor")) }.flow().toList()

    private fun Readable.toView() = CaseView(toCase(), text("customer_name"), textOrNull("reference"))
    private fun Readable.toCase() = ServiceCase(
        uuid("id"), uuidOrNull("institution_id"), long("number"), uuid("customer_id"), uuidOrNull("operation_id"), CaseKind.valueOf(text("kind")), text("title"), textOrNull("detail"), Priority.valueOf(text("priority")),
        uuidOrNull("work_item_id"), instant("opened_at"), text("opened_by"), textOrNull("resolution"), instantOrNull("closed_at"), textOrNull("closed_by"), int("reopened"),
    )

    private companion object {
        val VIEW = """SELECT t.*, c.name AS customer_name, o.reference FROM service_case t ${customer("t.customer_id", "t.tenant_id")}
            LEFT JOIN bank_operation o ON o.tenant_id = t.tenant_id AND o.id = t.operation_id"""
    }
}

@Repository
class R2dbcReconciliationRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : ReconciliationRepository {
    override suspend fun all(tenantId: UUID, reach: Reach, limit: Int): List<ReconciliationView> =
        views(tenantId, "${reached("t.institution_id")} AND (:staff OR t.closed_at IS NOT NULL) ORDER BY t.closed_at IS NOT NULL, t.last_day DESC, t.id LIMIT :limit") { it.bindReach(reach).bind("limit", limit) }

    override suspend fun find(tenantId: UUID, id: UUID): ReconciliationView? = views(tenantId, "t.id = :id") { it.bind("id", id) }.firstOrNull()

    private suspend fun views(tenantId: UUID, where: String, bind: (Query) -> Query): List<ReconciliationView> {
        val found = db.sql("SELECT t.*, i.name AS institution_name FROM reconciliation t LEFT JOIN institution i ON i.tenant_id = t.tenant_id AND i.id = t.institution_id WHERE t.tenant_id = :tenant AND $where")
            .bind("tenant", tenantId).let(bind).map { r -> r.toReconciliation() to r.textOrNull("institution_name") }.flow().toList()
        val totals = db.sql(
            """SELECT reconciliation_id, result, count(*) AS n, coalesce(sum(sale_amount), 0)::numeric(20,2) AS sold, coalesce(sum(bank_amount), 0)::numeric(20,2) AS reported, count(*) FILTER (WHERE explanation IS NULL) AS unexplained
               FROM reconciliation_item WHERE tenant_id = :tenant AND reconciliation_id = ANY(:ids) GROUP BY reconciliation_id, result""",
        ).bind("tenant", tenantId).bindIds("ids", found.map { it.first.id }.toSet()).map { r ->
            val result = MatchResult.valueOf(r.text("result"))
            r.uuid("reconciliation_id") to ResultTotals(result, r.long("n"), r.decimal("sold"), r.decimal("reported"), if (result.differs) r.long("unexplained") else 0)
        }.flow().toList().groupBy({ it.first }, { it.second })
        return found.map { (r, institution) -> ReconciliationView(r, institution, totals[r.id].orEmpty().sortedBy { it.result }) }
    }

    override suspend fun lock(tenantId: UUID, id: UUID): Reconciliation? =
        db.sql("SELECT * FROM reconciliation WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toReconciliation() }.awaitSingleOrNull()

    override suspend fun delete(tenantId: UUID, id: UUID) {
        for (sql in listOf("DELETE FROM reconciliation_item WHERE tenant_id = :tenant AND reconciliation_id = :id", "DELETE FROM reconciliation WHERE tenant_id = :tenant AND id = :id")) db.sql(sql).bind("tenant", tenantId).bind("id", id).await()
    }

    override suspend fun insert(tenantId: UUID, reconciliation: Reconciliation) = db.sql(
        "INSERT INTO reconciliation (id, tenant_id, institution_id, first_day, last_day, calculated_at, created_by) VALUES (:id, :tenant, :institution, :first, :last, :at, :by)",
    ).bind("id", reconciliation.id).bind("tenant", tenantId).bindOrNull("institution", reconciliation.institutionId).bind("first", reconciliation.firstDay).bind("last", reconciliation.lastDay)
        .bind("at", reconciliation.calculatedAt.utc()).bind("by", reconciliation.createdBy).await()

    override suspend fun update(tenantId: UUID, reconciliation: Reconciliation) = db.sql(
        "UPDATE reconciliation SET calculated_at = :calculated, note = :note, closed_at = :closed, closed_by = :by, version = version + 1 WHERE tenant_id = :tenant AND id = :id",
    ).bind("calculated", reconciliation.calculatedAt.utc()).bindOrNull("note", reconciliation.note).bindOrNull<OffsetDateTime>("closed", reconciliation.closedAt?.utc()).bindOrNull("by", reconciliation.closedBy)
        .bind("tenant", tenantId).bind("id", reconciliation.id).await()

    override suspend fun replaceItems(tenantId: UUID, id: UUID, items: List<ReconciledItem>) {
        val rows = items.map {
            mapOf("item_key" to it.key, "result" to it.result, "reference" to it.reference, "sale_id" to it.saleId, "operation_id" to it.operationId, "sale_amount" to it.saleAmount, "bank_amount" to it.bankAmount, "detail" to it.detail)
        }
        val kept = db.sql("SELECT * FROM reconciliation_item WHERE tenant_id = :tenant AND reconciliation_id = :id AND explanation IS NOT NULL").bind("tenant", tenantId).bind("id", id).map { r -> r.toItem() }.flow().toList()
        db.sql("DELETE FROM reconciliation_item WHERE tenant_id = :tenant AND reconciliation_id = :id").bind("tenant", tenantId).bind("id", id).await()
        db.sql(
            """INSERT INTO reconciliation_item (tenant_id, reconciliation_id, item_key, result, reference, sale_id, operation_id, sale_amount, bank_amount, detail)
               SELECT :tenant, :id, r.* FROM jsonb_to_recordset(:rows) AS r(item_key uuid, result text, reference text, sale_id uuid, operation_id uuid, sale_amount numeric, bank_amount numeric, detail text)""",
        ).bind("tenant", tenantId).bind("id", id).bind("rows", mapper.toJson(rows)).await()
        // La explicación vale mientras diga lo mismo sobre lo mismo: si cambió el resultado o su detalle, hay que volver a mirarlo.
        val now = items.associateBy { it.key }
        kept.filter { k -> now[k.key]?.let { it.result == k.result && it.detail == k.detail } == true }.forEach { explain(tenantId, id, it.key, it.explanation!!, it.explainedBy!!, it.explainedAt!!) }
    }

    override suspend fun items(tenantId: UUID, id: UUID, result: MatchResult?, after: UUID?, limit: Int): List<ReconciledItem> = db.sql(
        """SELECT * FROM reconciliation_item WHERE tenant_id = :tenant AND reconciliation_id = :id AND (:result::text IS NULL OR result = :result) AND (:after::uuid IS NULL OR item_key > :after) ORDER BY item_key LIMIT :limit""",
    ).bind("tenant", tenantId).bind("id", id).bindOrNull("result", result?.name).bindOrNull("after", after).bind("limit", limit).map { r -> r.toItem() }.flow().toList()

    override suspend fun explain(tenantId: UUID, id: UUID, key: UUID, text: String, by: String, at: Instant): Boolean = db.sql(
        """UPDATE reconciliation_item SET explanation = :text, explained_by = :by, explained_at = :at
           WHERE tenant_id = :tenant AND reconciliation_id = :id AND item_key = :key AND result NOT IN ('MATCHED','PENDING')""",
    ).bind("text", text).bind("by", by).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).bind("key", key).fetch().awaitRowsUpdated() == 1L

    override suspend fun bankSide(tenantId: UUID, institutionId: UUID?, saleIds: Set<UUID>, references: Set<String>, first: LocalDate, last: LocalDate, limit: Int): List<BankSide> = db.sql(
        """SELECT o.id, o.sale_id, o.reference, o.amount, coalesce(s.name, o.bank_text) AS status, s.plan AS status_plan FROM bank_operation o LEFT JOIN operation_status s ON s.tenant_id = o.tenant_id AND s.id = o.status_id
           WHERE o.tenant_id = :tenant AND o.institution_id IS NOT DISTINCT FROM :institution::uuid
           AND (o.sale_id = ANY(:sales) OR (o.sale_id IS NULL AND (o.reference = ANY(:references) OR o.reported_on BETWEEN :first AND :last))) ORDER BY o.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindOrNull("institution", institutionId).bindIds("sales", saleIds).bind("references", references.toTypedArray()).bind("first", first).bind("last", last).bind("limit", limit).map { r ->
        val plan = r.get("status_plan", Json::class.java)?.let { mapper.readValue<StatusPlan>(it.asString()) }
        BankSide(r.uuid("id"), r.uuidOrNull("sale_id"), r.text("reference"), r.decimalOrNull("amount"), r.textOrNull("status"), plan?.commercial)
    }.flow().toList()

    private fun Readable.toReconciliation() = Reconciliation(
        uuid("id"), uuidOrNull("institution_id"), date("first_day"), date("last_day"), instant("calculated_at"), text("created_by"), textOrNull("note"), instantOrNull("closed_at"), textOrNull("closed_by"), long("version"),
    )
    private fun Readable.toItem() = ReconciledItem(
        uuid("item_key"), MatchResult.valueOf(text("result")), textOrNull("reference"), uuidOrNull("sale_id"), uuidOrNull("operation_id"), decimalOrNull("sale_amount"), decimalOrNull("bank_amount"), textOrNull("detail"),
        textOrNull("explanation"), textOrNull("explained_by"), instantOrNull("explained_at"),
    )
}
