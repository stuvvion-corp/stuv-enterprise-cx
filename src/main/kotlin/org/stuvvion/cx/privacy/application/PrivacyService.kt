package org.stuvvion.cx.privacy.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.configuration.api.RetentionPolicy
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.privacy.api.FileEraser
import org.stuvvion.cx.privacy.api.FileStore
import org.stuvvion.cx.privacy.domain.InventoryLine
import org.stuvvion.cx.privacy.domain.PrivacyRequest
import org.stuvvion.cx.privacy.domain.RequestDraft
import org.stuvvion.cx.privacy.domain.RequestEntry
import org.stuvvion.cx.privacy.domain.RequestKind
import org.stuvvion.cx.privacy.domain.RequestStatus
import org.stuvvion.cx.privacy.domain.SubjectType
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** [customerId]: la ficha a la que ya pertenece un lead o un contacto. */
data class Subject(val name: String?, val institutionId: UUID?, val customerId: UUID?)
data class ErasedFile(val id: Long, val store: FileStore, val file: String)

interface PrivacyRepository {
    suspend fun subject(tenantId: UUID, type: SubjectType, id: UUID): Subject?
    /** Asigna el número siguiente del espacio. */
    suspend fun insert(tenantId: UUID, request: PrivacyRequest): PrivacyRequest
    suspend fun find(tenantId: UUID, id: UUID): PrivacyRequest?
    suspend fun page(tenantId: UUID, open: Boolean, limit: Int): List<PrivacyRequest>
    suspend fun update(tenantId: UUID, request: PrivacyRequest): Boolean
    suspend fun append(tenantId: UUID, requestId: UUID, entry: RequestEntry)
    suspend fun entries(tenantId: UUID, requestId: UUID): List<RequestEntry>

    suspend fun inventory(type: SubjectType, id: UUID): List<InventoryLine>
    /** Lo que se entrega a la persona, por apartado. */
    suspend fun export(type: SubjectType, id: UUID): Map<String, Any?>
    /** Elimina a la persona de una solicitud aprobada. Devuelve cuántas filas de cada apartado. */
    suspend fun erase(requestId: UUID): Map<String, Long>

    suspend fun purge(kind: String, batch: Int): Long
    suspend fun erasedFiles(tenantId: UUID, limit: Int): List<ErasedFile>
    suspend fun forget(tenantId: UUID, file: ErasedFile)
    /** Recorre todos los espacios. */
    suspend fun tenantsWithWork(): List<UUID>
}

data class RequestView(val request: PrivacyRequest, val subjectName: String?, val overdue: Boolean)
data class RequestDetail(val request: PrivacyRequest, val subjectName: String?, val overdue: Boolean, val inventory: List<InventoryLine>, val entries: List<RequestEntry>)
/** En JSON: estructurado, de uso común y legible por máquina, como pide el artículo 17. */
data class PersonalData(val generatedAt: Instant, val requestNumber: Int, val data: Map<String, Any?>)

