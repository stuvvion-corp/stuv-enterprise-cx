package org.stuvvion.cx.ingestion.application

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.ingestion.domain.Batch
import org.stuvvion.cx.ingestion.domain.BatchStatus
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.ingestion.domain.Quarantine
import org.stuvvion.cx.ingestion.domain.StoredFile
import org.stuvvion.cx.shared.domain.InvalidInputException

data class SpooledFile(val path: Path, val size: Long, val sha256: String)

/** Carpeta de paso, solo mientras se recibe o se lee un archivo. El original vive en la base de datos. */
class Spool(private val directory: Path, val maxBytes: Long) {
    /** Hilos aparte y pocos: leer archivos no compite con las llamadas ni con las peticiones. */
    val files: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(4)

    /** Recibe sin guardar en memoria y sin ocupar una conexión a la base mientras llega. */
    suspend fun <T> receive(content: Flow<ByteArray>, use: suspend (SpooledFile) -> T): T = temporary { path ->
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        withContext(files) {
            Files.newOutputStream(path).use { out ->
                content.collect { bytes ->
                    size += bytes.size
                    if (size > maxBytes) throw InvalidInputException("El archivo supera el máximo de ${maxBytes / 1_048_576} MB.")
                    digest.update(bytes)
                    out.write(bytes)
                }
            }
        }
        if (size == 0L) throw InvalidInputException("El archivo está vacío.")
        use(SpooledFile(path, size, hex(digest.digest())))
    }

    suspend fun <T> temporary(use: suspend (Path) -> T): T {
        val path = withContext(files) { Files.createDirectories(directory); Files.createTempFile(directory, "archivo", ".tmp") }
        return try { use(path) } finally { withContext(NonCancellable + files) { Files.deleteIfExists(path) } }
    }

    suspend fun <T> folder(use: suspend (Path) -> T): T {
        val path = withContext(files) { Files.createDirectories(directory); Files.createTempDirectory(directory, "zip") }
        return try { use(path) } finally { withContext(NonCancellable + files) { path.toFile().deleteRecursively() } }
    }
}

internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
internal fun fingerprint(text: String) = hex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))

/** Quién entrega un archivo y por dónde. [distrust] = llega ya en cuarentena, con el motivo. */
data class Arrival(
    val tenantId: UUID, val institutionId: UUID?, val templateId: UUID?, val name: String, val channel: Channel, val channelId: UUID?, val sender: String, val actorId: UUID, val actorEmail: String,
    val correlationId: String, val distrust: String? = null, val parent: Batch? = null,
)

/** Entrada única de todos los canales. Guarda el original y deja el lote en cola; nada se interpreta todavía. */
class IntakeService(private val batches: BatchRepository, private val audit: AuditTrail, private val spool: Spool, private val clock: Clock) {
    /** Se llama dentro de la transacción del espacio. */
    suspend fun accept(arrival: Arrival, file: SpooledFile): Batch {
        val now = clock.instant()
        val stored = StoredFile(UUID.randomUUID(), arrival.institutionId, safeName(arrival.name), file.size, file.sha256, now)
        batches.insert(arrival.tenantId, stored)
        withContext(spool.files) { Files.newInputStream(file.path) }.use { input ->
            var position = 0
            while (true) {
                val chunk = withContext(spool.files) { input.readNBytes(CHUNK) }
                if (chunk.isEmpty()) break
                batches.appendChunk(arrival.tenantId, stored.id, position++, chunk)
            }
        }
        val batch = Batch(
            UUID.randomUUID(), arrival.institutionId, stored.id, arrival.parent?.id, arrival.channel, arrival.channelId, arrival.sender, arrival.actorId, arrival.actorEmail, now,
            if (arrival.distrust == null) BatchStatus.RECEIVED else BatchStatus.QUARANTINED, arrival.templateId, released = arrival.parent?.released ?: false,
            quarantine = arrival.distrust?.let { Quarantine.UNTRUSTED_SENDER }, detail = arrival.distrust,
        )
        batches.insert(arrival.tenantId, batch)
        batches.log(arrival.tenantId, batch.id, false, "Llegó «${stored.name}» por ${arrival.channel.text()}", now, arrival.sender)
        arrival.distrust?.let { batches.log(arrival.tenantId, batch.id, false, "En cuarentena: $it", now, arrival.sender) }
        audit.record(
            AuditEntry(
                arrival.tenantId, arrival.actorId, arrival.actorEmail, arrival.correlationId, "import_batch.received", "import_batch", batch.id.toString(),
                after = mapOf("file" to stored.name, "sha256" to stored.sha256, "size" to stored.size, "channel" to arrival.channel.name, "sender" to arrival.sender, "institutionId" to arrival.institutionId, "status" to batch.status.name),
            ),
        )
        return batch
    }

    /** Copia el original a [target]. Cada parte se lee en su propia transacción, que abre [tx]. */
    suspend fun fetch(tenantId: UUID, fileId: UUID, target: Path, tx: suspend (suspend () -> ByteArray?) -> ByteArray?) {
        withContext(spool.files) { Files.newOutputStream(target) }.use { out ->
            var position = 0
            while (true) {
                val index = position++
                val chunk = tx { batches.chunk(tenantId, fileId, index) } ?: break
                withContext(spool.files) { out.write(chunk) }
            }
        }
    }

    companion object {
        const val CHUNK = 1_048_576
        /** Solo el nombre, sin carpetas ni caracteres de control. */
        fun safeName(name: String) = name.substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }.trim().takeLast(200).ifEmpty { "archivo" }
    }
}

fun Channel.text() = when (this) { Channel.WEB -> "la aplicación"; Channel.API -> "API"; Channel.SFTP -> "SFTP"; Channel.EMAIL -> "correo"; Channel.SFTP_PULL -> "el servidor SFTP de la institución" }

fun IntakeChannel.arrival(tenantId: UUID, name: String, sender: String, distrust: String? = null) =
    Arrival(tenantId, institutionId, plan.templateId, name, kind, id, sender, ownerId, ownerEmail, UUID.randomUUID().toString(), distrust)
