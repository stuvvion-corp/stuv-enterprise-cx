package org.stuvvion.cx.outreach.domain

import java.net.URI
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.outreach.api.STANDARD_FIELDS
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

enum class BroadcastStatus {
    DRAFT, SCHEDULED, PREPARING, SENDING, PAUSED, DONE, CANCELLED;
    val finished get() = this == DONE || this == CANCELLED
}

enum class BlockType { HEADING, TEXT, IMAGE, BUTTON, DIVIDER }

/** Una pieza de un correo. [url] = la imagen o el destino del botón; [link] = a dónde lleva pulsar la imagen; [alt] describe la imagen a quien no la ve. */
data class Block(val type: BlockType, val text: String? = null, val url: String? = null, val link: String? = null, val alt: String? = null) {
    fun checked(): Block = when (type) {
        BlockType.HEADING -> Block(type, requiredText(text.orEmpty(), "Título", 150))
        BlockType.TEXT -> Block(type, paragraphs(text, "Texto", 5000))
        BlockType.IMAGE -> Block(type, url = webAddress(url, "Imagen"), link = link?.takeIf { it.isNotBlank() }?.let { webAddress(it, "Enlace de la imagen") }, alt = requiredText(alt.orEmpty(), "Descripción de la imagen", 200))
        BlockType.BUTTON -> Block(type, requiredText(text.orEmpty(), "Botón", 60), webAddress(url, "Enlace del botón"))
        BlockType.DIVIDER -> Block(type)
    }
    val target get() = if (type == BlockType.BUTTON) url else link
}

/** Lo que se escribe. Correo: [subject] y [blocks]. SMS: [text]. WhatsApp: [templateId], con [templateValues]. Todo admite {{nombre}}, {{primer_nombre}} y {{empresa}}. */
data class Content(
    val subject: String? = null, val preheader: String? = null, val color: String = "#1f4fd1", val blocks: List<Block> = emptyList(), val text: String? = null, val templateId: UUID? = null, val templateValues: Map<String, String> = emptyMap(),
) {
    fun checked(channel: ContactChannel, maxText: Int): Content {
        val content = when (channel) {
            ContactChannel.EMAIL -> {
                if (blocks.size !in 1..50) throw InvalidInputException("El correo lleva entre 1 y 50 bloques.")
                if (!COLOR.matches(color)) throw InvalidInputException("El color se escribe como #1f4fd1.")
                Content(requiredText(subject.orEmpty(), "Asunto", 150), optionalText(preheader, "Texto de vista previa", 150), color.lowercase(), blocks.map { it.checked() })
            }
            ContactChannel.SMS -> Content(text = paragraphs(text, "Mensaje", maxText))
            ContactChannel.WHATSAPP -> Content(templateId = templateId ?: throw InvalidInputException("Elige la plantilla de WhatsApp."), templateValues = templateValues.mapValues { requiredText(it.value, it.key, 300) })
            ContactChannel.VOICE -> throw InvalidInputException("Por ese canal no se escribe.")
        }
        val written = listOfNotNull(content.subject, content.preheader, content.text) + content.blocks.mapNotNull { it.text } + content.templateValues.values
        written.flatMap { FIELD.findAll(it).map { m -> m.groupValues[1] } }.find { it !in STANDARD_FIELDS }?.let { throw InvalidInputException("«{{$it}}» no se puede rellenar. Usa {{nombre}}, {{primer_nombre}} o {{empresa}}.") }
        return content
    }

    /** Destinos que se cuentan, en orden. Su número va en el enlace. */
    val links: List<String> get() = blocks.mapNotNull { it.target }

    companion object {
        private val COLOR = Regex("#[0-9a-fA-F]{6}")
        val FIELD = Regex("\\{\\{\\s*([a-zA-Z0-9_]{1,40})\\s*}}")
    }
}

fun fill(text: String, values: Map<String, String>) = Content.FIELD.replace(text) { values[it.groupValues[1]].orEmpty() }

