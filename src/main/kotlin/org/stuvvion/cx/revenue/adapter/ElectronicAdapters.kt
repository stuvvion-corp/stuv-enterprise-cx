package org.stuvvion.cx.revenue.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import org.stuvvion.cx.revenue.application.ContractBilling
import org.stuvvion.cx.revenue.application.DocumentFile
import org.stuvvion.cx.revenue.application.ElectronicCourier
import org.stuvvion.cx.revenue.application.ElectronicInvoicingService
import org.stuvvion.cx.revenue.application.ElectronicIssuer
import org.stuvvion.cx.revenue.application.ElectronicRepository
import org.stuvvion.cx.revenue.application.InvoicingAccount
import org.stuvvion.cx.revenue.application.Issue
import org.stuvvion.cx.revenue.application.PostedInvoice
import org.stuvvion.cx.revenue.application.PostedPayment
import org.stuvvion.cx.revenue.application.SettlementView
import org.stuvvion.cx.revenue.application.StoredSettlement
import org.stuvvion.cx.revenue.domain.BillingData
import org.stuvvion.cx.revenue.domain.DocumentKind
import org.stuvvion.cx.revenue.domain.ElectronicDocument
import org.stuvvion.cx.revenue.domain.ElectronicStatus
import org.stuvvion.cx.revenue.domain.Invoice
import org.stuvvion.cx.revenue.domain.LedgerAccounts
import org.stuvvion.cx.revenue.domain.Payment
import org.stuvvion.cx.revenue.domain.PaymentKind
import org.stuvvion.cx.revenue.domain.SettledRow
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.adapter.ProviderReply
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.attachment
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.bytes
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.joined
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

/** STUVVION Facturación por su API. La clave de API es de la empresa que factura. */
class StuvvionInvoicing(private val http: ProviderHttp, private val mapper: JsonMapper, url: String) : ElectronicIssuer {
    private val base = url.trimEnd('/') + "/api/v1"

    override suspend fun issue(key: String, document: ElectronicDocument): Issue {
        val e = document.emission
        val buyer = mapOf("idType" to e.buyer.idType.code, "id" to e.buyer.number, "name" to e.buyer.name, "address" to e.buyer.address, "email" to e.buyer.email)
        val lines = e.lines.map { mapOf("mainCode" to it.code, "description" to it.description, "quantity" to 1, "unitPrice" to it.price, "discount" to it.discount, "vat" to e.buyer.vat.name) }
        val (path, body) = if (document.kind == DocumentKind.INVOICE) "/invoices" to mapOf(
            "emissionPointId" to e.emissionPointId, "issueDate" to e.issuedOn, "buyer" to buyer, "lines" to lines, "payments" to listOf(mapOf("method" to e.buyer.paymentMethod, "total" to e.total, "term" to e.termDays, "termUnit" to "dias")), "additionalInfo" to e.info,
        ) else "/credit-notes" to mapOf(
            "emissionPointId" to e.emissionPointId,
            "data" to mapOf("issueDate" to e.issuedOn, "buyer" to buyer, "support" to mapOf("docCode" to "01", "number" to e.support!!.number, "issueDate" to e.support.issuedOn), "reason" to e.reason, "lines" to lines, "additionalInfo" to e.info),
        )
        return asked { http.send(HttpMethod.POST, base + path, "Bearer $key", MediaType.APPLICATION_JSON, mapper.writeValueAsBytes(body), headers = mapOf("Idempotency-Key" to document.id.toString(), "X-Correlation-Id" to document.id.toString()), seconds = 30) }
    }

    override suspend fun check(key: String, document: ElectronicDocument): Issue = asked(checking = true) { http.send(HttpMethod.GET, "$base/invoices/${document.externalId}", "Bearer $key") }

    override suspend fun download(key: String, externalId: UUID, file: DocumentFile): ByteArray {
        val path = if (file == DocumentFile.PDF) "ride.pdf" else "xml?kind=XML_AUTHORIZED"
        val reply = reached { http.send(HttpMethod.GET, "$base/invoices/$externalId/$path", "Bearer $key", seconds = 30) }
        return if (reply.ok) reply.body else throw ConflictException("El facturador no entregó el archivo: ${reason(reply)}")
    }

    override suspend fun mail(key: String, externalId: UUID, to: String?) {
        val reply = reached { http.send(HttpMethod.POST, "$base/invoices/$externalId/email", "Bearer $key", MediaType.APPLICATION_JSON, mapper.writeValueAsBytes(mapOf("to" to to))) }
        if (!reply.ok) throw ConflictException("El facturador no envió el correo: ${reason(reply)}")
    }