/** Los derechos de las personas sobre sus datos (LOPDP): quién lo pidió, cómo se comprobó que era ella, qué se hizo y qué se le respondió. */
class PrivacyService(
    private val repository: PrivacyRepository, private val customers: Customers, private val institutions: Institutions, private val directory: Directory, private val region: RegionalPolicy, private val locks: Locks,
    private val sweeper: PrivacySweeper, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun page(caller: Caller, open: Boolean, limit: Int): List<RequestView> = gate.allow(caller, Permission.PRIVACY_MANAGE) { actor ->
        val scope = institutions.scope(caller, actor); val today = today()
        repository.page(caller.tenantId, open, limit.coerceIn(1, 200)).filter { scope.sees(it.institutionId) }.map { RequestView(it, repository.subject(caller.tenantId, it.draft.subjectType, it.draft.subjectId)?.name, it.overdue(today)) }
    }

    suspend fun detail(caller: Caller, id: UUID): RequestDetail = gate.allow(caller, Permission.PRIVACY_MANAGE) { actor -> detail(caller, find(caller, actor, id)) }

    suspend fun open(caller: Caller, draft: RequestDraft): RequestDetail = gate.allow(caller, Permission.PRIVACY_MANAGE) { actor ->
        val checked = draft.checked(today())
        val subject = repository.subject(caller.tenantId, checked.subjectType, checked.subjectId)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa persona.")
        if (subject.customerId != null) throw ConflictException("Esa persona ya tiene ficha de cliente. Abre la solicitud desde su ficha: así incluye todo lo suyo.")
        val request = repository.insert(
            caller.tenantId,
            PrivacyRequest(UUID.randomUUID(), 0, checked, subject.institutionId, checked.receivedOn.plusDays(PrivacyRequest.DAYS), RequestStatus.RECEIVED, null, null, null, null, null, null, actor.memberId, clock.instant(), 1),
        )
        noted(caller, actor, request, "privacy_request.opened", "Se registró la solicitud.")
        detail(caller, request)
    }

    /** Entregar o eliminar datos de otra persona sería una vulneración: antes hay que saber quién lo pide. */
    suspend fun verify(caller: Caller, id: UUID, proof: String, version: Long): RequestDetail = change(caller, id, version, "privacy_request.verified", "Se comprobó la identidad.") { _, actor -> verified(proof, actor.memberId) }

    /** Eliminar no tiene vuelta atrás: lo decide otra persona, si la hay. */
    suspend fun approve(caller: Caller, id: UUID, version: Long): RequestDetail = change(caller, id, version, "privacy_request.approved", "Se aprobó la eliminación.") { _, actor ->
        val next = approved(actor.memberId)
        if ((openedBy == actor.memberId || verifiedBy == actor.memberId) && directory.othersWith(caller.tenantId, Permission.PRIVACY_MANAGE, actor.memberId) > 0) {
            throw ForbiddenOperationException("La aprueba una persona distinta de quien la registró o comprobó la identidad.")
        }
        next
    }

    suspend fun reject(caller: Caller, id: UUID, reason: String, version: Long): RequestDetail = change(caller, id, version, "privacy_request.rejected", "Se rechazó: $reason") { _, _ -> rejected(reason, clock.instant()) }

    /** Lo que CX guarda de la persona, para entregárselo. Cada descarga queda auditada. */
    suspend fun export(caller: Caller, id: UUID): PersonalData = gate.allow(caller, Permission.PRIVACY_MANAGE) { actor ->
        val request = find(caller, actor, id)
        if (request.draft.kind != RequestKind.ACCESS && request.draft.kind != RequestKind.PORTABILITY) throw ConflictException("Solo se exporta para una solicitud de acceso o de portabilidad.")
        request.requireReady()
        noted(caller, actor, request, "privacy_request.exported", "Se descargaron los datos.")
        PersonalData(clock.instant(), request.number, repository.export(request.draft.subjectType, request.draft.subjectId))
    }

    /** Cumple la solicitud y la cierra. [response]: lo que se respondió a la persona. */
    suspend fun fulfil(caller: Caller, id: UUID, response: String, version: Long): RequestDetail {
        val done = change(caller, id, version, "privacy_request.done", "Se cumplió la solicitud.") { request, actor ->
            requireReady()
            val result: Any? = when (draft.kind) {
                RequestKind.ERASURE -> erase(caller, actor, request)
                RequestKind.OPPOSITION -> oppose(caller, actor, request)
                else -> null
            }
            done(response, result, clock.instant())
        }
        if (done.request.draft.kind == RequestKind.ERASURE) sweeper.removeFiles(caller.tenantId)
        return done
    }

    private suspend fun erase(caller: Caller, actor: Actor, request: PrivacyRequest): Map<String, Long> {
        if (request.draft.subjectType == SubjectType.CUSTOMER) locks.requireFree(caller, actor, "customer", request.draft.subjectId)
        repository.inventory(request.draft.subjectType, request.draft.subjectId).filter { it.waiting > 0 }.takeIf { it.isNotEmpty() }?.let { waiting -> throw ConflictException(waiting.joinToString(" ") { it.busyReason!! }) }
        return repository.erase(request.id)
    }

    /** Deja de usarse para vender: se retiran los permisos comerciales por todos los canales. Atenderla cuando ella escribe sigue siendo posible. */
    private suspend fun oppose(caller: Caller, actor: Actor, request: PrivacyRequest): Map<String, Any?> {
        if (request.draft.subjectType != SubjectType.CUSTOMER) throw ConflictException("Una persona sin ficha de cliente no tiene permisos comerciales. Descarta el lead o atiende la solicitud como eliminación.")
        for (channel in ContactChannel.entries) customers.optOut(caller.tenantId, request.draft.subjectId, channel, COMMERCIAL, "Solicitud de oposición ${request.number}", actor.email)
        return mapOf("channels" to ContactChannel.entries.map { it.name }, "purposes" to COMMERCIAL.map { it.name })
    }

    suspend fun annotate(caller: Caller, id: UUID, text: String): RequestDetail = gate.allow(caller, Permission.PRIVACY_MANAGE) { actor ->
        val request = find(caller, actor, id)
        repository.append(caller.tenantId, id, RequestEntry(clock.instant(), actor.email, requiredText(text, "Anotación", 2000)))
        detail(caller, request)
    }

    private suspend fun change(caller: Caller, id: UUID, version: Long, action: String, text: String, next: suspend PrivacyRequest.(PrivacyRequest, Actor) -> PrivacyRequest): RequestDetail = gate.allow(caller, Permission.PRIVACY_MANAGE) { actor ->
        val before = find(caller, actor, id)
        if (before.version != version) throw staleVersion()
        val after = before.next(before, actor)
        if (!repository.update(caller.tenantId, after)) throw staleVersion()
        noted(caller, actor, after, action, text)
        detail(caller, after.copy(version = version + 1))
    }

    /** La auditoría no lleva quién es la persona: la solicitud ya lo dice, y este registro sobrevive a la eliminación. */
    private suspend fun noted(caller: Caller, actor: Actor, request: PrivacyRequest, action: String, text: String) {
        repository.append(caller.tenantId, request.id, RequestEntry(clock.instant(), actor.email, text.take(4000)))
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "privacy_request", request.id.toString(), after = mapOf("number" to request.number, "kind" to request.draft.kind.name, "status" to request.status.name)))
    }

    private suspend fun find(caller: Caller, actor: Actor, id: UUID) = repository.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa solicitud.")

    private suspend fun detail(caller: Caller, request: PrivacyRequest): RequestDetail {
        val d = request.draft
        return RequestDetail(
            request, repository.subject(caller.tenantId, d.subjectType, d.subjectId)?.name, request.overdue(today()), if (request.closedAt == null) repository.inventory(d.subjectType, d.subjectId) else emptyList(), repository.entries(caller.tenantId, request.id),
        )
    }

    private fun PrivacyRequest.overdue(today: LocalDate) = closedAt == null && dueOn < today
    private suspend fun today() = clock.instant().atZone(ZoneId.of(region.timezone())).toLocalDate()

    private companion object { val COMMERCIAL = setOf(Purpose.MARKETING, Purpose.SALES, Purpose.DATA_SHARING) }
}

