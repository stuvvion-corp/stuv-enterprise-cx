package org.stuvvion.cx.omnichannel.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.customer.api.Purpose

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
    val closeReason: String? = null, val formId: UUID? = null, val formVersion: Long? = null, val answers: Map<String, String>? = null,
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
