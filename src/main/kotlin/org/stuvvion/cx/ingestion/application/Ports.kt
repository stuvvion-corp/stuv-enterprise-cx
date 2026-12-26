package org.stuvvion.cx.ingestion.application

import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.ingestion.domain.Batch
import org.stuvvion.cx.ingestion.domain.BatchStatus
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ColumnPlan
import org.stuvvion.cx.ingestion.domain.FileFormat
import org.stuvvion.cx.ingestion.domain.ImportedRow
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.ingestion.domain.LogEntry
import org.stuvvion.cx.ingestion.domain.RawRow
import org.stuvvion.cx.ingestion.domain.RowCounts
import org.stuvvion.cx.ingestion.domain.RowStatus
import org.stuvvion.cx.ingestion.domain.StoredFile
import org.stuvvion.cx.ingestion.domain.Template
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.ingestion.domain.TemplateStatus
import org.stuvvion.cx.ingestion.domain.TemplateVersion
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Lo que una persona alcanza a ver. [own]: también lo propio del espacio, que quien entra por el portal nunca ve. [clear]: sin enmascarar. */
data class DataView(val own: Boolean, val scope: InstitutionScope, val clear: Boolean) {
    fun sees(institutionId: UUID?) = if (institutionId == null) own else scope.sees(institutionId)

    companion object {
        private val STAFF = setOf(Permission.INGESTION_READ, Permission.INGESTION_OPERATE, Permission.INGESTION_TEMPLATES, Permission.INGESTION_APPROVE, Permission.INGESTION_CHANNELS)

        /** Quien entra por el portal ve completos los datos que su propia institución entregó. */
        fun of(actor: Actor, scope: InstitutionScope): DataView {
            val staff = actor.permissions.any { it in STAFF }
            return DataView(staff, scope, !staff || Permission.CUSTOMERS_SENSITIVE in actor.permissions)
        }
    }
}

// ---- persistencia ----
interface TemplateRepository {
    suspend fun all(tenantId: UUID): List<Template>
    /** Como [all], para una sola plantilla. [lock] la reserva hasta el final de la transacción. */
    suspend fun find(tenantId: UUID, id: UUID, lock: Boolean = false): Template?
    suspend fun insert(tenantId: UUID, template: Template)
    suspend fun update(tenantId: UUID, template: Template): Boolean
    suspend fun versions(tenantId: UUID, templateId: UUID): List<TemplateVersion>
    suspend fun version(tenantId: UUID, templateId: UUID, number: Int): TemplateVersion?
    suspend fun append(tenantId: UUID, templateId: UUID, version: TemplateVersion)
    suspend fun decide(tenantId: UUID, templateId: UUID, number: Int, status: TemplateStatus, by: UUID?, email: String?, at: Instant?, note: String?)
    /** Versiones publicadas de las plantillas activas de [institutionId]. */
    suspend fun published(tenantId: UUID, institutionId: UUID?): List<Pair<Template, TemplateVersion>>
}

data class BatchFilter(val status: BatchStatus? = null, val institutionId: UUID? = null)
data class BatchSummary(val batch: Batch, val fileName: String, val fileSize: Long, val templateName: String?, val institutionName: String?)
/** [token] acredita que quien escribe sigue siendo quien tomó el lote. */
data class Claim(val batch: Batch, val token: Long, val attempts: Int)
/** Un registro aceptado de una institución. */
data class AcceptedRecord(val batchId: UUID, val number: Int, val institutionName: String?, val fileName: String, val receivedAt: Instant, val row: ImportedRow, val templateId: UUID, val templateVersion: Int)

interface BatchRepository {
    suspend fun insert(tenantId: UUID, file: StoredFile)
    suspend fun appendChunk(tenantId: UUID, fileId: UUID, position: Int, data: ByteArray)
    suspend fun chunk(tenantId: UUID, fileId: UUID, position: Int): ByteArray?
    suspend fun file(tenantId: UUID, id: UUID): StoredFile?
    /** El mismo contenido ya había llegado antes de esa institución y no se descartó. */
    suspend fun arrivedBefore(tenantId: UUID, file: StoredFile): Boolean

    suspend fun insert(tenantId: UUID, batch: Batch)
    suspend fun find(tenantId: UUID, id: UUID, lock: Boolean = false): Batch?
    suspend fun summary(tenantId: UUID, id: UUID): BatchSummary?
    suspend fun page(tenantId: UUID, view: DataView, filter: BatchFilter, after: UUID?, limit: Int): List<BatchSummary>
    suspend fun children(tenantId: UUID, id: UUID): List<BatchSummary>
    suspend fun totals(tenantId: UUID, view: DataView): Map<BatchStatus, Long>
    /** Guarda lo que puede cambiar de un lote y suelta su reserva. */
    suspend fun save(tenantId: UUID, batch: Batch)

    suspend fun claim(tenantId: UUID, now: Instant, until: Instant): Claim?
    /** false = otro proceso tomó el lote: hay que dejar de escribir. */
    suspend fun renew(tenantId: UUID, batchId: UUID, token: Long, until: Instant): Boolean