/** Aplica los plazos de conservación y borra del disco los archivos ya eliminados. Una sola réplica a la vez por espacio. */
class PrivacySweeper(private val repository: PrivacyRepository, erasers: List<FileEraser>, private val policy: RetentionPolicy, private val locks: Locks, private val tx: TenantTransaction) {
    private val erasers = erasers.associateBy { it.fileStore }

    suspend fun run() {
        for (tenantId in repository.tenantsWithWork()) locks.exclusively(tenantId, "privacy.retention", "Plazos de conservación", Duration.ofMinutes(10)) { lease ->
            for (kind in tx.inTenant(tenantId) { policy.retentionDays() }.keys) {
                // Por partes: una sola transacción sobre años de historia bloquearía la operación. Lo que falte, en la próxima vuelta.
                var rounds = 0
                while (rounds++ < ROUNDS && tx.inTenant(tenantId) { lease.check(); repository.purge(kind, BATCH) } > 0) Unit
            }
            removeFiles(tenantId)
        }
    }

    /** Se olvida el archivo solo después de borrarlo: si el servidor se cae en medio, se vuelve a intentar. */
    suspend fun removeFiles(tenantId: UUID) {
        while (true) {
            val files = tx.inTenant(tenantId) { repository.erasedFiles(tenantId, FILES) }
            var failed = false
            for (file in files) if (erasers.getValue(file.store).eraseFile(file.file)) tx.inTenant(tenantId) { repository.forget(tenantId, file) } else failed = true
            if (failed || files.size < FILES) return
        }
    }

    private companion object {
        const val BATCH = 2000
        const val ROUNDS = 200
        const val FILES = 200
    }
}
