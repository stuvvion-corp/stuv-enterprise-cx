package org.stuvvion.cx.omnichannel.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** Una dirección en un canal. [customerId] lo decide una persona. [email] lo escribió quien usa el chat web: orienta, no identifica. */
data class Contact(val id: UUID, val channelId: UUID, val address: String, val name: String?, val email: String?, val customerId: UUID?, val optedOutAt: Instant?)

enum class Origin { INBOUND, OUTBOUND }
enum class ConversationStatus { QUEUED, ASSIGNED, CLOSED }

/** [awaitingSince] = desde cuándo espera respuesta la persona, con plazo hasta [dueAt]. [escalatedAt] = ese plazo se venció y se avisó. [seenSeq] = último mensaje que vio quien atiende. */
data class Conversation(
    val id: UUID, val institutionId: UUID?, val channelId: UUID, val contactId: UUID, val customerId: UUID?, val queueId: UUID, val origin: Origin, val purpose: Purpose, val subject: String?,
    val status: ConversationStatus, val priority: Int, val agentId: UUID?, val createdAt: Instant, val assignedAt: Instant? = null, val firstDueAt: Instant? = null, val firstReplyAt: Instant? = null,
    val awaitingSince: Instant? = null, val dueAt: Instant? = null, val escalatedAt: Instant? = null, val lastMessageAt: Instant = createdAt, val lastInboundAt: Instant? = null, val seenSeq: Long = 0,
    val closedAt: Instant? = null, val dispositionId: UUID? = null, val dispositionVersion: Long? = null, val result: String? = null, val notes: String? = null, val endReason: String? = null,
) {
    /** Escribió la persona. El plazo corre desde el primer mensaje sin contestar, no desde el último. */
    fun received(at: Instant, due: Instant): Conversation = copy(
        lastMessageAt = at, lastInboundAt = at, awaitingSince = awaitingSince ?: at, dueAt = dueAt ?: due, firstDueAt = firstDueAt ?: due.takeIf { firstReplyAt == null },
    )

    /** Contestó una persona del equipo. Los mensajes automáticos no cuentan. */
    fun answered(at: Instant) = copy(lastMessageAt = at, firstReplyAt = firstReplyAt ?: at, awaitingSince = null, dueAt = null, escalatedAt = null)

    fun assigned(to: UUID, at: Instant) = copy(status = ConversationStatus.ASSIGNED, agentId = to, assignedAt = at)
    fun queued(queue: UUID) = copy(status = ConversationStatus.QUEUED, queueId = queue, agentId = null, assignedAt = null)

    /** ¿Admite texto libre, o solo una plantilla aprobada? */
    fun open(kind: ChannelKind, now: Instant) = !kind.window || (lastInboundAt != null && now < lastInboundAt + WINDOW)

    companion object { val WINDOW: Duration = Duration.ofHours(24) }
}

enum class MessageDirection { IN, OUT, NOTE }
enum class MessageStatus {
    RECEIVED, INTERNAL, PENDING, SENDING, SENT, DELIVERED, READ, FAILED;

    /** Los avisos del proveedor pueden llegar desordenados: nunca se retrocede. */
    fun advancesTo(next: MessageStatus) = when (next) {
        SENT, DELIVERED, READ -> this in setOf(PENDING, SENDING, SENT, DELIVERED, READ) && next.ordinal > ordinal
        FAILED -> this == PENDING || this == SENDING || this == SENT
        else -> false
    }
}

data class Message(
    val id: UUID, val conversationId: UUID, val channelId: UUID, val direction: MessageDirection, val authorId: UUID?, val body: String, val status: MessageStatus, val createdAt: Instant,
    val templateId: UUID? = null, val templateVersion: Long? = null, val templateValues: Map<String, String>? = null, val externalId: String? = null, val attempts: Int = 0, val nextAttemptAt: Instant? = null,
    val error: String? = null, val sentAt: Instant? = null, val seq: Long = 0,
)

data class Attachment(val id: UUID, val conversationId: UUID, val messageId: UUID?, val file: String, val name: String, val contentType: String, val bytes: Long)

/** Lo único que se guarda como adjunto. Se mira el contenido, no el nombre ni lo que diga quien lo envía. */
enum class FileType(val contentType: String, private val matches: (ByteArray) -> Boolean) {
    JPEG("image/jpeg", { it.at(0, 0xFF, 0xD8, 0xFF) }),
    PNG("image/png", { it.at(0, 0x89, 0x50, 0x4E, 0x47) }),
    GIF("image/gif", { it.at(0, "GIF8") }),
    WEBP("image/webp", { it.at(0, "RIFF") && it.at(8, "WEBP") }),
    PDF("application/pdf", { it.at(0, "%PDF") }),
    OGG("audio/ogg", { it.at(0, "OggS") }),
    MP3("audio/mpeg", { it.at(0, "ID3") || it.at(0, 0xFF, 0xFB) }),
    MP4("video/mp4", { it.at(4, "ftyp") }),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", { it.at(0, "PK") }),
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", { it.at(0, "PK") }),
    TEXT("text/plain", { bytes -> bytes.none { it == 0.toByte() } });

    companion object {
        const val MAX_BYTES = 10 * 1024 * 1024

        fun of(declared: String, bytes: ByteArray): FileType {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) throw InvalidInputException("Un adjunto pesa como máximo 10 MB y no puede estar vacío.")
            val type = declared.substringBefore(';').trim().lowercase()
            return entries.find { it.contentType == type && it.matches(bytes) } ?: throw InvalidInputException("Ese tipo de archivo no se admite o su contenido no corresponde.")
        }

        fun name(raw: String) = requiredText(raw.substringAfterLast('/').substringAfterLast('\\').replace("\"", "'"), "Nombre del archivo", 150)
    }
}

private fun ByteArray.at(from: Int, vararg expected: Int) = size >= from + expected.size && expected.indices.all { this[from + it] == expected[it].toByte() }
private fun ByteArray.at(from: Int, expected: String) = at(from, *expected.map { it.code }.toIntArray())
