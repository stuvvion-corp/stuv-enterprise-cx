package org.stuvvion.cx.revenue.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.revenue.application.AdjustmentView
import org.stuvvion.cx.revenue.application.BatchView
import org.stuvvion.cx.revenue.application.BillingRepository
import org.stuvvion.cx.revenue.application.ConceptTotal
import org.stuvvion.cx.revenue.application.ContractRepository
import org.stuvvion.cx.revenue.application.ContractSum
import org.stuvvion.cx.revenue.application.ContractView
import org.stuvvion.cx.revenue.application.DisputeView
import org.stuvvion.cx.revenue.application.LedgerRepository
import org.stuvvion.cx.revenue.application.LineFilter
import org.stuvvion.cx.revenue.application.LineView
import org.stuvvion.cx.revenue.application.ObstacleCount
import org.stuvvion.cx.revenue.application.Reach
import org.stuvvion.cx.revenue.application.RevenueSummary
import org.stuvvion.cx.revenue.application.StatusSum
import org.stuvvion.cx.revenue.application.UnbilledOperation
import org.stuvvion.cx.revenue.domain.Adjustment
import org.stuvvion.cx.revenue.domain.Batch
import org.stuvvion.cx.revenue.domain.BatchStatus
import org.stuvvion.cx.revenue.domain.Contract
import org.stuvvion.cx.revenue.domain.ContractPlan
import org.stuvvion.cx.revenue.domain.ContractTerms
import org.stuvvion.cx.revenue.domain.ContractVersion
import org.stuvvion.cx.revenue.domain.Dispute
import org.stuvvion.cx.revenue.domain.Invoice
import org.stuvvion.cx.revenue.domain.LineKind
import org.stuvvion.cx.revenue.domain.LineStatus
import org.stuvvion.cx.revenue.domain.NetCharge
import org.stuvvion.cx.revenue.domain.Obstacle
import org.stuvvion.cx.revenue.domain.Payment
import org.stuvvion.cx.revenue.domain.PaymentKind
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.revenue.domain.VersionStatus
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

