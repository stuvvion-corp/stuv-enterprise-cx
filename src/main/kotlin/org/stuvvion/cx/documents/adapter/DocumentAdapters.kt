package org.stuvvion.cx.documents.adapter

import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpHeaders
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
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.documents.application.DocumentRepository
import org.stuvvion.cx.documents.application.DocumentService
import org.stuvvion.cx.documents.application.StoredDocument
import org.stuvvion.cx.documents.domain.Document
import org.stuvvion.cx.shared.adapter.attachment
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.joined
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.InstitutionScope
import reactor.core.publisher.Flux

@Repository
class R2dbcDocumentRepository(private val db: DatabaseClient) : DocumentRepository {
    override suspend fun of(tenantId: UUID, subject: SubjectType, subjectIds: Set<UUID>): List<Document> =
        db.sql("SELECT * FROM document WHERE tenant_id = :tenant AND subject_type = :type AND subject_id = ANY(:ids) AND removed_at IS NULL ORDER BY uploaded_at DESC, id")
            .bind("tenant", tenantId).bind("type", subject.name).bind("ids", subjectIds.toTypedArray()).map { r -> r.toDocument() }.flow().toList()

    override suspend fun ofCustomers(tenantId: UUID, customerIds: Set<UUID>, scope: InstitutionScope): List<Document> =
        db.sql("SELECT * FROM document WHERE tenant_id = :tenant AND customer_id = ANY(:ids) AND removed_at IS NULL AND ${inScope("institution_id")} ORDER BY uploaded_at DESC, id LIMIT 500")
            .bind("tenant", tenantId).bind("ids", customerIds.toTypedArray()).bindScope(scope).map { r -> r.toDocument() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): StoredDocument? =
        db.sql("SELECT * FROM document WHERE tenant_id = :tenant AND id = :id AND removed_at IS NULL").bind("tenant", tenantId).bind("id", id).map { r -> StoredDocument(r.toDocument(), r.text("file")) }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, stored: StoredDocument) = stored.document.let { d ->
        db.sql(
            """INSERT INTO document (id, tenant_id, institution_id, subject_type, subject_id, customer_id, file, name, note, content_type, bytes, sha256, scan, uploaded_by, uploaded_at)
               VALUES (:id, :tenant, :institution, :type, :subject, :customer, :file, :name, :note, :content, :bytes, :sha, :scan, :by, :at)""",
        ).bind("id", d.id).bind("tenant", tenantId).bindOrNull("institution", d.institutionId).bind("type", d.subject.name).bind("subject", d.subjectId).bindOrNull("customer", d.customerId).bind("file", stored.file)
            .bind("name", d.name).bindOrNull("note", d.note).bind("content", d.contentType).bind("bytes", d.bytes).bind("sha", d.sha256).bind("scan", if (d.scanned) "CLEAN" else "UNSCANNED")
            .bind("by", d.uploadedBy).bind("at", d.uploadedAt.utc()).await()
    }

    override suspend fun remove(tenantId: UUID, id: UUID, by: String, reason: String, at: Instant): Boolean =
        db.sql("UPDATE document SET removed_by = :by, removed_at = :at, removed_reason = :reason WHERE tenant_id = :tenant AND id = :id AND removed_at IS NULL")
            .bind("by", by).bind("at", at.utc()).bind("reason", reason).bind("tenant", tenantId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    private fun Readable.toDocument() = Document(
        uuid("id"), uuidOrNull("institution_id"), SubjectType.valueOf(text("subject_type")), uuid("subject_id"), uuidOrNull("customer_id"), text("name"), textOrNull("note"), text("content_type"), long("bytes"),
        text("sha256"), text("scan") == "CLEAN", text("uploaded_by"), instant("uploaded_at"),
    )
}

/** Documentos de un registro: `subject` dice de qué tipo es (CUSTOMER, CASE, DELIVERY, TASK, CONTRACT o ARTICLE) y `subjectId`, cuál. */
@RestController
@RequestMapping("/api/v1/documents")
class DocumentController(private val documents: DocumentService) {
    @GetMapping suspend fun of(caller: Caller, @RequestParam subject: SubjectType, @RequestParam subjectId: UUID) = documents.of(caller, subject, subjectId)
    @GetMapping("/customers/{id}") suspend fun ofCustomer(caller: Caller, @PathVariable id: UUID) = documents.ofCustomer(caller, id)

    /** El cuerpo es el archivo tal cual, con su Content-Type. `evidence` solo cuenta en las tareas. */
    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun attach(
        caller: Caller, @RequestParam subject: SubjectType, @RequestParam subjectId: UUID, @RequestParam name: String, @RequestParam(required = false) note: String?,
        @RequestParam(defaultValue = "false") evidence: Boolean, @RequestHeader(HttpHeaders.CONTENT_TYPE) type: String, @RequestBody body: Flux<DataBuffer>,
    ) = documents.attach(caller, subject, subjectId, name, type, note, evidence, body.joined(FileType.MAX_BYTES))

    @GetMapping("/{id}/content") suspend fun download(caller: Caller, @PathVariable id: UUID) = documents.download(caller, id).let { (d, bytes) -> attachment(d.name, d.contentType, bytes) }
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun remove(caller: Caller, @PathVariable id: UUID, @RequestParam reason: String) = documents.remove(caller, id, reason)
}