    private suspend fun reached(call: suspend () -> ProviderReply) = try { call() } catch (e: CancellationException) { throw e } catch (_: Exception) { throw ConflictException("El facturador no responde. Vuelve a intentarlo en unos minutos.") }

    /** [checking]: el comprobante ya existe allí, así que un error al preguntar nunca es un rechazo. */
    private suspend fun asked(checking: Boolean = false, call: suspend () -> ProviderReply): Issue {
        val reply = try { call() } catch (e: CancellationException) { throw e } catch (e: Exception) { return Issue.Unknown("El facturador no responde (${e.javaClass.simpleName})") }
        if (!reply.ok) return reason(reply).let { if (checking || reply.passing || reply.status in RETRY) Issue.Unknown(it) else Issue.Refused(null, it) }
        return try { read(mapper.readTree(reply.body)) } catch (_: Exception) { Issue.Unknown("El facturador contestó algo que no se entiende") }
    }

    private fun read(d: JsonNode): Issue {
        val id = UUID.fromString(d["id"].stringValue())
        val key = d["accessKey"].stringValue()
        require(ACCESS_KEY.matches(key))
        // Dentro de la clave de acceso: fecha, tipo, RUC, ambiente, establecimiento, punto de emisión y secuencial.
        val number = "${key.substring(24, 27)}-${key.substring(27, 30)}-${key.substring(30, 39)}"
        val error = d["lastError"]?.takeIf { it.isString }?.stringValue()
        return when (d["state"].stringValue()) {
            "AUTHORIZED" -> Issue.Authorized(id, number, key, d["authorizedAt"]?.takeIf { it.isString }?.let { Instant.parse(it.stringValue()) } ?: Instant.now(), d["total"].asString().toBigDecimal(), d["environment"].intValue() != PRODUCTION)
            in REFUSED -> Issue.Refused(id, error ?: "El SRI no lo autorizó")
            else -> Issue.Underway(id, number, key, error)
        }
    }

    private fun reason(reply: ProviderReply): String {
        val body = runCatching { mapper.readTree(reply.body) }.getOrNull()
        val detail = body?.let { b -> listOf("detail", "message", "title").firstNotNullOfOrNull { b[it]?.takeIf { n -> n.isString }?.stringValue() } }
        val errors = body?.get("errors")?.takeIf { it.isArray }?.toList()?.map { if (it.isString) it.stringValue() else it.toString() }.orEmpty()
        val known = when (reply.status) { 401, 403 -> "La clave de API no vale o no tiene permiso"; 402 -> "El plan de facturación no permite más comprobantes"; else -> null }
        return listOfNotNull(known, detail, errors.joinToString("; ").ifEmpty { null }).distinct().joinToString(". ").ifEmpty { "El facturador respondió ${reply.status}" }.take(500)
    }

    private companion object {
        const val PRODUCTION = 2
        val ACCESS_KEY = Regex("[0-9]{49}")
        val REFUSED = setOf("NOT_AUTHORIZED", "RETURNED", "VALIDATION_FAILED", "FAILED")
        /** Lo arregla una persona sin cambiar el comprobante: la clave o el plan. */
        val RETRY = setOf(401, 402, 403)
    }
}

