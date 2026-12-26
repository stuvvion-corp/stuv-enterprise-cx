package org.stuvvion.cx.privacy.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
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
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.privacy.api.FileStore
import org.stuvvion.cx.privacy.application.ErasedFile
import org.stuvvion.cx.privacy.application.PersonalData
import org.stuvvion.cx.privacy.application.PrivacyRepository
import org.stuvvion.cx.privacy.application.PrivacyService
import org.stuvvion.cx.privacy.application.PrivacySweeper
import org.stuvvion.cx.privacy.application.Subject
import org.stuvvion.cx.privacy.domain.InventoryLine
import org.stuvvion.cx.privacy.domain.PrivacyRequest
import org.stuvvion.cx.privacy.domain.RequestDraft
import org.stuvvion.cx.privacy.domain.RequestEntry
import org.stuvvion.cx.privacy.domain.RequestKind
import org.stuvvion.cx.privacy.domain.RequestStatus
import org.stuvvion.cx.privacy.domain.SubjectType
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import tools.jackson.databind.json.JsonMapper

/** Es el único contexto que mira tablas de otros, y lo hace a través del registro de la base (V33): cada tabla con datos personales declara ahí cómo se exporta y cómo se elimina. */
@Repository
class R2dbcPrivacyRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : PrivacyRepository {
    override suspend fun subject(tenantId: UUID, type: SubjectType, id: UUID): Subject? = db.sql(
        when (type) {
            SubjectType.CUSTOMER -> "SELECT name, institution_id, NULL::uuid AS customer_id FROM customer WHERE tenant_id = :tenant AND id = :id"
            SubjectType.LEAD -> "SELECT name, institution_id, customer_id FROM lead WHERE tenant_id = :tenant AND id = :id"
            SubjectType.CONTACT -> "SELECT coalesce(k.display_name, k.address) AS name, a.institution_id, k.customer_id FROM channel_contact k JOIN channel_account a ON a.tenant_id = k.tenant_id AND a.id = k.channel_id WHERE k.tenant_id = :tenant AND k.id = :id"
        },
    ).bind("tenant", tenantId).bind("id", id).map { r -> Subject(r.textOrNull("name"), r.uuidOrNull("institution_id"), r.uuidOrNull("customer_id")) }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, request: PrivacyRequest): PrivacyRequest {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "privacy:$tenantId").fetch().awaitRowsUpdated()
        val d = request.draft
        val number = db.sql(
            """INSERT INTO privacy_request (id, tenant_id, number, kind, subject_type, subject_id, institution_id, requester, reply_to, detail, received_on, due_on, status, opened_by, opened_at)
               SELECT :id, :tenant, coalesce(max(number), 0) + 1, :kind, :type, :subject, :institution, :requester, :reply, :detail, :received, :due, :status, :by, :at FROM privacy_request WHERE tenant_id = :tenant RETURNING number""",
        ).bind("id", request.id).bind("tenant", tenantId).bind("kind", d.kind.name).bind("type", d.subjectType.name).bind("subject", d.subjectId).bindOrNull("institution", request.institutionId).bind("requester", d.requester).bind("reply", d.replyTo)
            .bindOrNull("detail", d.detail).bind("received", d.receivedOn).bind("due", request.dueOn).bind("status", request.status.name).bind("by", request.openedBy).bind("at", request.openedAt.utc()).map { r -> r.int("number") }.awaitOne()
        return request.copy(number = number)
    }

    override suspend fun find(tenantId: UUID, id: UUID): PrivacyRequest? = db.sql("SELECT * FROM privacy_request WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toRequest() }.awaitSingleOrNull()

    override suspend fun page(tenantId: UUID, open: Boolean, limit: Int): List<PrivacyRequest> =
        db.sql("SELECT * FROM privacy_request WHERE tenant_id = :tenant AND (NOT :open OR closed_at IS NULL) ORDER BY (closed_at IS NOT NULL), CASE WHEN closed_at IS NULL THEN due_on END, number DESC LIMIT :limit")
            .bind("tenant", tenantId).bind("open", open).bind("limit", limit).map { r -> r.toRequest() }.flow().toList()

    override suspend fun update(tenantId: UUID, request: PrivacyRequest): Boolean = db.sql(
        """UPDATE privacy_request SET status = :status, identity_proof = :proof, verified_by = :verified, approved_by = :approved, response = :response, result = :result, closed_at = :closed, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("status", request.status.name).bindOrNull("proof", request.identityProof).bindOrNull("verified", request.verifiedBy).bindOrNull("approved", request.approvedBy).bindOrNull("response", request.response)
        .bindOrNull<Json>("result", request.result?.let(mapper::toJson)).bindOrNull("closed", request.closedAt?.utc()).bind("tenant", tenantId).bind("id", request.id).bind("version", request.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun append(tenantId: UUID, requestId: UUID, entry: RequestEntry) = db.sql("INSERT INTO privacy_request_entry (tenant_id, request_id, at, by, text) VALUES (:tenant, :request, :at, :by, :text)")
        .bind("tenant", tenantId).bind("request", requestId).bind("at", entry.at.utc()).bind("by", entry.by).bind("text", entry.text).await()

    override suspend fun entries(tenantId: UUID, requestId: UUID): List<RequestEntry> = db.sql("SELECT * FROM privacy_request_entry WHERE tenant_id = :tenant AND request_id = :request ORDER BY id")
        .bind("tenant", tenantId).bind("request", requestId).map { r -> RequestEntry(r.instant("at"), r.text("by"), r.text("text")) }.flow().toList()

    override suspend fun inventory(type: SubjectType, id: UUID): List<InventoryLine> = db.sql("SELECT * FROM privacy_inventory(:type, :id)").bind("type", type.name).bind("id", id)
        .map { r -> InventoryLine(r.text("name"), r.text("label"), r.long("total"), r.long("waiting"), r.textOrNull("busy_reason"), r.text("treatment"), r.textOrNull("kept")) }.flow().toList()

    override suspend fun export(type: SubjectType, id: UUID): Map<String, Any?> = db.sql("SELECT * FROM privacy_export(:type, :id)").bind("type", type.name).bind("id", id)
        .map { r -> r.text("label") to r.jsonOrNull("data", mapper) }.flow().toList().toMap()

    override suspend fun erase(requestId: UUID): Map<String, Long> = db.sql("SELECT * FROM erase_person(:id)").bind("id", requestId).map { r -> r.text("label") to r.long("affected") }.flow().toList().toMap()

    override suspend fun purge(kind: String, batch: Int): Long = db.sql("SELECT purge_expired(:kind, :batch) AS n").bind("kind", kind).bind("batch", batch).map { r -> r.long("n") }.awaitOne()

    override suspend fun erasedFiles(tenantId: UUID, limit: Int): List<ErasedFile> = db.sql("SELECT * FROM erased_file WHERE tenant_id = :tenant ORDER BY id LIMIT :limit").bind("tenant", tenantId).bind("limit", limit)
        .map { r -> ErasedFile(r.long("id"), FileStore.valueOf(r.text("store")), r.text("file")) }.flow().toList()

    override suspend fun forget(tenantId: UUID, file: ErasedFile) = db.sql("DELETE FROM erased_file WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", file.id).await()

    override suspend fun tenantsWithWork(): List<UUID> = search.withWork("tenants_with_retention()")

    private fun Readable.date(name: String): LocalDate = dateOrNull(name)!!
    private fun Readable.toRequest() = PrivacyRequest(
        uuid("id"), int("number"), RequestDraft(RequestKind.valueOf(text("kind")), SubjectType.valueOf(text("subject_type")), uuid("subject_id"), text("requester"), text("reply_to"), textOrNull("detail"), date("received_on")), uuidOrNull("institution_id"),
        date("due_on"), RequestStatus.valueOf(text("status")), textOrNull("identity_proof"), uuidOrNull("verified_by"), uuidOrNull("approved_by"), textOrNull("response"), jsonOrNull("result", mapper), instantOrNull("closed_at"), uuid("opened_by"), instant("opened_at"), long("version"),
    )
}

data class VerifyIdentityRequest(val proof: String, val version: Long)
data class PrivacyVersionRequest(val version: Long)
data class PrivacyAnswerRequest(val text: String, val version: Long = 0)

@RestController
@RequestMapping("/api/v1/privacy-requests")
class PrivacyController(private val privacy: PrivacyService) {
    @GetMapping suspend fun page(caller: Caller, @RequestParam(defaultValue = "true") open: Boolean, @RequestParam(defaultValue = "100") limit: Int) = privacy.page(caller, open, limit)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun open(caller: Caller, @RequestBody b: RequestDraft) = privacy.open(caller, b)
    @GetMapping("/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = privacy.detail(caller, id)
    @PostMapping("/{id}/verification") suspend fun verify(caller: Caller, @PathVariable id: UUID, @RequestBody b: VerifyIdentityRequest) = privacy.verify(caller, id, b.proof, b.version)
    @PostMapping("/{id}/approval") suspend fun approve(caller: Caller, @PathVariable id: UUID, @RequestBody b: PrivacyVersionRequest) = privacy.approve(caller, id, b.version)
    /** [PrivacyAnswerRequest.text]: el motivo, que también se responde a la persona. */
    @PostMapping("/{id}/rejection") suspend fun reject(caller: Caller, @PathVariable id: UUID, @RequestBody b: PrivacyAnswerRequest) = privacy.reject(caller, id, b.text, b.version)
    /** [PrivacyAnswerRequest.text]: lo que se respondió a la persona. */
    @PostMapping("/{id}/fulfilment") suspend fun fulfil(caller: Caller, @PathVariable id: UUID, @RequestBody b: PrivacyAnswerRequest) = privacy.fulfil(caller, id, b.text, b.version)
    @PostMapping("/{id}/entries") suspend fun annotate(caller: Caller, @PathVariable id: UUID, @RequestBody b: PrivacyAnswerRequest) = privacy.annotate(caller, id, b.text)

    @GetMapping("/{id}/export") suspend fun export(caller: Caller, @PathVariable id: UUID): ResponseEntity<PersonalData> = privacy.export(caller, id).let {
        ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).header("Content-Disposition", "attachment; filename=\"datos-personales-${it.requestNumber}.json\"").header("Cache-Control", "no-store").body(it)
    }
}

@Component
@RunsIn(ProcessRole.JOBS)
class PrivacySchedule(private val sweeper: PrivacySweeper) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.privacy.interval}", initialDelayString = "\${cx.privacy.interval}")
    suspend fun run() {
        try { sweeper.run() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("retention failed: {}", e.javaClass.name) }
    }
}