private fun Readable.decimalOrNull(name: String): BigDecimal? = get(name, BigDecimal::class.java)
private fun Readable.date(name: String): LocalDate = dateOrNull(name)!!
/** El texto buscado, sin que sus comodines cuenten como tales. */
private fun literal(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
/** Lo mismo que [Reach.sees], en la consulta. */
private fun reached(column: String) = "(($column IS NULL AND :staff) OR ($column IS NOT NULL AND (:scope_all OR $column = ANY(:scope_ids))))"
private fun Query.bindReach(reach: Reach) = bindScope(reach.scope).bind("staff", reach.staff)
private const val SHARED = "('APPROVED','INVOICED','PAID')"

@Repository
class R2dbcContractRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : ContractRepository {
    override suspend fun all(tenantId: UUID, reach: Reach, today: LocalDate): List<ContractView> {
        val contracts = db.sql(
            """SELECT c.*, i.name AS institution_name FROM contract c LEFT JOIN institution i ON i.tenant_id = c.tenant_id AND i.id = c.institution_id WHERE c.tenant_id = :tenant AND ${reached("c.institution_id")}
               AND (:staff OR EXISTS (SELECT 1 FROM contract_version v WHERE v.tenant_id = c.tenant_id AND v.contract_id = c.id AND v.status = 'PUBLISHED')) ORDER BY lower(i.name) NULLS FIRST, lower(c.code)""",
        ).bind("tenant", tenantId).bindReach(reach).map { r -> r.toContract() to r.textOrNull("institution_name") }.flow().toList()
        val versions = db.sql("SELECT * FROM contract_version WHERE tenant_id = :tenant AND status IN ('DRAFT','PUBLISHED')").bind("tenant", tenantId).map { r -> r.uuid("contract_id") to r.toVersion() }.flow().toList()
            .groupBy({ it.first }, { it.second })
        return contracts.map { (contract, institution) ->
            val own = versions[contract.id].orEmpty()
            val terms = ContractTerms(contract.id, contract.institutionId, own.filter { it.status == VersionStatus.PUBLISHED })
            // Si ninguna rige hoy, la próxima en regir o la última que rigió.
            ContractView(contract, institution, terms.on(today) ?: terms.versions.firstOrNull { it.effectiveOn > today } ?: terms.versions.lastOrNull(), own.find { it.status == VersionStatus.DRAFT })
        }
    }

    override suspend fun find(tenantId: UUID, id: UUID): Contract? = db.sql("SELECT * FROM contract WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toContract() }.awaitSingleOrNull()

    override suspend fun versions(tenantId: UUID, id: UUID): List<ContractVersion> =
        db.sql("SELECT * FROM contract_version WHERE tenant_id = :tenant AND contract_id = :id ORDER BY number").bind("tenant", tenantId).bind("id", id).map { r -> r.toVersion() }.flow().toList()

    override suspend fun insert(tenantId: UUID, contract: Contract) = db.sql("INSERT INTO contract (id, tenant_id, institution_id, code, name) VALUES (:id, :tenant, :institution, :code, :name)")
        .bind("id", contract.id).bind("tenant", tenantId).bindOrNull("institution", contract.institutionId).bind("code", contract.code).bind("name", contract.name).await()

    override suspend fun update(tenantId: UUID, contract: Contract): Boolean = db.sql("UPDATE contract SET code = :code, name = :name, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
        .bind("code", contract.code).bind("name", contract.name).bind("tenant", tenantId).bind("id", contract.id).bind("version", contract.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun insert(tenantId: UUID, contractId: UUID, version: ContractVersion) = db.sql(
        "INSERT INTO contract_version (tenant_id, contract_id, number, effective_on, plan, status, created_by, created_email, created_at) VALUES (:tenant, :contract, :number, :effective, :plan, :status, :by, :email, :at)",
    ).bind("tenant", tenantId).bind("contract", contractId).bindContent(version).await()

    override suspend fun update(tenantId: UUID, contractId: UUID, version: ContractVersion) = db.sql(
        """UPDATE contract_version SET effective_on = :effective, plan = :plan, status = :status, created_by = :by, created_email = :email, created_at = :at, decided_email = :decided, decided_at = :decided_at
           WHERE tenant_id = :tenant AND contract_id = :contract AND number = :number AND status = 'DRAFT'""",
    ).bindOrNull("decided", version.decidedEmail).bindOrNull<OffsetDateTime>("decided_at", version.decidedAt?.utc()).bind("tenant", tenantId).bind("contract", contractId).bindContent(version).await()

    override suspend fun published(tenantId: UUID): List<ContractTerms> =
        db.sql("SELECT v.*, c.institution_id FROM contract_version v JOIN contract c ON c.tenant_id = v.tenant_id AND c.id = v.contract_id WHERE v.tenant_id = :tenant AND v.status = 'PUBLISHED'").bind("tenant", tenantId)
            .map { r -> Triple(r.uuid("contract_id"), r.uuidOrNull("institution_id"), r.toVersion()) }.flow().toList().groupBy({ it.first to it.second }, { it.third }).map { (key, versions) -> ContractTerms(key.first, key.second, versions) }

    private fun Query.bindContent(v: ContractVersion) = bind("number", v.number).bind("effective", v.effectiveOn).bind("plan", mapper.toJson(v.plan)).bind("status", v.status.name).bind("by", v.createdBy!!)
        .bind("email", v.createdEmail).bind("at", v.createdAt.utc())

    private fun Readable.toContract() = Contract(uuid("id"), uuidOrNull("institution_id"), text("code"), text("name"), long("version"))
    private fun Readable.toVersion() = ContractVersion(
        int("number"), date("effective_on"), mapper.readValue<ContractPlan>(get("plan", Json::class.java)!!.asString()), VersionStatus.valueOf(text("status")), uuid("created_by"), text("created_email"), instant("created_at"),
        textOrNull("decided_email"), instantOrNull("decided_at"),
    )
}

/** Hay una conciliación cerrada que ya vio lo que CX supo al anotar el movimiento, o no hace falta. */
private const val RECONCILED = """(l.waits_since IS NULL OR EXISTS (SELECT 1 FROM reconciliation_item k JOIN reconciliation r ON r.tenant_id = k.tenant_id AND r.id = k.reconciliation_id
    WHERE k.tenant_id = l.tenant_id AND k.operation_id = l.operation_id AND r.closed_at IS NOT NULL AND r.calculated_at >= l.waits_since))"""
private const val DISPUTED = "EXISTS (SELECT 1 FROM revenue_dispute d WHERE d.tenant_id = l.tenant_id AND d.line_id = l.id AND d.closed_at IS NULL)"
private const val STATUS = """CASE WHEN b.status = 'CANCELLED' THEN 'VOID' WHEN b.status = 'DRAFT' THEN 'IN_DRAFT' WHEN b.id IS NOT NULL AND $DISPUTED THEN 'DISPUTED' WHEN b.id IS NOT NULL THEN b.status
    WHEN $RECONCILED THEN 'ELIGIBLE' ELSE 'PENDING_RECONCILIATION' END"""

@Repository
class R2dbcLedgerRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : LedgerRepository {
    override suspend fun lock(tenantId: UUID) { db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "revenue:$tenantId").fetch().awaitRowsUpdated() }
    override suspend fun tryLock(tenantId: UUID): Boolean = db.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:key, 0)) AS locked").bind("key", "revenue:$tenantId").map { r -> r.bool("locked") }.awaitOne()

    // ---- evaluación ----
    override suspend fun tenantsWithUnrated(): List<UUID> = search.withWork("tenants_with_unrated_operations()")

    override suspend fun takeUnrated(tenantId: UUID, limit: Int): Set<UUID> = db.sql(
        """DELETE FROM revenue_queue WHERE tenant_id = :tenant AND operation_id IN (SELECT q.operation_id FROM revenue_queue q WHERE q.tenant_id = :tenant ORDER BY q.operation_id LIMIT :limit FOR UPDATE SKIP LOCKED) RETURNING operation_id""",
    ).bind("tenant", tenantId).bind("limit", limit).map { r -> r.uuid("operation_id") }.flow().toList().toSet()

    override suspend fun queueInstitution(tenantId: UUID, institutionId: UUID?) =
        db.sql("INSERT INTO revenue_queue (tenant_id, operation_id) SELECT o.tenant_id, o.id FROM bank_operation o WHERE o.tenant_id = :tenant AND o.institution_id IS NOT DISTINCT FROM :institution::uuid ORDER BY o.id ON CONFLICT DO NOTHING")
            .bind("tenant", tenantId).bindOrNull("institution", institutionId).await()

    override suspend fun queueSale(tenantId: UUID, saleId: UUID) =
        db.sql("INSERT INTO revenue_queue (tenant_id, operation_id) SELECT o.tenant_id, o.id FROM bank_operation o WHERE o.tenant_id = :tenant AND o.sale_id = :sale ON CONFLICT DO NOTHING").bind("tenant", tenantId).bind("sale", saleId).await()

    override suspend fun saveRatings(tenantId: UUID, obstacles: Map<UUID, Obstacle?>, at: Instant) {
        if (obstacles.isEmpty()) return
        db.sql(
            """INSERT INTO revenue_operation (tenant_id, operation_id, obstacle, rated_at) SELECT :tenant, r.id, r.obstacle, :at FROM jsonb_to_recordset(:rows) AS r(id uuid, obstacle text)
               ON CONFLICT (tenant_id, operation_id) DO UPDATE SET obstacle = excluded.obstacle, rated_at = excluded.rated_at""",
        ).bind("tenant", tenantId).bind("at", at.utc()).bind("rows", mapper.toJson(obstacles.map { (id, obstacle) -> mapOf("id" to id, "obstacle" to obstacle) })).await()
    }

    override suspend fun operationsOf(tenantId: UUID, institutionId: UUID?, after: UUID?, limit: Int): List<UUID> = db.sql(
        """SELECT o.id FROM bank_operation o WHERE o.tenant_id = :tenant AND o.institution_id IS NOT DISTINCT FROM :institution::uuid AND (:after::uuid IS NULL OR o.id > :after) ORDER BY o.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindOrNull("institution", institutionId).bindOrNull("after", after).bind("limit", limit).map { r -> r.uuid("id") }.flow().toList()

    override suspend fun belongs(tenantId: UUID, operationId: UUID, institutionId: UUID?): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM bank_operation WHERE tenant_id = :tenant AND id = :id AND institution_id IS NOT DISTINCT FROM :institution::uuid) AS found")
            .bind("tenant", tenantId).bind("id", operationId).bindOrNull("institution", institutionId).map { r -> r.bool("found") }.awaitOne()

    // ---- libro ----
    override suspend fun posted(tenantId: UUID, operationIds: Set<UUID>): List<RevenueLine> =
        db.sql("SELECT l.* FROM revenue_line l WHERE l.tenant_id = :tenant AND l.operation_id = ANY(:ids) ORDER BY l.seq").bind("tenant", tenantId).bind("ids", operationIds.toTypedArray()).map { r -> r.toLine() }.flow().toList()

    override suspend fun append(tenantId: UUID, lines: List<RevenueLine>) {
        if (lines.isEmpty()) return
        val rows = lines.map {
            mapOf(
                "id" to it.id, "contract_id" to it.contractId, "contract_version" to it.contractVersion, "rule_key" to it.ruleKey, "operation_id" to it.operationId, "kind" to it.kind, "concept" to it.concept, "amount" to it.amount,
                "happened_on" to it.on.toString(), "waits_since" to it.waitsSince?.toString(), "posted_at" to it.postedAt.toString(), "posted_by" to it.by, "batch_id" to it.batchId, "parent_id" to it.parentId,
            )
        }
        db.sql(
            """INSERT INTO revenue_line (tenant_id, id, contract_id, contract_version, rule_key, operation_id, kind, concept, amount, happened_on, waits_since, posted_at, posted_by, batch_id, parent_id)
               SELECT :tenant, r.* FROM jsonb_to_recordset(:rows) AS r(id uuid, contract_id uuid, contract_version int, rule_key text, operation_id uuid, kind text, concept text, amount numeric, happened_on date, waits_since timestamptz,
               posted_at timestamptz, posted_by text, batch_id uuid, parent_id uuid)""",
        ).bind("tenant", tenantId).bind("rows", mapper.toJson(rows)).await()
    }

    override suspend fun find(tenantId: UUID, id: UUID): LineView? = db.sql("$VIEW WHERE l.tenant_id = :tenant AND l.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun page(tenantId: UUID, reach: Reach, filter: LineFilter, before: Long?, limit: Int): List<LineView> = db.sql(
        """SELECT * FROM ($VIEW WHERE l.tenant_id = :tenant AND ${reached("c.institution_id")} AND (:staff OR b.status IN $SHARED) AND (:contract::uuid IS NULL OR l.contract_id = :contract) AND (:batch::uuid IS NULL OR l.batch_id = :batch)
             AND (:operation::uuid IS NULL OR l.operation_id = :operation) AND (:search::text IS NULL OR o.reference LIKE :search OR l.concept ILIKE '%' || :search)
             AND (:from::date IS NULL OR l.happened_on >= :from) AND (:to::date IS NULL OR l.happened_on <= :to) AND (:before::bigint IS NULL OR l.seq < :before)) v
           WHERE (:status::text IS NULL OR v.line_status = :status) ORDER BY v.seq DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindReach(reach).bindOrNull("contract", filter.contractId).bindOrNull("batch", filter.batchId).bindOrNull("operation", filter.operationId).bindOrNull("search", filter.search?.let { literal(it) + "%" })
        .bindOrNull("from", filter.from).bindOrNull("to", filter.to).bindOrNull("before", before).bindOrNull("status", filter.status?.name).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun unbilled(tenantId: UUID, scope: InstitutionScope, obstacle: Obstacle?, after: UUID?, limit: Int): List<UnbilledOperation> = db.sql(
        """SELECT u.operation_id, u.obstacle, o.reference, o.product, o.amount, coalesce(s.name, o.bank_text) AS bank_status, i.name AS institution_name FROM revenue_operation u JOIN bank_operation o ON o.tenant_id = u.tenant_id AND o.id = u.operation_id
           LEFT JOIN operation_status s ON s.tenant_id = o.tenant_id AND s.id = o.status_id LEFT JOIN institution i ON i.tenant_id = o.tenant_id AND i.id = o.institution_id
           WHERE u.tenant_id = :tenant AND u.obstacle IS NOT NULL AND ${inScope("o.institution_id")} AND (:obstacle::text IS NULL OR u.obstacle = :obstacle) AND (:after::uuid IS NULL OR u.operation_id > :after)
           ORDER BY u.operation_id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("obstacle", obstacle?.name).bindOrNull("after", after).bind("limit", limit).map { r ->
        UnbilledOperation(r.uuid("operation_id"), r.text("reference"), r.textOrNull("product"), r.decimalOrNull("amount"), r.textOrNull("bank_status"), r.textOrNull("institution_name"), Obstacle.valueOf(r.text("obstacle")))
    }.flow().toList()

    override suspend fun summary(tenantId: UUID, scope: InstitutionScope, from: LocalDate?, to: LocalDate?, today: LocalDate): RevenueSummary {
        val statuses = db.sql("SELECT v.line_status, count(*) AS n, sum(v.amount)::numeric(20,2) AS total FROM ($VIEW WHERE l.tenant_id = :tenant AND ${inScope("c.institution_id")}) v WHERE v.line_status <> 'VOID' GROUP BY v.line_status")
            .bind("tenant", tenantId).bindScope(scope).map { r -> StatusSum(LineStatus.valueOf(r.text("line_status")), r.long("n"), r.decimal("total")) }.flow().toList().sortedBy { it.status }
        val obstacles = db.sql(
            """SELECT u.obstacle, count(*) AS n FROM revenue_operation u JOIN bank_operation o ON o.tenant_id = u.tenant_id AND o.id = u.operation_id
               WHERE u.tenant_id = :tenant AND u.obstacle IS NOT NULL AND ${inScope("o.institution_id")} GROUP BY u.obstacle""",
        ).bind("tenant", tenantId).bindScope(scope).map { r -> ObstacleCount(Obstacle.valueOf(r.text("obstacle")), r.long("n")) }.flow().toList().sortedBy { it.obstacle }
        val contracts = db.sql(
            """SELECT c.id, c.code, c.name, i.name AS institution_name, count(DISTINCT l.operation_id) FILTER (WHERE l.kind = 'CHARGE') AS operations, coalesce(sum(l.amount) FILTER (WHERE l.kind = 'CHARGE'), 0)::numeric(20,2) AS charged,
               coalesce(sum(l.amount) FILTER (WHERE l.kind IN ('REVERSAL','CORRECTION')), 0)::numeric(20,2) AS reversed, coalesce(sum(l.amount) FILTER (WHERE l.kind NOT IN ('CHARGE','REVERSAL','CORRECTION')), 0)::numeric(20,2) AS other, sum(l.amount)::numeric(20,2) AS net
               FROM revenue_line l JOIN contract c ON c.tenant_id = l.tenant_id AND c.id = l.contract_id LEFT JOIN institution i ON i.tenant_id = c.tenant_id AND i.id = c.institution_id
               LEFT JOIN billing_batch b ON b.tenant_id = l.tenant_id AND b.id = l.batch_id
               WHERE l.tenant_id = :tenant AND ${inScope("c.institution_id")} AND b.status IS DISTINCT FROM 'CANCELLED' AND (:from::date IS NULL OR l.happened_on >= :from) AND (:to::date IS NULL OR l.happened_on <= :to)
               GROUP BY c.id, c.code, c.name, i.name ORDER BY lower(i.name) NULLS FIRST, lower(c.code)""",
        ).bind("tenant", tenantId).bindScope(scope).bindOrNull("from", from).bindOrNull("to", to).map { r ->
            ContractSum(r.uuid("id"), r.text("code"), r.text("name"), r.textOrNull("institution_name"), r.long("operations"), r.decimal("charged"), r.decimal("reversed"), r.decimal("other"), r.decimal("net"))
        }.flow().toList()
        return db.sql(
            """SELECT (SELECT count(*) FROM revenue_dispute d JOIN revenue_line l ON l.tenant_id = d.tenant_id AND l.id = d.line_id JOIN contract c ON c.tenant_id = l.tenant_id AND c.id = l.contract_id
                 WHERE d.tenant_id = :tenant AND d.closed_at IS NULL AND ${inScope("c.institution_id")}) AS disputes,
               (SELECT count(*) FROM revenue_adjustment a JOIN contract c ON c.tenant_id = a.tenant_id AND c.id = a.contract_id WHERE a.tenant_id = :tenant AND a.closed_at IS NULL AND ${inScope("c.institution_id")}) AS adjustments,
               (SELECT coalesce(sum(b.invoice_total - (SELECT coalesce(sum(p.amount), 0) FROM billing_payment p WHERE p.tenant_id = b.tenant_id AND p.batch_id = b.id AND p.voided_at IS NULL)), 0)::numeric(20,2) FROM billing_batch b
                 JOIN contract c ON c.tenant_id = b.tenant_id AND c.id = b.contract_id WHERE b.tenant_id = :tenant AND b.status = 'INVOICED' AND b.invoice_total > 0 AND b.due_on < :today AND ${inScope("c.institution_id")}) AS overdue,
               (SELECT count(*) FROM revenue_queue q JOIN bank_operation o ON o.tenant_id = q.tenant_id AND o.id = q.operation_id WHERE q.tenant_id = :tenant AND ${inScope("o.institution_id")}) AS queued""",
        ).bind("tenant", tenantId).bindScope(scope).bind("today", today)
            .map { r -> RevenueSummary(statuses, obstacles, contracts, r.long("disputes"), r.long("adjustments"), r.decimal("overdue"), r.long("queued")) }.awaitOne()
    }

    // ---- lotes ----
    override suspend fun claim(tenantId: UUID, contractId: UUID, batchId: UUID, lastDay: LocalDate): Long =
        db.sql("UPDATE revenue_line l SET batch_id = :batch WHERE l.tenant_id = :tenant AND l.contract_id = :contract AND l.batch_id IS NULL AND l.happened_on <= :day AND $RECONCILED")
            .bind("batch", batchId).bind("tenant", tenantId).bind("contract", contractId).bind("day", lastDay).fetch().awaitRowsUpdated()

    override suspend fun release(tenantId: UUID, batchId: UUID, lineId: UUID?): Long = db.sql(
        """UPDATE revenue_line l SET batch_id = NULL WHERE l.tenant_id = :tenant AND l.batch_id = :batch AND l.kind <> 'BONUS'
           AND (:line::uuid IS NULL OR l.id = :line OR l.operation_id = (SELECT x.operation_id FROM revenue_line x WHERE x.tenant_id = :tenant AND x.id = :line AND x.batch_id = :batch))""",
    ).bind("tenant", tenantId).bind("batch", batchId).bindOrNull("line", lineId).fetch().awaitRowsUpdated()

    override suspend fun netCharges(tenantId: UUID, batchId: UUID): List<NetCharge> =
        db.sql("SELECT operation_id, rule_key, sum(amount) AS total FROM revenue_line WHERE tenant_id = :tenant AND batch_id = :batch AND operation_id IS NOT NULL AND rule_key IS NOT NULL GROUP BY operation_id, rule_key")
            .bind("tenant", tenantId).bind("batch", batchId).map { r -> NetCharge(r.uuid("operation_id"), r.text("rule_key"), r.decimal("total")) }.flow().toList()

    override suspend fun credited(tenantId: UUID, lineId: UUID): BigDecimal =
        db.sql("SELECT coalesce(sum(amount), 0)::numeric(16,2) AS total FROM revenue_line WHERE tenant_id = :tenant AND parent_id = :line").bind("tenant", tenantId).bind("line", lineId).map { r -> r.decimal("total") }.awaitOne()

    private fun Readable.toView() = LineView(toLine(), LineStatus.valueOf(text("line_status")), textOrNull("reference"), textOrNull("product"), text("contract_code"), get("batch_number", Long::class.javaObjectType))
    private fun Readable.toLine() = RevenueLine(
        uuid("id"), uuid("contract_id"), int("contract_version"), textOrNull("rule_key"), uuidOrNull("operation_id"), LineKind.valueOf(text("kind")), text("concept"), decimal("amount"), date("happened_on"), instantOrNull("waits_since"),
        instant("posted_at"), text("posted_by"), uuidOrNull("batch_id"), uuidOrNull("parent_id"), long("seq"),
    )

    private companion object {
        const val VIEW = """SELECT l.*, $STATUS AS line_status, o.reference, o.product, c.code AS contract_code, b.number AS batch_number FROM revenue_line l JOIN contract c ON c.tenant_id = l.tenant_id AND c.id = l.contract_id
            LEFT JOIN billing_batch b ON b.tenant_id = l.tenant_id AND b.id = l.batch_id LEFT JOIN bank_operation o ON o.tenant_id = l.tenant_id AND o.id = l.operation_id"""
    }
}

@Repository
class R2dbcBillingRepository(private val db: DatabaseClient) : BillingRepository {
    override suspend fun page(tenantId: UUID, reach: Reach, contractId: UUID?, status: BatchStatus?, before: Long?, limit: Int): List<BatchView> = db.sql(
        """$BATCH WHERE b.tenant_id = :tenant AND ${reached("c.institution_id")} AND (:staff OR b.status IN $SHARED) AND (:contract::uuid IS NULL OR b.contract_id = :contract) AND (:status::text IS NULL OR b.status = :status)
           AND (:before::bigint IS NULL OR b.number < :before) ORDER BY b.number DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindReach(reach).bindOrNull("contract", contractId).bindOrNull("status", status?.name).bindOrNull("before", before).bind("limit", limit).map { r -> r.toBatchView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): BatchView? = db.sql("$BATCH WHERE b.tenant_id = :tenant AND b.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toBatchView() }.awaitSingleOrNull()

    override suspend fun institutionOf(tenantId: UUID, contractId: UUID): UUID? =
        db.sql("SELECT id, institution_id FROM contract WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", contractId).map { r -> r.uuid("id") to r.uuidOrNull("institution_id") }.awaitOne().second

    override suspend fun concepts(tenantId: UUID, id: UUID): List<ConceptTotal> =
        db.sql("SELECT concept, count(*) AS n, sum(amount) AS total FROM revenue_line WHERE tenant_id = :tenant AND batch_id = :batch GROUP BY concept ORDER BY lower(concept)").bind("tenant", tenantId).bind("batch", id)
            .map { r -> ConceptTotal(r.text("concept"), r.long("n"), r.decimal("total")) }.flow().toList()

    override suspend fun nextNumber(tenantId: UUID): Long = db.sql("SELECT coalesce(max(number), 0) + 1 AS n FROM billing_batch WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> r.long("n") }.awaitOne()

    override suspend fun hasDraft(tenantId: UUID, contractId: UUID): Boolean = db.sql("SELECT EXISTS (SELECT 1 FROM billing_batch WHERE tenant_id = :tenant AND contract_id = :contract AND status = 'DRAFT') AS found")
        .bind("tenant", tenantId).bind("contract", contractId).map { r -> r.bool("found") }.awaitOne()

    override suspend fun insert(tenantId: UUID, batch: Batch) =
        db.sql("INSERT INTO billing_batch (id, tenant_id, contract_id, number, last_day, status, created_by, created_email, created_at) VALUES (:id, :tenant, :contract, :number, :day, :status, :by, :email, :at)")
            .bind("id", batch.id).bind("tenant", tenantId).bind("contract", batch.contractId).bind("number", batch.number).bind("day", batch.lastDay).bind("status", batch.status.name).bind("by", batch.createdBy!!)
            .bind("email", batch.createdEmail).bind("at", batch.createdAt.utc()).await()

    override suspend fun update(tenantId: UUID, batch: Batch): Boolean = db.sql(
        """UPDATE billing_batch SET status = :status, approved_email = :approved, approved_at = :approved_at, invoice_number = :invoice, issued_on = :issued, invoice_total = :total, due_on = :due, invoiced_by = :invoiced,
           closed_reason = :reason, closed_at = :closed, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("status", batch.status.name).bindOrNull("approved", batch.approvedEmail).bindOrNull<OffsetDateTime>("approved_at", batch.approvedAt?.utc()).bindOrNull("invoice", batch.invoice?.number)
        .bindOrNull("issued", batch.invoice?.issuedOn).bindOrNull("total", batch.invoice?.total).bindOrNull("due", batch.invoice?.dueOn).bindOrNull("invoiced", batch.invoice?.by).bindOrNull("reason", batch.closedReason)
        .bindOrNull<OffsetDateTime>("closed", batch.closedAt?.utc()).bind("tenant", tenantId).bind("id", batch.id).bind("version", batch.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun invoiceTaken(tenantId: UUID, number: String): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM billing_batch WHERE tenant_id = :tenant AND lower(invoice_number) = lower(:number)) AS found").bind("tenant", tenantId).bind("number", number).map { r -> r.bool("found") }.awaitOne()

    // ---- pagos ----
    override suspend fun payments(tenantId: UUID, batchId: UUID): List<Payment> =
        db.sql("SELECT * FROM billing_payment WHERE tenant_id = :tenant AND batch_id = :batch ORDER BY received_on, recorded_at").bind("tenant", tenantId).bind("batch", batchId).map { r ->
            Payment(
                r.uuid("id"), r.uuid("batch_id"), PaymentKind.valueOf(r.text("kind")), r.decimal("amount"), r.date("received_on"), r.textOrNull("reference"), r.instant("recorded_at"), r.text("recorded_by"),
                r.textOrNull("voided_reason"), r.instantOrNull("voided_at"), r.textOrNull("voided_by"),
            )
        }.flow().toList()

    override suspend fun insert(tenantId: UUID, payment: Payment) =
        db.sql("INSERT INTO billing_payment (id, tenant_id, batch_id, kind, amount, received_on, reference, recorded_at, recorded_by) VALUES (:id, :tenant, :batch, :kind, :amount, :day, :reference, :at, :by)")
            .bind("id", payment.id).bind("tenant", tenantId).bind("batch", payment.batchId).bind("kind", payment.kind.name).bind("amount", payment.amount).bind("day", payment.receivedOn).bindOrNull("reference", payment.reference)
            .bind("at", payment.recordedAt.utc()).bind("by", payment.by).await()

    override suspend fun void(tenantId: UUID, payment: Payment) = db.sql("UPDATE billing_payment SET voided_reason = :reason, voided_at = :at, voided_by = :by WHERE tenant_id = :tenant AND id = :id")
        .bind("reason", payment.voidedReason!!).bind("at", payment.voidedAt!!.utc()).bind("by", payment.voidedBy!!).bind("tenant", tenantId).bind("id", payment.id).await()

    // ---- ajustes ----
    override suspend fun adjustments(tenantId: UUID, scope: InstitutionScope, open: Boolean?, limit: Int): List<AdjustmentView> = db.sql(
        """SELECT a.*, c.code, o.reference FROM revenue_adjustment a JOIN contract c ON c.tenant_id = a.tenant_id AND c.id = a.contract_id LEFT JOIN bank_operation o ON o.tenant_id = a.tenant_id AND o.id = a.operation_id
           WHERE a.tenant_id = :tenant AND ${inScope("c.institution_id")} AND (:open::boolean IS NULL OR (a.closed_at IS NULL) = :open) ORDER BY a.closed_at IS NOT NULL, a.created_at DESC, a.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("open", open).bind("limit", limit).map { r -> AdjustmentView(r.toAdjustment(), r.text("code"), r.textOrNull("reference")) }.flow().toList()

    override suspend fun adjustment(tenantId: UUID, id: UUID): Adjustment? =
        db.sql("SELECT * FROM revenue_adjustment WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toAdjustment() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, adjustment: Adjustment) =
        db.sql("INSERT INTO revenue_adjustment (id, tenant_id, contract_id, operation_id, amount, reason, created_by, created_email, created_at) VALUES (:id, :tenant, :contract, :operation, :amount, :reason, :by, :email, :at)")
            .bind("id", adjustment.id).bind("tenant", tenantId).bind("contract", adjustment.contractId).bindOrNull("operation", adjustment.operationId).bind("amount", adjustment.amount).bind("reason", adjustment.reason)
            .bind("by", adjustment.createdBy!!).bind("email", adjustment.createdEmail).bind("at", adjustment.createdAt.utc()).await()

    override suspend fun close(tenantId: UUID, adjustment: Adjustment) = db.sql("UPDATE revenue_adjustment SET accepted = :accepted, note = :note, closed_at = :at, closed_by = :by WHERE tenant_id = :tenant AND id = :id")
        .bind("accepted", adjustment.accepted!!).bindOrNull("note", adjustment.note).bind("at", adjustment.closedAt!!.utc()).bind("by", adjustment.closedBy!!).bind("tenant", tenantId).bind("id", adjustment.id).await()

    // ---- objeciones ----
    override suspend fun disputes(tenantId: UUID, reach: Reach, open: Boolean?, batchId: UUID?, limit: Int): List<DisputeView> = db.sql(
        """SELECT d.*, l.concept, o.reference, b.number, b.id AS batch_id FROM revenue_dispute d JOIN revenue_line l ON l.tenant_id = d.tenant_id AND l.id = d.line_id JOIN contract c ON c.tenant_id = l.tenant_id AND c.id = l.contract_id
           LEFT JOIN billing_batch b ON b.tenant_id = l.tenant_id AND b.id = l.batch_id LEFT JOIN bank_operation o ON o.tenant_id = l.tenant_id AND o.id = l.operation_id
           WHERE d.tenant_id = :tenant AND ${reached("c.institution_id")} AND (:open::boolean IS NULL OR (d.closed_at IS NULL) = :open) AND (:batch::uuid IS NULL OR l.batch_id = :batch)
           ORDER BY d.closed_at IS NOT NULL, d.opened_at DESC, d.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindReach(reach).bindOrNull("open", open).bindOrNull("batch", batchId).bind("limit", limit)
        .map { r -> DisputeView(r.toDispute(), r.text("concept"), r.textOrNull("reference"), r.get("number", Long::class.javaObjectType), r.uuidOrNull("batch_id")) }.flow().toList()

    override suspend fun dispute(tenantId: UUID, id: UUID): Dispute? =
        db.sql("SELECT * FROM revenue_dispute WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toDispute() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, dispute: Dispute) =
        db.sql("INSERT INTO revenue_dispute (id, tenant_id, line_id, amount, reason, by_bank, opened_by, opened_at) VALUES (:id, :tenant, :line, :amount, :reason, :bank, :by, :at)")
            .bind("id", dispute.id).bind("tenant", tenantId).bind("line", dispute.lineId).bind("amount", dispute.amount).bind("reason", dispute.reason).bind("bank", dispute.byBank).bind("by", dispute.openedBy)
            .bind("at", dispute.openedAt.utc()).await()

    override suspend fun close(tenantId: UUID, dispute: Dispute) = db.sql("UPDATE revenue_dispute SET credited = :credited, note = :note, closed_at = :at, closed_by = :by WHERE tenant_id = :tenant AND id = :id")
        .bind("credited", dispute.credited!!).bind("note", dispute.note!!).bind("at", dispute.closedAt!!.utc()).bind("by", dispute.closedBy!!).bind("tenant", tenantId).bind("id", dispute.id).await()

    private fun Readable.toBatchView() = BatchView(
        Batch(
            uuid("id"), uuid("contract_id"), long("number"), date("last_day"), BatchStatus.valueOf(text("status")), uuid("created_by"), text("created_email"), instant("created_at"), textOrNull("approved_email"), instantOrNull("approved_at"),
            textOrNull("invoice_number")?.let { Invoice(it, date("issued_on"), decimal("invoice_total"), date("due_on"), text("invoiced_by")) }, textOrNull("closed_reason"), instantOrNull("closed_at"), long("version"),
        ),
        text("contract_code"), text("contract_name"), textOrNull("institution_name"), long("line_count"), decimal("total"), decimal("paid"), long("open_disputes"),
    )
    private fun Readable.toAdjustment() = Adjustment(
        uuid("id"), uuid("contract_id"), uuidOrNull("operation_id"), decimal("amount"), text("reason"), uuid("created_by"), text("created_email"), instant("created_at"), get("accepted", Boolean::class.javaObjectType), textOrNull("note"),
        instantOrNull("closed_at"), textOrNull("closed_by"),
    )
    private fun Readable.toDispute() = Dispute(
        uuid("id"), uuid("line_id"), decimal("amount"), text("reason"), bool("by_bank"), text("opened_by"), instant("opened_at"), decimalOrNull("credited"), textOrNull("note"), instantOrNull("closed_at"), textOrNull("closed_by"),
    )

    private companion object {
        const val BATCH = """SELECT b.*, c.code AS contract_code, c.name AS contract_name, i.name AS institution_name, t.line_count, t.total, t.open_disputes,
            (SELECT coalesce(sum(p.amount), 0)::numeric(16,2) FROM billing_payment p WHERE p.tenant_id = b.tenant_id AND p.batch_id = b.id AND p.voided_at IS NULL) AS paid
            FROM billing_batch b JOIN contract c ON c.tenant_id = b.tenant_id AND c.id = b.contract_id LEFT JOIN institution i ON i.tenant_id = c.tenant_id AND i.id = c.institution_id
            CROSS JOIN LATERAL (SELECT count(*) AS line_count, coalesce(sum(l.amount), 0)::numeric(20,2) AS total, count(*) FILTER (WHERE EXISTS (SELECT 1 FROM revenue_dispute d WHERE d.tenant_id = l.tenant_id AND d.line_id = l.id
              AND d.closed_at IS NULL)) AS open_disputes FROM revenue_line l WHERE l.tenant_id = b.tenant_id AND l.batch_id = b.id) t"""
    }
}