@Repository
class R2dbcElectronicRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : ElectronicRepository {
    override suspend fun account(tenantId: UUID): InvoicingAccount? = db.sql("SELECT * FROM invoicing_account WHERE tenant_id = :tenant").bind("tenant", tenantId)
        .map { r -> InvoicingAccount(r.uuid("id"), r.uuidOrNull("emission_point_id"), r.bytes("secret"), r.json<LedgerAccounts>("accounts"), r.long("version")) }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, account: InvoicingAccount) =
        db.sql("INSERT INTO invoicing_account (tenant_id, id, emission_point_id, secret, accounts) VALUES (:tenant, :id, :point, :secret, :accounts)").bind("tenant", tenantId).bind("id", account.id).bindAccount(account).await()

    override suspend fun update(tenantId: UUID, account: InvoicingAccount): Boolean =
        db.sql("UPDATE invoicing_account SET emission_point_id = :point, secret = :secret, accounts = :accounts, version = version + 1 WHERE tenant_id = :tenant AND version = :version").bind("tenant", tenantId).bindAccount(account)
            .bind("version", account.version).fetch().awaitRowsUpdated() == 1L

    private fun DatabaseClient.GenericExecuteSpec.bindAccount(a: InvoicingAccount) = bindOrNull("point", a.emissionPointId).bindOrNull<ByteBuffer>("secret", a.secret?.let(ByteBuffer::wrap)).bind("accounts", mapper.toJson(a.accounts))

    override suspend fun billing(tenantId: UUID, contractId: UUID): ContractBilling? = db.sql("SELECT data, version FROM contract_billing WHERE tenant_id = :tenant AND contract_id = :contract").bind("tenant", tenantId).bind("contract", contractId)
        .map { r -> ContractBilling(r.json<BillingData>("data"), r.long("version")) }.awaitSingleOrNull()

    override suspend fun saveBilling(tenantId: UUID, contractId: UUID, data: BillingData, version: Long): Boolean = db.sql(
        if (version == 0L) "INSERT INTO contract_billing (tenant_id, contract_id, data) SELECT :tenant, :contract, :data WHERE :version = 0 ON CONFLICT DO NOTHING"
        else "UPDATE contract_billing SET data = :data, version = version + 1 WHERE tenant_id = :tenant AND contract_id = :contract AND version = :version",
    ).bind("tenant", tenantId).bind("contract", contractId).bind("data", mapper.toJson(data)).bind("version", version).fetch().awaitRowsUpdated() == 1L

    // ---- comprobantes ----
    override suspend fun documents(tenantId: UUID, batchId: UUID): List<ElectronicDocument> =
        db.sql("SELECT * FROM electronic_document WHERE tenant_id = :tenant AND batch_id = :batch ORDER BY created_at DESC").bind("tenant", tenantId).bind("batch", batchId).map { r -> r.toDocument() }.flow().toList()
    override suspend fun document(tenantId: UUID, id: UUID): ElectronicDocument? = db.sql("SELECT * FROM electronic_document WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toDocument() }.awaitSingleOrNull()
    override suspend fun underway(tenantId: UUID, batchId: UUID): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM electronic_document WHERE tenant_id = :tenant AND batch_id = :batch AND status IN ('PENDING','SENT')) AS found").bind("tenant", tenantId).bind("batch", batchId).map { r -> r.bool("found") }.awaitOne()

    override suspend fun insert(tenantId: UUID, document: ElectronicDocument) = document.let { d ->
        db.sql("INSERT INTO electronic_document (id, tenant_id, batch_id, kind, status, emission, created_by, created_email, created_at, next_attempt_at) VALUES (:id, :tenant, :batch, :kind, :status, :emission, :by, :email, :at, :next)")
            .bind("id", d.id).bind("tenant", tenantId).bind("batch", d.batchId).bind("kind", d.kind.name).bind("status", d.status.name).bind("emission", mapper.toJson(d.emission)).bind("by", d.createdById).bind("email", d.createdBy)
            .bind("at", d.createdAt.utc()).bindOrNull("next", d.nextAttemptAt?.utc()).await()
    }

    override suspend fun save(tenantId: UUID, document: ElectronicDocument) = document.let { d ->
        db.sql("UPDATE electronic_document SET status = :status, external_id = :external, number = :number, access_key = :key, authorized_at = :authorized, total = :total, test = :test, error = :error, next_attempt_at = :next WHERE tenant_id = :tenant AND id = :id")
            .bind("status", d.status.name).bindOrNull("external", d.externalId).bindOrNull("number", d.number).bindOrNull("key", d.accessKey).bindOrNull("authorized", d.authorizedAt?.utc()).bindOrNull("total", d.total).bind("test", d.test)
            .bindOrNull("error", d.error).bindOrNull("next", d.nextAttemptAt?.utc()).bind("tenant", tenantId).bind("id", d.id).await()
    }

    override suspend fun take(tenantId: UUID, now: Instant, lease: Instant): ElectronicDocument? = db.sql(
        """UPDATE electronic_document SET attempts = attempts + 1, next_attempt_at = :lease WHERE tenant_id = :tenant AND id = (SELECT id FROM electronic_document
               WHERE tenant_id = :tenant AND status IN ('PENDING','SENT') AND next_attempt_at <= :now ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *""",
    ).bind("lease", lease.utc()).bind("tenant", tenantId).bind("now", now.utc()).map { r -> r.toDocument() }.awaitSingleOrNull()

    override suspend fun tenantsWithDocuments(): List<UUID> = search.withWork("tenants_with_electronic_documents()")

    // ---- liquidación ----
    override suspend fun settlement(tenantId: UUID, batchId: UUID): StoredSettlement? = db.sql("SELECT * FROM billing_settlement WHERE tenant_id = :tenant AND batch_id = :batch").bind("tenant", tenantId).bind("batch", batchId)
        .map { r -> StoredSettlement(r.json<List<SettledRow>>("rows"), r.text("uploaded_by"), r.instant("uploaded_at")) }.awaitSingleOrNull()

    override suspend fun saveSettlement(tenantId: UUID, batchId: UUID, settlement: StoredSettlement) = db.sql(
        """INSERT INTO billing_settlement (tenant_id, batch_id, rows, uploaded_by, uploaded_at) VALUES (:tenant, :batch, :rows, :by, :at)
           ON CONFLICT (tenant_id, batch_id) DO UPDATE SET rows = excluded.rows, uploaded_by = excluded.uploaded_by, uploaded_at = excluded.uploaded_at""",
    ).bind("tenant", tenantId).bind("batch", batchId).bind("rows", mapper.toJson(settlement.rows)).bind("by", settlement.by).bind("at", settlement.at.utc()).await()

    override suspend fun chargedByOperation(tenantId: UUID, batchId: UUID): Map<String?, BigDecimal> = db.sql(
        "SELECT o.reference, sum(l.amount)::numeric(16,2) AS total FROM revenue_line l LEFT JOIN bank_operation o ON o.tenant_id = l.tenant_id AND o.id = l.operation_id WHERE l.tenant_id = :tenant AND l.batch_id = :batch GROUP BY o.reference",
    ).bind("tenant", tenantId).bind("batch", batchId).map { r -> r.textOrNull("reference") to r.decimal("total") }.flow().toList().toMap()

    // ---- contabilidad ----
    override suspend fun invoices(tenantId: UUID, scope: InstitutionScope, from: LocalDate, to: LocalDate): List<PostedInvoice> = db.sql(
        """SELECT b.*, coalesce(i.name, c.name) AS customer, (SELECT coalesce(sum(l.amount), 0)::numeric(16,2) FROM revenue_line l WHERE l.tenant_id = b.tenant_id AND l.batch_id = b.id) AS net FROM $BILLED
             AND b.issued_on BETWEEN :from AND :to ORDER BY b.issued_on, b.number""",
    ).bind("tenant", tenantId).bindScope(scope).bind("from", from).bind("to", to).map { r ->
        PostedInvoice(r.long("number"), r.text("customer"), Invoice(r.text("invoice_number"), r.dateOrNull("issued_on")!!, r.decimal("invoice_total"), r.dateOrNull("due_on")!!, r.text("invoiced_by")), r.decimal("net"))
    }.flow().toList()

    override suspend fun payments(tenantId: UUID, scope: InstitutionScope, from: LocalDate, to: LocalDate): List<PostedPayment> = db.sql(
        """SELECT p.*, b.number, b.invoice_number, b.invoice_total, coalesce(i.name, c.name) AS customer FROM billing_payment p JOIN $BILLED AND p.voided_at IS NULL AND p.received_on BETWEEN :from AND :to ORDER BY p.received_on, p.recorded_at"""
            .replace("billing_batch b JOIN", "billing_batch b ON b.tenant_id = p.tenant_id AND b.id = p.batch_id JOIN"),
    ).bind("tenant", tenantId).bindScope(scope).bind("from", from).bind("to", to).map { r ->
        val payment = Payment(r.uuid("id"), r.uuid("batch_id"), PaymentKind.valueOf(r.text("kind")), r.decimal("amount"), r.dateOrNull("received_on")!!, r.textOrNull("reference"), r.instant("recorded_at"), r.text("recorded_by"))
        PostedPayment(r.long("number"), r.text("customer"), r.text("invoice_number"), r.decimal("invoice_total").signum() < 0, payment)
    }.flow().toList()

    // ---- vencidas ----
    override suspend fun tenantsWithOverdue(): List<UUID> = search.withWork("tenants_with_overdue_batches()")
    override suspend fun takeOverdue(tenantId: UUID, today: LocalDate): List<UUID> =
        db.sql("UPDATE billing_batch SET overdue_told = true WHERE tenant_id = :tenant AND status = 'INVOICED' AND NOT overdue_told AND due_on < :today RETURNING id, invoice_total").bind("tenant", tenantId).bind("today", today)
            .map { r -> r.uuid("id").takeIf { _ -> r.decimal("invoice_total").signum() > 0 } ?: NONE }.flow().toList().filter { it != NONE }

    private inline fun <reified T : Any> Readable.json(name: String): T = mapper.readValue(get(name, Json::class.java)!!.asString())
    private fun Readable.toDocument() = ElectronicDocument(
        uuid("id"), uuid("batch_id"), DocumentKind.valueOf(text("kind")), ElectronicStatus.valueOf(text("status")), json("emission"), uuid("created_by"), text("created_email"), instant("created_at"), uuidOrNull("external_id"), textOrNull("number"), textOrNull("access_key"),
        instantOrNull("authorized_at"), get("total", BigDecimal::class.java), bool("test"), textOrNull("error"), int("attempts"), instantOrNull("next_attempt_at"),
    )

    private companion object {
        val NONE = UUID(0, 0)
        val BILLED = """billing_batch b JOIN contract c ON c.tenant_id = b.tenant_id AND c.id = b.contract_id LEFT JOIN institution i ON i.tenant_id = c.tenant_id AND i.id = c.institution_id
            WHERE b.tenant_id = :tenant AND ${inScope("c.institution_id")} AND b.invoice_number IS NOT NULL"""
    }
}

