package org.stuvvion.cx.documents.application

import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.withContext
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.documents.domain.Document
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.FileGuard
import org.stuvvion.cx.shared.application.FileScan
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** [file] = con qué nombre quedó en el almacén. No sale de aquí. */
data class StoredDocument(val document: Document, val file: String)

interface DocumentRepository {
    suspend fun of(tenantId: UUID, subject: SubjectType, subjectIds: Set<UUID>): List<Document>
    /** Los de cualquier registro de esos clientes. */
    suspend fun ofCustomers(tenantId: UUID, customerIds: Set<UUID>, scope: InstitutionScope): List<Document>
    suspend fun find(tenantId: UUID, id: UUID): StoredDocument?
    suspend fun insert(tenantId: UUID, stored: StoredDocument)
    suspend fun remove(tenantId: UUID, id: UUID, by: String, reason: String, at: Instant): Boolean
}

/** Dónde quedan los archivos. */
interface DocumentStore {
    /** false = el servidor no tiene dónde guardarlos. */
    val ready: Boolean
    suspend fun save(tenantId: UUID, bytes: ByteArray): String
    suspend fun read(tenantId: UUID, file: String): ByteArray?
    suspend fun delete(file: String)
}

/** Documentos de cualquier registro. Quién puede verlos lo decide el contexto dueño del registro. */
class DocumentService(
    subjects: List<DocumentSubject>, private val documents: DocumentRepository, private val store: DocumentStore, private val guard: FileGuard, private val customers: Customers, private val institutions: Institutions,
    private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    private val subjects = subjects.associateBy { it.type }

    suspend fun of(caller: Caller, type: SubjectType, id: UUID): List<Document> = reading(caller, type) { actor, subject ->
        subject.open(caller, actor, id, false)
        documents.of(caller.tenantId, type, subject.family(caller.tenantId, id))
    }

    /** Todo lo del cliente: lo suyo y lo de sus casos, entregas, tareas y contratos que quien consulta puede ver. */
    suspend fun ofCustomer(caller: Caller, id: UUID): List<Document> = reading(caller, SubjectType.CUSTOMER) { actor, subject ->
        subject.open(caller, actor, id, false)
        documents.ofCustomers(caller.tenantId, customers.family(caller.tenantId, id), institutions.scope(caller, actor)).filter { d -> actor.permissions.any { it in subjects.getValue(d.subject).readers } }
            .filter { d -> try { subjects.getValue(d.subject).open(caller, actor, d.subjectId, false); true } catch (_: NotFoundException) { false } }
    }

    suspend fun attach(caller: Caller, type: SubjectType, id: UUID, name: String, contentType: String, note: String?, evidence: Boolean, bytes: ByteArray): Document {
        if (!store.ready) throw ConflictException("El servidor no tiene configurado dónde guardar documentos.")
        val kind = FileType.of(contentType, bytes)
        val clean = FileType.name(name)
        val text = optionalText(note, "Nota", 300)
        // Antes de analizar y guardar: quien no puede escribir aquí no ocupa el antivirus ni el disco.
        writing(caller, type) { actor, subject -> subject.open(caller, actor, id, true) }
        val scan = guard.check(bytes)
        val file = store.save(caller.tenantId, bytes)
        try {
            return writing(caller, type) { actor, subject ->
                val owner = subject.open(caller, actor, id, true)
                val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                if (documents.of(caller.tenantId, type, setOf(id)).any { it.sha256 == sha }) throw ConflictException("Ese documento ya está aquí.")
                val document = Document(UUID.randomUUID(), owner.institutionId, type, id, owner.customerId, clean, text, kind.contentType, bytes.size.toLong(), sha, scan == FileScan.CLEAN, actor.email, clock.instant())
                documents.insert(caller.tenantId, StoredDocument(document, file))
                subject.attached(caller, actor, id, clean, evidence)
                record(caller, actor, "document.attached", document)
                document
            }
        } catch (e: Exception) {
            withContext(NonCancellable) { store.delete(file) }
            throw e
        }
    }

    /** Cada descarga queda en la auditoría. */
    suspend fun download(caller: Caller, id: UUID): Pair<Document, ByteArray> {
        val stored = known(caller, id) { it.readers }
        return reading(caller, stored.document.subject) { actor, subject ->
            subject.open(caller, actor, stored.document.subjectId, false)
            record(caller, actor, "document.downloaded", stored.document)
            stored.document to (store.read(caller.tenantId, stored.file) ?: throw NotFoundException("Ese archivo ya no está disponible."))
        }
    }

    suspend fun remove(caller: Caller, id: UUID, reason: String) {
        val stored = known(caller, id) { it.writers }
        writing(caller, stored.document.subject) { actor, subject ->
            subject.open(caller, actor, stored.document.subjectId, true)
            val why = requiredText(reason, "Motivo", 300)
            if (!documents.remove(caller.tenantId, id, actor.email, why, clock.instant())) throw missing()
            record(caller, actor, "document.removed", stored.document, why)
        }
    }

    // ---- interno ----
    /** Para saber de qué trata hay que leerlo antes de comprobar el permiso que le corresponde. */
    private suspend fun known(caller: Caller, id: UUID, permissions: (DocumentSubject) -> Set<Permission>): StoredDocument =
        gate.allowAny(caller, subjects.values.flatMap(permissions).toSet()) { documents.find(caller.tenantId, id) ?: throw missing() }

    private suspend fun <T> reading(caller: Caller, type: SubjectType, step: suspend (Actor, DocumentSubject) -> T): T = subject(type).let { s -> gate.allowAny(caller, s.readers) { step(it, s) } }
    private suspend fun <T> writing(caller: Caller, type: SubjectType, step: suspend (Actor, DocumentSubject) -> T): T = subject(type).let { s -> gate.allowAny(caller, s.writers) { step(it, s) } }
    private fun subject(type: SubjectType) = subjects[type] ?: throw InvalidInputException("Esos registros no llevan documentos.")

    private suspend fun record(caller: Caller, actor: Actor, action: String, d: Document, reason: String? = null) = audit.record(
        AuditEntry(
            caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "document", d.id.toString(),
            after = mapOf("subject" to d.subject.name, "subjectId" to d.subjectId, "name" to d.name, "sha256" to d.sha256, "reason" to reason).filterValues { it != null },
        ),
    )

    private fun missing() = NotFoundException("No existe ese documento.")
}
