package org.stuvvion.cx.ingestion.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.ingestion.domain.Batch
import org.stuvvion.cx.ingestion.domain.BatchStatus
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ImportedRow
import org.stuvvion.cx.ingestion.domain.Issue
import org.stuvvion.cx.ingestion.domain.LogEntry
import org.stuvvion.cx.ingestion.domain.Quarantine
import org.stuvvion.cx.ingestion.domain.RawRow
import org.stuvvion.cx.ingestion.domain.RowStatus
import org.stuvvion.cx.ingestion.domain.RowValidator
import org.stuvvion.cx.ingestion.domain.StoredFile
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.csvLine
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class BatchDetail(val summary: BatchSummary, val children: List<BatchSummary>)
/** [original] es lo que venía en el archivo; [value], lo que se guardará. */
data class CellView(val field: String, val label: String, val original: String?, val value: String?, val corrected: Boolean, val issue: String?)
data class RowView(val number: Int, val status: RowStatus, val key: String?, val cells: List<CellView>, val extras: Map<String, String?>, val issues: List<String>, val customerId: UUID?, val version: Long)
data class RecordView(val batchId: UUID, val institutionName: String?, val fileName: String, val receivedAt: Instant, val row: RowView)

/** Lotes, para el equipo y para el portal bancario. La diferencia está solo en [DataView]: quien entra por el portal ve lo de sus instituciones y nada más. */
class BatchService(
    private val batches: BatchRepository, private val templates: TemplateRepository, private val intake: IntakeService, private val spool: Spool, private val institutions: Institutions,
    private val locks: Locks, private val gate: AccessGate, private val tx: TenantTransaction, private val audit: AuditTrail, private val clock: Clock,
) : LockTarget {
    // ---- recepción por la aplicación ----
    suspend fun upload(caller: Caller, institutionId: UUID?, templateId: UUID?, name: String, content: Flow<ByteArray>): BatchSummary {
        // Antes de recibir nada: quien no puede subir no ocupa disco.
        gate.allowAny(caller, UPLOADERS) { actor -> uploadable(caller, actor, institutionId, templateId) }
        return spool.receive(content) { file ->
            gate.allowAny(caller, UPLOADERS) { actor ->
                uploadable(caller, actor, institutionId, templateId)
                val batch = intake.accept(Arrival(caller.tenantId, institutionId, templateId, name, Channel.WEB, null, actor.email, actor.memberId, actor.email, caller.correlationId), file)
                batches.summary(caller.tenantId, batch.id)!!
            }
        }
    }

    private suspend fun uploadable(caller: Caller, actor: Actor, institutionId: UUID?, templateId: UUID?) {
        if (institutionId == null && Permission.INGESTION_OPERATE !in actor.permissions) throw InvalidInputException("Elige la institución a la que pertenece el archivo.")
        institutions.requireUsable(caller, actor, institutionId)
        if (templateId != null) usableTemplate(caller, institutionId, templateId)
    }

    // ---- consulta ----
    suspend fun page(caller: Caller, filter: BatchFilter, after: UUID?, limit: Int): List<BatchSummary> = viewing(caller) { _, view -> batches.page(caller.tenantId, view, filter, after, limit.coerceIn(1, 200)) }

    suspend fun totals(caller: Caller): Map<BatchStatus, Long> = viewing(caller) { _, view -> batches.totals(caller.tenantId, view) }

    suspend fun detail(caller: Caller, id: UUID): BatchDetail = viewing(caller) { _, view -> detail(caller, visible(caller, view, id)) }

    suspend fun history(caller: Caller, id: UUID): List<LogEntry> = viewing(caller) { _, view -> batches.history(caller.tenantId, visible(caller, view, id).id) }

    suspend fun rows(caller: Caller, id: UUID, status: RowStatus?, after: Int, limit: Int): List<RowView> = viewing(caller) { _, view ->
        val batch = visible(caller, view, id)
        val plan = planOf(caller.tenantId, batch) ?: return@viewing emptyList()
        val validator = RowValidator(plan)
        batches.rows(caller.tenantId, id, status, after, limit.coerceIn(1, 200)).map { it.view(plan, validator, view) }
    }

    /** Registros aceptados cuyo identificador empieza por [search]. */
    suspend fun records(caller: Caller, search: String): List<RecordView> = viewing(caller) { _, view ->
        val text = requiredText(search, "Identificador", 200)
        val plans = HashMap<Pair<UUID, Int>, TemplatePlan>()
        batches.records(caller.tenantId, view, text, 50).map { r ->
            val plan = plans.getOrPut(r.templateId to r.templateVersion) { templates.version(caller.tenantId, r.templateId, r.templateVersion)!!.plan }
            RecordView(r.batchId, r.institutionName, r.fileName, r.receivedAt, r.row.view(plan, RowValidator(plan), view))
        }
    }

    // ---- descargas ----
    /** El archivo tal como llegó. Exige poder ver datos completos y queda auditado; uno infectado no se entrega. */
    suspend fun original(caller: Caller, id: UUID): Pair<StoredFile, Flow<ByteArray>> {
        val file = viewing(caller) { actor, view ->
            val batch = visible(caller, view, id)
            if (!view.clear) throw ForbiddenOperationException("Para descargar el original te falta el permiso «${Permission.CUSTOMERS_SENSITIVE.description}».")
            if (batch.quarantine == Quarantine.INFECTED) throw ConflictException("El archivo tiene un programa malicioso y no se puede descargar.")
            requireOriginal(caller, batch.fileId)
            record(caller, actor, "import_batch.downloaded", id)
            batches.file(caller.tenantId, batch.fileId)!!
        }
        return file to flow {
            var position = 0
            while (true) { val index = position++; emit(tx.inTenant(caller.tenantId) { batches.chunk(caller.tenantId, file.id, index) } ?: break) }
        }
    }

    /** Resultado del lote en CSV, fila por fila, para devolverlo a la institución. */
    suspend fun report(caller: Caller, id: UUID): Pair<String, Flow<String>> {
        val (name, plan, view) = viewing(caller) { actor, view ->
            val batch = visible(caller, view, id)
            val plan = planOf(caller.tenantId, batch)
            if (plan == null || batch.counts.total == 0) throw ConflictException("El lote todavía no tiene resultados.")
            record(caller, actor, "import_batch.report_downloaded", id)
            Triple(batches.file(caller.tenantId, batch.fileId)!!.name, plan, view)
        }
        return "resultado-${name.substringBeforeLast('.')}.csv" to flow {
            val validator = RowValidator(plan)
            emit("\uFEFF" + csvLine(listOf("Fila", "Resultado") + plan.columns.map { it.label } + "Problemas"))
            var last = 0
            while (true) {
                val page = tx.inTenant(caller.tenantId) { batches.rows(caller.tenantId, id, null, last, 1000) }
                if (page.isEmpty()) break
                emit(page.joinToString("") { row -> row.view(plan, validator, view).let { v -> csvLine(listOf(v.number, v.status.text()) + v.cells.map { it.value ?: it.original } + v.issues.joinToString(" ")) } })
                last = page.last().number
            }
        }
    }

    // ---- decisiones ----
    suspend fun note(caller: Caller, id: UUID, text: String): List<LogEntry> = gate.allowAny(caller, setOf(Permission.INGESTION_OPERATE, Permission.BANK_UPLOAD, Permission.BANK_CORRECT)) { actor ->
        visible(caller, viewOf(caller, actor), id)
        batches.log(caller.tenantId, id, true, requiredText(text, "Observación", 1000), clock.instant(), actor.email)
        record(caller, actor, "import_batch.note_added", id)
        batches.history(caller.tenantId, id)
    }

    /** [values] son los campos corregidos, por identificador; null deja el campo vacío. Lo que venía en el archivo no cambia. */
    suspend fun correct(caller: Caller, id: UUID, number: Int, values: Map<String, String?>, version: Long): RowView = gate.allowAny(caller, setOf(Permission.INGESTION_OPERATE, Permission.BANK_CORRECT)) { actor ->
        locks.requireFree(caller, actor, lockType, id)
        val view = viewOf(caller, actor)
        val batch = visible(caller, view, id, lock = true)
        if (batch.status != BatchStatus.REVIEW) throw ConflictException("Solo se corrigen registros de un lote en revisión.")
        val plan = planOf(caller.tenantId, batch)!!
        val before = batches.row(caller.tenantId, id, number) ?: throw NotFoundException("No existe ese registro.")
        val fields = plan.columns.map { it.field }.toSet()
        if (values.isEmpty() || !fields.containsAll(values.keys)) throw InvalidInputException("Indica qué campos de la plantilla se corrigen.")
        if (values.values.any { (it?.length ?: 0) > 4000 }) throw InvalidInputException("El valor es demasiado largo.")
        val fixes = before.fixes + values
        val validator = RowValidator(plan)
        // Un problema de lectura guardado solo se resuelve corrigiendo ese campo.
        val reading = before.issues.filter { it.field != null && it.field !in fixes && it.message in READING_PROBLEMS }
        var checked = validator.check(RawRow(number, before.raw), fixes, reading)
        if (checked.valid && checked.key != null && batches.keyTaken(caller.tenantId, id, checked.key!!, number)) checked = checked.copy(issues = listOf(Issue(null, REPEATED)))
        val after = before.copy(fixes = fixes, data = checked.values, key = checked.key, status = if (checked.valid) RowStatus.VALID else RowStatus.REJECTED, issues = checked.issues, version = version)
        if (!batches.update(caller.tenantId, id, after)) throw staleVersion()
        batches.appendChange(caller.tenantId, id, number, before.data, after.data, clock.instant(), actor.email)
        batches.save(caller.tenantId, batch.copy(counts = batches.count(caller.tenantId, id)))
        record(caller, actor, "import_batch.row_corrected", id, after = mapOf("row" to number, "fields" to values.keys.sorted(), "status" to after.status.name))
        after.copy(version = version + 1).view(plan, validator, view)
    }

    /** Aplica los registros válidos. Los rechazados quedan fuera, con su motivo. */
    suspend fun approve(caller: Caller, id: UUID): BatchDetail = decide(caller, Permission.INGESTION_OPERATE, id) { actor, batch ->
        if (batch.status != BatchStatus.REVIEW) throw ConflictException("El lote no está en revisión.")
        if (batch.counts.valid == 0) throw ConflictException("El lote no tiene registros válidos.")
        batches.log(caller.tenantId, id, false, "Aprobado: ${batch.counts.valid} válido(s) y ${batch.counts.rejected} rechazado(s)", clock.instant(), actor.email)
        record(caller, actor, "import_batch.approved", id, after = mapOf("valid" to batch.counts.valid, "rejected" to batch.counts.rejected))
        batch.copy(status = BatchStatus.APPLYING, decidedId = actor.memberId, decidedEmail = actor.email)
    }

    /** El archivo original se conserva. */
    suspend fun discard(caller: Caller, id: UUID, reason: String): BatchDetail = decide(caller, Permission.INGESTION_OPERATE, id) { actor, batch ->
        if (!batch.status.discardable) throw ConflictException("El lote ya no se puede descartar.")
        discarded(caller, actor, batch, requiredText(reason, "Motivo", 300))
    }

    /** Deja seguir un archivo en cuarentena bajo la responsabilidad de quien lo libera. */
    suspend fun release(caller: Caller, id: UUID, reason: String): BatchDetail = decide(caller, Permission.INGESTION_CHANNELS, id) { actor, batch ->
        if (batch.status != BatchStatus.QUARANTINED) throw ConflictException("El lote no está en cuarentena.")
        if (batch.quarantine?.releasable != true) throw ConflictException("Un archivo con un programa malicioso no se libera. Pide a la institución que lo envíe limpio.")
        val why = requiredText(reason, "Motivo", 300)
        batches.log(caller.tenantId, id, false, "Liberado de la cuarentena: $why", clock.instant(), actor.email)
        record(caller, actor, "import_batch.released", id, mapOf("quarantine" to batch.quarantine.name), mapOf("reason" to why))
        batch.copy(status = BatchStatus.RECEIVED, released = true, detail = null)
    }

    suspend fun assignTemplate(caller: Caller, id: UUID, templateId: UUID): BatchDetail = decide(caller, Permission.INGESTION_OPERATE, id) { actor, batch ->
        if (batch.status != BatchStatus.NEEDS_TEMPLATE) throw ConflictException("El lote no está esperando una plantilla.")
        val name = usableTemplate(caller, batch.institutionId, templateId)
        batches.log(caller.tenantId, id, false, "Se eligió la plantilla «$name»", clock.instant(), actor.email)
        record(caller, actor, "import_batch.template_assigned", id, after = mapOf("template" to name))
        batch.copy(status = BatchStatus.RECEIVED, templateId = templateId, detail = null)
    }

    /** Lee otra vez el mismo original, en un lote nuevo; el anterior se descarta y conserva su resultado. */
    suspend fun reprocess(caller: Caller, id: UUID, templateId: UUID?): BatchDetail = gate.allow(caller, Permission.INGESTION_OPERATE) { actor ->
        locks.requireFree(caller, actor, lockType, id)
        val old = visible(caller, viewOf(caller, actor), id, lock = true)
        if (old.quarantine != null && !old.released) throw ConflictException("El archivo está en cuarentena.")
        if (old.status !in setOf(BatchStatus.REVIEW, BatchStatus.NEEDS_TEMPLATE, BatchStatus.FAILED, BatchStatus.DISCARDED)) throw ConflictException("Este lote no se puede volver a procesar.")
        requireOriginal(caller, old.fileId)
        if (templateId != null) usableTemplate(caller, old.institutionId, templateId)
        val next = Batch(
            UUID.randomUUID(), old.institutionId, old.fileId, old.parentId, old.channel, old.channelId, old.sender, actor.memberId, actor.email, clock.instant(), BatchStatus.RECEIVED, templateId, released = old.released,
        )
        batches.insert(caller.tenantId, next)
        if (old.status != BatchStatus.DISCARDED) batches.save(caller.tenantId, discarded(caller, actor, old, "Se volvió a procesar en otro lote"))
        batches.log(caller.tenantId, next.id, false, "Se vuelve a procesar un archivo recibido el ${old.createdAt.toString().take(10)}", clock.instant(), actor.email)
        record(caller, actor, "import_batch.reprocessed", next.id, after = mapOf("previousId" to id))
        detail(caller, next)
    }

    // ---- interno ----
    private suspend fun requireOriginal(caller: Caller, fileId: UUID) {
        if (batches.chunk(caller.tenantId, fileId, 0) == null) throw ConflictException("El archivo original ya se eliminó: cumplió su plazo de conservación.")
    }

    private suspend fun discarded(caller: Caller, actor: Actor, batch: Batch, why: String): Batch {
        batches.log(caller.tenantId, batch.id, false, "Descartado: $why", clock.instant(), actor.email)
        record(caller, actor, "import_batch.discarded", batch.id, mapOf("status" to batch.status.name), mapOf("reason" to why))
        return batch.copy(status = BatchStatus.DISCARDED, detail = why, decidedId = actor.memberId, decidedEmail = actor.email, finishedAt = clock.instant())
    }

    private suspend fun decide(caller: Caller, permission: Permission, id: UUID, change: suspend (Actor, Batch) -> Batch): BatchDetail = gate.allow(caller, permission) { actor ->
        locks.requireFree(caller, actor, lockType, id)
        val after = change(actor, visible(caller, viewOf(caller, actor), id, lock = true))
        batches.save(caller.tenantId, after)
        detail(caller, after)
    }

    override val lockKind get() = LockKind.IMPORT
    override val lockType get() = "import_batch"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.INGESTION_OPERATE)
        return visible(caller, viewOf(caller, actor), lockId(id)).let { Lockable(it.id.toString(), batches.file(caller.tenantId, it.fileId)!!.name) }
    }

    private suspend fun detail(caller: Caller, batch: Batch) = BatchDetail(batches.summary(caller.tenantId, batch.id)!!, batches.children(caller.tenantId, batch.id))

    private suspend fun <T> viewing(caller: Caller, action: suspend (Actor, DataView) -> T): T = gate.allowAny(caller, setOf(Permission.INGESTION_READ, Permission.BANK_PORTAL)) { actor -> action(actor, viewOf(caller, actor)) }

    private suspend fun viewOf(caller: Caller, actor: Actor) = DataView.of(actor, institutions.scope(caller, actor))

    private suspend fun visible(caller: Caller, view: DataView, id: UUID, lock: Boolean = false): Batch = batches.find(caller.tenantId, id, lock)?.takeIf { view.sees(it.institutionId) } ?: throw NotFoundException("No existe ese lote.")

    private suspend fun usableTemplate(caller: Caller, institutionId: UUID?, templateId: UUID): String =
        templates.find(caller.tenantId, templateId)?.takeIf { it.institutionId == institutionId && it.active && it.publishedVersion != null }?.name
            ?: throw InvalidInputException("La plantilla no existe, no está publicada o es de otra institución.")

    private suspend fun planOf(tenantId: UUID, batch: Batch): TemplatePlan? = batch.templateVersion?.let { templates.version(tenantId, batch.templateId!!, it)!!.plan }

    private fun ImportedRow.view(plan: TemplatePlan, validator: RowValidator, view: DataView): RowView {
        val originals = validator.originals(raw)
        val byField = issues.filter { it.field != null }.associateBy { it.field }
        fun shown(sensitive: Boolean, text: String?) = if (view.clear || !sensitive) text else text?.let(::hidden)
        return RowView(
            number, status, shown(plan.columns.any { it.key && it.sensitive }, key),
            plan.columns.map { c -> CellView(c.field, c.label, shown(c.sensitive, originals[c.field]), shown(c.sensitive, data[c.field]), c.field in fixes, byField[c.field]?.message) },
            validator.extras(raw).mapValues { shown(true, it.value) }, issues.map { i -> listOfNotNull(plan.columns.find { it.field == i.field }?.label, i.message).joinToString(": ") }, customerId, version,
        )
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "import_batch", id.toString(), before, after))

    private companion object { val UPLOADERS = setOf(Permission.INGESTION_OPERATE, Permission.BANK_UPLOAD) }
}

/** Excel guarda como mucho 15 cifras: lo que pasa de ahí ya llegó alterado. */
const val LOSSY_NUMBER = "Excel guardó este número redondeado y perdió cifras. Pide el archivo con la columna en formato de texto."

const val BROKEN_CELL = "La celda tiene un error de Excel."
private val READING_PROBLEMS = setOf(LOSSY_NUMBER, BROKEN_CELL)

internal fun hidden(value: String) = if (value.length <= 4) "•".repeat(value.length) else "•".repeat(value.length - 4) + value.takeLast(4)

private fun RowStatus.text() = when (this) {
    RowStatus.VALID -> "Válido"; RowStatus.REJECTED -> "Rechazado"; RowStatus.APPLIED -> "Aceptado"; RowStatus.EXISTING -> "Ya existía"; RowStatus.FAILED -> "No se pudo aplicar"
}