data class InvoicingAccountRequest(val emissionPointId: UUID? = null, val apiKey: String? = null, val accounts: LedgerAccounts = LedgerAccounts(), val version: Long = 0)
data class BillingDataRequest(val data: BillingData, val version: Long = 0)
data class EmitDocumentRequest(val supportBatchId: UUID? = null, val reason: String? = null)
data class MailDocumentRequest(val to: String? = null)
/** [billing] null = todavía no se escribieron. */
data class BillingDataResponse(val billing: ContractBilling?)
data class SettlementResponse(val settlement: SettlementView?)

@RestController
@RequestMapping("/api/v1/revenue")
class ElectronicController(private val invoicing: ElectronicInvoicingService) {
    @GetMapping("/invoicing-account") suspend fun account(caller: Caller) = invoicing.account(caller)
    @PutMapping("/invoicing-account") suspend fun saveAccount(caller: Caller, @RequestBody b: InvoicingAccountRequest) = invoicing.saveAccount(caller, b.emissionPointId, b.apiKey, b.accounts, b.version)
    @GetMapping("/contracts/{id}/billing-data") suspend fun billing(caller: Caller, @PathVariable id: UUID) = BillingDataResponse(invoicing.billingData(caller, id))
    @PutMapping("/contracts/{id}/billing-data") suspend fun saveBilling(caller: Caller, @PathVariable id: UUID, @RequestBody b: BillingDataRequest) = BillingDataResponse(invoicing.saveBillingData(caller, id, b.data, b.version))