    /** Repetir una fila ya guardada no la cambia: un proceso reiniciado empieza de nuevo sin duplicar. */
    suspend fun insertRows(tenantId: UUID, batchId: UUID, rows: List<ImportedRow>)
    suspend fun rows(tenantId: UUID, batchId: UUID, status: RowStatus?, after: Int, limit: Int): List<ImportedRow>
    suspend fun row(tenantId: UUID, batchId: UUID, number: Int): ImportedRow?
    suspend fun update(tenantId: UUID, batchId: UUID, row: ImportedRow): Boolean
    suspend fun appendChange(tenantId: UUID, batchId: UUID, number: Int, before: Map<String, String?>, after: Map<String, String?>, at: Instant, by: String)
    /** Otra fila del lote, distinta de [except], tiene esa clave y es válida. */
    suspend fun keyTaken(tenantId: UUID, batchId: UUID, key: String, except: Int): Boolean
    /** Da por aceptadas todas las válidas. */
    suspend fun acceptAll(tenantId: UUID, batchId: UUID)
    suspend fun count(tenantId: UUID, batchId: UUID): RowCounts
    suspend fun records(tenantId: UUID, view: DataView, search: String, limit: Int): List<AcceptedRecord>

    suspend fun log(tenantId: UUID, batchId: UUID, note: Boolean, text: String, at: Instant, by: String)
    suspend fun history(tenantId: UUID, batchId: UUID): List<LogEntry>
}

/** Un archivo en el servidor de una institución. Si cambia de tamaño o de fecha, es otro. */
data class RemoteFile(val name: String, val size: Long, val modifiedAt: Instant)

interface IntakeChannelRepository {
    suspend fun all(tenantId: UUID): List<IntakeChannel>
    suspend fun find(tenantId: UUID, id: UUID): IntakeChannel?
    suspend fun insert(tenantId: UUID, channel: IntakeChannel, secret: ByteArray?)
    /** [secret] null = conserva el que haya. */
    suspend fun update(tenantId: UUID, channel: IntakeChannel, secret: ByteArray?): Boolean
    suspend fun secret(tenantId: UUID, id: UUID): ByteArray?
    suspend fun used(tenantId: UUID, id: UUID, at: Instant, error: String?)
    /** De [files], los que ese canal todavía no se llevó. */
    suspend fun unseen(tenantId: UUID, id: UUID, files: List<RemoteFile>): List<RemoteFile>
    suspend fun fetched(tenantId: UUID, id: UUID, file: RemoteFile, at: Instant)
    /** Reserva los buzones o servidores que toca revisar, y fija su próxima revisión en [next]. */
    suspend fun takeDue(tenantId: UUID, kind: Channel, now: Instant, next: Instant): List<IntakeChannel>
}

enum class IngestionWork { BATCHES, MAIL, PULL }

/** Lo único que se consulta fuera de un espacio. */
interface IngestionDirectory {
    suspend fun tenantsWith(work: IngestionWork): List<UUID>
    /** Espacio y canal activo de una clave de API o un usuario de SFTP. */
    suspend fun channel(kind: Channel, handle: String): Pair<UUID, UUID>?
}

// ---- archivos ----
/** Qué es un archivo según su contenido, no según su nombre. */
enum class FileKind { XLSX, XLS, TEXT, JSON, XML, ZIP, UNKNOWN }

/** [suspicion] = por qué no debe seguir sin que alguien lo mire. */
data class Detected(val kind: FileKind, val suspicion: String?)

data class Slice(val name: String, val start: Int, val length: Int)
data class ReadOptions(
    val format: FileFormat, val charset: String? = null, val delimiter: String? = null, val quoted: Boolean = true, val sheet: String? = null, val headerRow: Int? = null, val firstRow: Int = 1,
    val recordPath: String? = null, val ignorePrefix: String? = null, val decimalComma: Boolean = false, val slices: List<Slice> = emptyList(),
)
fun TemplatePlan.reading() = ReadOptions(
    format, charset, delimiter, quoted, sheet, headerRow, firstRow, recordPath, ignorePrefix, decimalComma, columns.mapNotNull { c -> c.start?.let { Slice(c.field, it, c.length!!) } },
)

/** Lo que se ve en un archivo desconocido. [columns] es una propuesta que la persona revisa; un número nunca se propone como tal, para no perder ceros. */
data class Inspection(
    val kind: FileKind, val format: FileFormat?, val charset: String?, val delimiter: String?, val sheets: List<String>, val headerRow: Int?, val recordPath: String?, val headers: List<String>,
    val warnings: List<String>, val sample: List<List<String?>>, val columns: List<ColumnPlan>,
)

/** Lee del disco: se llama siempre fuera de los hilos que atienden peticiones. */
interface FileTools {
    fun detect(file: Path, name: String): Detected
    /** [onHeader] recibe los encabezados tal como vienen (vacío si no hay); [onRow] devuelve false para dejar de leer. */
    suspend fun read(file: Path, kind: FileKind, options: ReadOptions, onHeader: suspend (List<String?>) -> Unit, onRow: suspend (RawRow) -> Boolean)
    suspend fun inspect(file: Path, name: String): Inspection
    /** Extrae los archivos de un ZIP en [directory], con límites de cantidad y tamaño. */
    fun extract(file: Path, directory: Path): List<Pair<String, Path>>
}

sealed interface Scan {
    data object Clean : Scan
    data object NotScanned : Scan
    data class Infected(val name: String) : Scan
}
/** Antivirus. Si está configurado y no responde, falla: el archivo espera, no pasa sin analizar. */
fun interface MalwareScanner { suspend fun scan(file: Path): Scan }

/** Cifra las contraseñas de los buzones. */
interface ChannelSecrets {
    val ready: Boolean
    fun seal(text: String, owner: UUID): ByteArray
    fun open(sealed: ByteArray, owner: UUID): String
}

/** Comprueba que una clave pública SSH se puede usar. */
interface PublicKeyCheck {
    fun valid(key: String): Boolean
    /** Clave privada que se puede leer sin contraseña. */
    fun validPrivate(key: String): Boolean
}
