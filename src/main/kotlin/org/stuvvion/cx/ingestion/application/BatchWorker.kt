package org.stuvvion.cx.ingestion.application

import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.backoffice.api.BankOperations
import org.stuvvion.cx.backoffice.api.Reported
import org.stuvvion.cx.backoffice.api.ReportedOperation
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.ImportedCustomer
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.ingestion.domain.Batch
import org.stuvvion.cx.ingestion.domain.BatchStatus
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ImportTarget
import org.stuvvion.cx.ingestion.domain.ImportedRow
import org.stuvvion.cx.ingestion.domain.Issue
import org.stuvvion.cx.ingestion.domain.Quarantine
import org.stuvvion.cx.ingestion.domain.RowStatus
import org.stuvvion.cx.ingestion.domain.RowValidator
import org.stuvvion.cx.ingestion.domain.ScanResult

import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.ingestion.domain.TemplateVersion
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.CxException

/** Otro proceso tomó el lote: este deja de escribir, sin error. */
private class LostClaim : RuntimeException()

/**
 * Procesa los lotes en segundo plano, fuera de los hilos que atienden peticiones y llamadas. Cada paso se puede repetir:
 * si el proceso se cae, otro retoma el lote cuando vence su reserva.
 */
class BatchWorker(
    private val batches: BatchRepository, private val templates: TemplateRepository, private val directory: IngestionDirectory, private val intake: IntakeService, private val files: FileTools, private val scanner: MalwareScanner,
    private val customers: Customers, private val operations: BankOperations, private val events: EventPublisher, private val audit: AuditTrail, private val spool: Spool, private val tx: TenantTransaction, private val clock: Clock, private val maxRows: Int,
    private val onFailure: (Exception) -> Unit,
) {
    /** Un paso por espacio, para que uno con mucho trabajo no deje esperando a los demás. false = no había nada. */
    suspend fun round(): Boolean = directory.tenantsWith(IngestionWork.BATCHES).shuffled().map { step(it) }.any { it }

    private suspend fun step(tenantId: UUID): Boolean {
        val claim = tx.inTenant(tenantId) { batches.claim(tenantId, clock.instant(), clock.instant() + LEASE) } ?: return false
        val work = Work(tenantId, claim)
        try {
            if (claim.attempts > MAX_ATTEMPTS) work.fail("No se pudo procesar después de $MAX_ATTEMPTS intentos. Vuelve a procesarlo o pide ayuda a soporte.")
            else when (claim.batch.status) {
                BatchStatus.RECEIVED -> work.open()
                BatchStatus.VALIDATING -> work.validate()
                BatchStatus.APPLYING -> work.apply()
                else -> error("estado inesperado")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LostClaim) {
            // Nada que hacer: el otro proceso sigue.
        } catch (e: CxException) {
            work.fail(e.message!!)
        } catch (e: Exception) {
            onFailure(e)
            // Se reintenta cuando venza esta reserva corta.
            tx.inTenant(tenantId) { batches.renew(tenantId, claim.batch.id, claim.token, clock.instant() + RETRY.multipliedBy(claim.attempts.toLong())) }
        }
        return true
    }

    private inner class Work(private val tenantId: UUID, private val claim: Claim) {
        private val batch = claim.batch

        /** Todo lo que escribe pasa por aquí: comprueba que el lote sigue siendo suyo. */
        private suspend fun <T> writing(block: suspend () -> T): T = tx.inTenant(tenantId) {
            if (!batches.renew(tenantId, batch.id, claim.token, clock.instant() + LEASE)) throw LostClaim()
            block()
        }

        suspend fun fail(message: String) = try { move(batch.copy(status = BatchStatus.FAILED, detail = message, finishedAt = clock.instant()), "No se pudo procesar: $message") } catch (_: LostClaim) { }

        private suspend fun move(next: Batch, text: String, also: suspend () -> Unit = {}) = writing {
            also()
            batches.save(tenantId, next)
            batches.log(tenantId, batch.id, false, text, clock.instant(), SYSTEM)
        }

        private suspend fun <T> original(use: suspend (Path, String) -> T): T {
            val stored = tx.inTenant(tenantId) { batches.file(tenantId, batch.fileId)!! }
            return spool.temporary { path -> intake.fetch(tenantId, stored.id, path) { read -> tx.inTenant(tenantId) { read() } }; use(path, stored.name) }
        }

        // ---- 1. qué es y si se puede confiar en él ----
        suspend fun open() = original { path, name ->
            val scan = when (val result = scanner.scan(path)) {
                is Scan.Infected -> return@original quarantine(Quarantine.INFECTED, "El antivirus encontró ${result.name}", ScanResult.INFECTED)
                Scan.Clean -> ScanResult.CLEAN
                Scan.NotScanned -> ScanResult.NOT_SCANNED
            }
            val stored = tx.inTenant(tenantId) { batches.file(tenantId, batch.fileId)!! }
            if (!batch.released && tx.inTenant(tenantId) { batches.arrivedBefore(tenantId, stored) }) return@original quarantine(Quarantine.DUPLICATE, "Este mismo archivo ya se había recibido", scan)
            val detected = withContext(spool.files) { files.detect(path, name) }
            if (!batch.released && detected.suspicion != null) return@original quarantine(Quarantine.SUSPICIOUS, detected.suspicion, scan)
            when (detected.kind) {
                FileKind.UNKNOWN -> fail("El archivo no es de un tipo que se pueda leer.")
                FileKind.ZIP -> unpack(path, scan)
                else -> choose(path, name, detected.kind, scan)
            }
        }

        private suspend fun quarantine(why: Quarantine, detail: String, scan: ScanResult) {
            move(batch.copy(status = BatchStatus.QUARANTINED, quarantine = why, detail = detail, scan = scan), "En cuarentena: $detail") { record("import_batch.quarantined", mapOf("quarantine" to why.name)) }
        }

        private suspend fun unpack(path: Path, scan: ScanResult) = spool.folder { directory ->
            val inside = withContext(spool.files) { files.extract(path, directory) }
            val spooled = inside.map { (name, file) -> name to withContext(spool.files) { SpooledFile(file, Files.size(file), sha256(file)) } }
            move(batch.copy(status = BatchStatus.EXTRACTED, scan = scan, finishedAt = clock.instant()), "Contenía ${inside.size} archivo(s)") {
                spooled.forEach { (name, file) ->
                    intake.accept(Arrival(tenantId, batch.institutionId, batch.templateId, name, batch.channel, batch.channelId, batch.sender, batch.actorId, batch.actorEmail, claim.correlation(), parent = batch), file)
                }
            }
        }

        private suspend fun choose(path: Path, name: String, kind: FileKind, scan: ScanResult) {
            val candidates = tx.inTenant(tenantId) { templates.published(tenantId, batch.institutionId) }
            val wanted = batch.templateId
            val matching = if (wanted != null) candidates.filter { it.first.id == wanted } else candidates.filter { withContext(spool.files) { recognizes(it.second.plan, path, name, kind) } }
            val (template, version) = matching.singleOrNull() ?: return move(
                batch.copy(status = BatchStatus.NEEDS_TEMPLATE, scan = scan, templateId = null, detail = if (matching.isEmpty()) "Ninguna plantilla publicada corresponde a este archivo." else "Corresponde a varias plantillas: ${matching.joinToString { it.first.name }}."),
                "Falta elegir la plantilla",
            )
            version.plan.mismatch(kind)?.let { return fail(it) }
            move(batch.copy(status = BatchStatus.VALIDATING, scan = scan, templateId = template.id, templateVersion = version.number, detail = null), "Se lee con la plantilla «${template.name}», versión ${version.number}")
        }

        /** Solo por señales claras: el nombre del archivo o todos los encabezados. Si hay duda, decide una persona. */
        private suspend fun recognizes(plan: TemplatePlan, path: Path, name: String, kind: FileKind): Boolean {
            if (!plan.acceptsName(name) || plan.mismatch(kind) != null) return false
            if (!plan.format.nested && plan.headerRow == null) return plan.fileName != null
            val validator = RowValidator(plan)
            var fits = false
            return try {
                files.read(path, kind, plan.reading(), { headers -> if (plan.headerRow != null) fits = validator.headerProblems(headers).isEmpty() }) { row ->
                    if (plan.format.nested) fits = validator.headerProblems(row.values.keys.toList()).isEmpty()
                    false
                }
                fits
            } catch (_: CxException) { false }
        }

        // ---- 2. leer y validar ----
        suspend fun validate() = original { path, name ->
            val version = version()
            val plan = version.plan
            val validator = RowValidator(plan)
            val kind = withContext(spool.files) { files.detect(path, name).kind }
            val keys = HashSet<String>()
            val page = ArrayList<ImportedRow>(PAGE)
            var notices = emptyList<String>()
            var total = 0
            suspend fun flush() { if (page.isNotEmpty()) { writing { batches.insertRows(tenantId, batch.id, page) }; page.clear() } }
            withContext(spool.files) {
                files.read(path, kind, plan.reading(), { headers ->
                    if (plan.headerRow != null) {
                        validator.headerProblems(headers).takeIf { it.isNotEmpty() }?.let { throw unreadable(it.joinToString(" ")) }
                        notices = validator.headerNotices(headers)
                    }
                }) { raw ->
                    if (++total > maxRows) throw unreadable("El archivo tiene más de $maxRows registros. Divídelo en varios.")
                    val row = validator.check(raw).unrepeated(keys)
                    page += ImportedRow(raw.number, raw.values, emptyMap(), row.values, row.key, if (row.valid) RowStatus.VALID else RowStatus.REJECTED, row.issues, null, 1)
                    if (page.size == PAGE) flush()
                    true
                }
                flush()
            }
            if (total == 0) return@original fail("El archivo no tiene registros.")
            val counts = tx.inTenant(tenantId) { batches.count(tenantId, batch.id) }
            // El correo nunca se aprueba solo: es un medio de transporte, no una prueba de quién lo envía.
            val automatic = plan.autoApprove && counts.rejected == 0 && notices.isEmpty() && batch.channel != Channel.EMAIL && !batch.released
            val next = batch.copy(counts = counts, detail = notices.joinToString(" ").ifEmpty { null })
            val result = "Se leyeron ${counts.total} registro(s): ${counts.valid} válido(s) y ${counts.rejected} rechazado(s)"
            if (automatic) move(next.copy(status = BatchStatus.APPLYING, decidedId = version.decidedBy, decidedEmail = version.decidedEmail), "$result. Se aprueba solo, como indica la plantilla")
            else move(next.copy(status = BatchStatus.REVIEW), result)
        }

        // ---- 3. aplicar lo aprobado ----
        suspend fun apply() {
            val plan = version().plan
            if (plan.target == ImportTarget.RECORDS) writing { batches.acceptAll(tenantId, batch.id) }
            else while (true) {
                val pending = tx.inTenant(tenantId) { batches.rows(tenantId, batch.id, RowStatus.VALID, 0, APPLY) }
                if (pending.isEmpty()) break
                try {
                    writing { pending.forEach { use(plan, it) } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LostClaim) {
                    throw e
                } catch (_: Exception) {
                    // Una fila deshizo el grupo: se repite de una en una para apartar solo la que falla.
                    pending.forEach { row -> alone(plan, row) }
                }
            }
            writing {
                val done = batch.copy(status = BatchStatus.COMPLETED, counts = batches.count(tenantId, batch.id), finishedAt = clock.instant())
                batches.save(tenantId, done)
                val c = done.counts
                val text = "Terminado: " + when (plan.target) {
                    ImportTarget.RECORDS -> "${c.applied} aceptados y ${c.rejected} rechazados"
                    ImportTarget.CUSTOMERS -> "${c.applied} clientes nuevos, ${c.existing} que ya existían, ${c.rejected} rechazados y ${c.failed} que no se pudieron aplicar"
                    ImportTarget.OPERATIONS -> "${c.applied} operaciones nuevas o con cambios, ${c.existing} sin novedades, ${c.rejected} rechazadas y ${c.failed} que no se pudieron aplicar"
                }
                batches.log(tenantId, batch.id, false, text, clock.instant(), SYSTEM)
                record("import_batch.completed", mapOf("applied" to c.applied, "existing" to c.existing, "rejected" to c.rejected, "failed" to c.failed))
                events.publish(
                    DomainEvent(
                        tenantId, "ImportBatchCompleted", batch.id, batch.decidedEmail!!, claim.correlation(),
                        mapOf("target" to plan.target.name, "institutionId" to batch.institutionId, "templateId" to batch.templateId, "templateVersion" to batch.templateVersion, "applied" to c.applied, "existing" to c.existing, "rejected" to c.rejected, "failed" to c.failed),
                    ),
                )
            }
        }

        private suspend fun alone(plan: TemplatePlan, row: ImportedRow) = try {
            writing { use(plan, row) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LostClaim) {
            throw e
        } catch (e: Exception) {
            if (e !is CxException) onFailure(e)
            writing { batches.update(tenantId, batch.id, row.copy(status = RowStatus.FAILED, issues = listOf(Issue(null, (e as? CxException)?.message ?: "No se pudo guardar.")))) }
            Unit
        }

        private suspend fun use(plan: TemplatePlan, row: ImportedRow) = if (plan.target == ImportTarget.OPERATIONS) operation(plan, row) else customer(plan, row)

        private var receivedAt: Instant? = null

        private suspend fun operation(plan: TemplatePlan, row: ImportedRow) {
            // Volver a procesar un archivo antiguo no lo hace más reciente: vale el día en que llegó.
            val received = receivedAt ?: batches.file(tenantId, batch.fileId)!!.receivedAt.also { receivedAt = it }
            val extra = plan.columns.filter { !it.key && !it.sensitive && it.field !in TemplatePlan.OPERATION_FIELDS }.mapNotNull { c -> row.data[c.field]?.let { c.label to it } }.toMap()
            val result = operations.report(
                claim.caller(tenantId), responsible(),
                ReportedOperation(
                    batch.institutionId, row.key!!, row.data[TemplatePlan.STATUS], row.data[TemplatePlan.STATUS_DATE]?.let(LocalDate::parse), row.data[TemplatePlan.REASON], row.data[TemplatePlan.PRODUCT],
                    row.data[TemplatePlan.AMOUNT]?.let(::BigDecimal), row.data[TemplatePlan.NAME], row.data[TemplatePlan.DOCUMENT], extra, received, batch.id, row.number,
                ),
            )
            batches.update(tenantId, batch.id, row.copy(status = if (result == Reported.SAME) RowStatus.EXISTING else RowStatus.APPLIED))
        }

        private suspend fun customer(plan: TemplatePlan, row: ImportedRow) {
            val outcome = customers.import(
                claim.caller(tenantId), responsible(),
                ImportedCustomer(
                    batch.institutionId, plan.customerKind, row.data.getValue(TemplatePlan.NAME)!!, row.data[TemplatePlan.DOCUMENT], row.data[TemplatePlan.EMAIL], row.data[TemplatePlan.PHONE],
                    plan.consents.map { it.channel to it.purpose }, plan.consentEvidence,
                ),
            )
            batches.update(tenantId, batch.id, row.copy(status = if (outcome.created) RowStatus.APPLIED else RowStatus.EXISTING, customerId = outcome.customerId))
        }

        private suspend fun version(): TemplateVersion = tx.inTenant(tenantId) { templates.version(tenantId, batch.templateId!!, batch.templateVersion!!)!! }

        /** Quien aprobó el lote responde de lo que se aplica. */
        private fun responsible() = Actor(batch.decidedId!!, batch.decidedEmail!!, batch.decidedEmail, emptySet())

        private suspend fun record(action: String, after: Map<String, Any?>) =
            audit.record(AuditEntry(tenantId, batch.decidedId ?: batch.actorId, batch.decidedEmail ?: batch.actorEmail, claim.correlation(), action, "import_batch", batch.id.toString(), after = after))
    }

    private fun Claim.correlation() = "lote-${batch.id}"
    /** No hay petición ni token: el trabajo se hace en nombre de quien aprobó. */
    private fun Claim.caller(tenantId: UUID) = Caller(tenantId, batch.decidedId!!, false, correlation(), "")
    private fun unreadable(message: String) = org.stuvvion.cx.shared.domain.InvalidInputException(message)

    private companion object {
        val LEASE: Duration = Duration.ofMinutes(5)
        val RETRY: Duration = Duration.ofSeconds(30)
        const val MAX_ATTEMPTS = 3
        const val PAGE = 500
        const val APPLY = 50
        const val SYSTEM = "Sistema"
    }
}

internal fun sha256(file: Path): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { input -> val buffer = ByteArray(65_536); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
    return hex(digest.digest())
}