    @GetMapping("/batches/{id}/electronic-documents") suspend fun documents(caller: Caller, @PathVariable id: UUID) = invoicing.documents(caller, id)
    @PostMapping("/batches/{id}/electronic-documents") @ResponseStatus(HttpStatus.ACCEPTED) suspend fun emit(caller: Caller, @PathVariable id: UUID, @RequestBody b: EmitDocumentRequest) = invoicing.emit(caller, id, b.supportBatchId, b.reason)
    @GetMapping("/batches/{id}/electronic-documents/{documentId}/file")
    suspend fun file(caller: Caller, @PathVariable id: UUID, @PathVariable documentId: UUID, @RequestParam(defaultValue = "PDF") type: DocumentFile) = invoicing.download(caller, id, documentId, type).let { (name, bytes) -> attachment(name, type.contentType, bytes) }
    @PostMapping("/batches/{id}/electronic-documents/{documentId}/mail") @ResponseStatus(HttpStatus.ACCEPTED)
    suspend fun mail(caller: Caller, @PathVariable id: UUID, @PathVariable documentId: UUID, @RequestBody b: MailDocumentRequest) = invoicing.mail(caller, id, documentId, b.to)

    @GetMapping("/batches/{id}/settlement") suspend fun settlement(caller: Caller, @PathVariable id: UUID) = SettlementResponse(invoicing.settlement(caller, id))
    @PutMapping("/batches/{id}/settlement") suspend fun settle(caller: Caller, @PathVariable id: UUID, x: ServerWebExchange) = SettlementResponse(invoicing.settle(caller, id, x.request.body.joined(MAX_FILE).decodeToString()))
    @GetMapping("/accounting-entries") suspend fun entries(caller: Caller, @RequestParam from: LocalDate, @RequestParam to: LocalDate) = invoicing.entries(caller, from, to).let { (name, text) -> attachment(name, "text/csv;charset=UTF-8", text.encodeToByteArray()) }

    private companion object { const val MAX_FILE = 5 * 1024 * 1024 }
}

@Component
@RunsIn(ProcessRole.JOBS)
class ElectronicSchedule(private val courier: ElectronicCourier) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.revenue.invoicing-interval}", initialDelayString = "\${cx.revenue.invoicing-interval}")
    suspend fun round() = try { courier.round() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("electronic invoicing step failed: {}", e.javaClass.name) }
}