/** Días (1 = lunes) y horas en que se envía, en la zona del espacio. */
data class SendWindow(val days: Set<Int> = setOf(1, 2, 3, 4, 5), val from: LocalTime = LocalTime.of(8, 0), val to: LocalTime = LocalTime.of(19, 0)) {
    fun checked() = also { if (days.isEmpty() || days.any { it !in 1..7 } || to <= from) throw InvalidInputException("Elige al menos un día y una hora de fin posterior a la de inicio.") }
    fun openAt(at: Instant, zone: ZoneId) = at.atZone(zone).let { it.dayOfWeek.value in days && it.toLocalTime() >= from && it.toLocalTime() < to }
}

data class BroadcastPlan(
    val name: String, val channelId: UUID, val segmentId: UUID, val purpose: Purpose, val campaignId: UUID? = null, val content: Content, val perMinute: Int = 60, val window: SendWindow? = SendWindow(),
) {
    fun checked(channel: ContactChannel, maxText: Int): BroadcastPlan {
        if (purpose == Purpose.DATA_SHARING) throw InvalidInputException("Se escribe para publicidad, ventas o atención.")
        if (perMinute !in 1..3000) throw InvalidInputException("El ritmo va de 1 a 3000 mensajes por minuto.")
        return copy(name = requiredText(name, "Nombre", 100), content = content.checked(channel, maxText), window = window?.checked())
    }
}

/** [cursor] = último cliente revisado al preparar la lista. [excluded] = del segmento, los que no tienen dirección o no autorizaron. */
data class Broadcast(
    val id: UUID, val institutionId: UUID?, val plan: BroadcastPlan, val status: BroadcastStatus, val scheduledAt: Instant?, val cursor: UUID?, val excluded: Long, val editedBy: UUID, val editedEmail: String,
    val launchedBy: String?, val createdAt: Instant, val startedAt: Instant?, val finishedAt: Instant?, val version: Long,
)

enum class MessageState { PENDING, SENDING, SENT, DELIVERED, READ, FAILED, SKIPPED;
    /** Los avisos del proveedor pueden llegar desordenados: nunca se retrocede. */
    fun advancesTo(next: MessageState) = when (next) { SENT, DELIVERED, READ -> this in setOf(PENDING, SENDING, SENT, DELIVERED) && next > this; FAILED -> this in setOf(PENDING, SENDING, SENT); else -> false }
}

/** Un mensaje a una persona. De un envío masivo no se copia el texto: sale de su [broadcastId]. */
data class OutreachItem(
    val id: UUID, val broadcastId: UUID?, val institutionId: UUID?, val channelId: UUID, val customerId: UUID?, val address: String, val name: String?, val purpose: Purpose, val source: String, val key: String?, val subject: String?,
    val body: String?, val html: String?, val templateId: UUID?, val templateValues: Map<String, String>?, val status: MessageState, val reason: String?, val attempts: Int, val nextAttemptAt: Instant?, val externalId: String?,
    val createdAt: Instant, val sentAt: Instant? = null, val clicks: Int = 0, val unsubscribedAt: Instant? = null,
)

private fun paragraphs(value: String?, field: String, max: Int): String {
    val text = value.orEmpty().replace("\r\n", "\n").trim()
    if (text.isEmpty() || text.length > max || text.any { it.isISOControl() && it != '\n' }) throw InvalidInputException("$field: escribe entre 1 y $max caracteres.")
    return text
}

/** Solo https: es lo que abre quien recibe el mensaje. */
private fun webAddress(value: String?, field: String): String {
    val uri = runCatching { URI(value.orEmpty().trim()) }.getOrNull()
    if (uri == null || uri.scheme != "https" || uri.host.isNullOrEmpty() || uri.userInfo != null || value!!.length > 1000) throw InvalidInputException("$field: escribe la dirección completa, que empiece por https://.")
    return uri.toASCIIString()
}
