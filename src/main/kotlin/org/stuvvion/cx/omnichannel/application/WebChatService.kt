package org.stuvvion.cx.omnichannel.application

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.omnichannel.domain.Attachment
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.Contact
import org.stuvvion.cx.omnichannel.domain.MessageDirection
import org.stuvvion.cx.omnichannel.domain.message
import org.stuvvion.cx.shared.application.FileGuard
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.TooManyRequestsException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.optionalText

/** Tope de solicitudes por ventana. Vive en memoria: cada réplica cuenta las suyas. */
class RateLimiter(private val clock: Clock) {
    private class Window(val until: Instant, val count: Int)
    private val windows = ConcurrentHashMap<String, Window>()

    fun check(key: String, max: Int, period: Duration) {
        val now = clock.instant()
        if (windows.size > MAX_KEYS) windows.values.removeIf { it.until <= now }
        val window = windows.compute(key) { _, w -> if (w == null || w.until <= now) Window(now + period, 1) else Window(w.until, w.count + 1) }!!
        if (window.count > max) throw TooManyRequestsException()
    }

    private companion object { const val MAX_KEYS = 20_000 }
}

/** [files] = se pueden enviar archivos. */
data class ChatInfo(val name: String, val open: Boolean, val files: Boolean)
/** [token] solo se entrega aquí: CX guarda su huella. */
data class ChatSession(val token: String) { override fun toString() = "ChatSession" }
data class ChatFile(val id: UUID, val name: String, val contentType: String, val bytes: Long)
/** No dice quién del equipo escribió. */
data class ChatLine(val seq: Long, val mine: Boolean, val text: String, val at: Instant, val files: List<ChatFile>)

/** El chat de la web del cliente. Es público: quien escribe solo demuestra que tiene la clave de su propia sesión. */
class WebChatService(
    private val channels: ChannelRepository, private val conversations: ConversationRepository, private val directory: ChannelDirectory, private val intake: Intake, private val store: AttachmentStore,
    private val region: RegionalPolicy, private val limiter: RateLimiter, private val guard: FileGuard, private val tx: TenantTransaction, private val clock: Clock,
) {
    private val random = SecureRandom()

    suspend fun info(channelId: UUID, origin: String?, ip: String): ChatInfo = on(channelId, origin, ip) { _, channel ->
        ChatInfo(channel.plan.name, channel.plan.hours?.openAt(clock.instant(), ZoneId.of(region.timezone())) ?: true, store.ready)
    }

    suspend fun open(channelId: UUID, origin: String?, ip: String, name: String?, email: String?): ChatSession {
        limiter.check("open:$ip", 20, Duration.ofMinutes(1))
        limiter.check("open:$channelId", 300, Duration.ofMinutes(1))
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        return on(channelId, origin, ip) { tenantId, channel ->
            val id = UUID.randomUUID()
            val contact = Contact(id, channel.id, id.toString(), optionalText(name, "Nombre"), email?.takeIf { it.isNotBlank() }?.let(::normalizedEmail), null, null)
            conversations.insertVisitor(tenantId, contact, hash(secret), clock.instant())
            ChatSession("$id.$secret")
        }
    }

    suspend fun write(channelId: UUID, origin: String?, ip: String, token: String, text: String) {
        limiter.check("write:${token.take(36)}", 20, Duration.ofMinutes(1))
        val body = message(text, "Mensaje", ChannelKind.WEB_CHAT.maxText) ?: throw InvalidInputException("Escribe el mensaje.")
        on(channelId, origin, ip) { tenantId, channel ->
            val contact = conversations.lockContact(tenantId, visitor(tenantId, channel, token))!!
            intake.accept(tenantId, channel, contact, Signal.Incoming(contact.address, contact.name, body))
        }
    }

    /** Un archivo es un mensaje sin texto. Se comprueba antes de guardar nada, para que quien lo envía sepa si no se admite. */
    suspend fun upload(channelId: UUID, origin: String?, ip: String, token: String, name: String, type: String, bytes: ByteArray) {
        limiter.check("upload:${token.take(36)}", 10, Duration.ofMinutes(5))
        limiter.check("upload:$ip", 60, Duration.ofMinutes(5))
        if (!store.ready) throw ConflictException("Este chat no admite archivos.")
        FileType.of(type, bytes)
        FileType.name(name)
        on(channelId, origin, ip) { tenantId, channel -> visitor(tenantId, channel, token) }
        guard.check(bytes)
        on(channelId, origin, ip) { tenantId, channel ->
            val contact = conversations.lockContact(tenantId, visitor(tenantId, channel, token))!!
            intake.accept(tenantId, channel, contact, Signal.Incoming(contact.address, contact.name, "", files = listOf(IncomingFile(name, type, bytes))))
        }
    }

    /** Lo que hay después de [after]. Al leerlo consta como entregado. */
    suspend fun read(channelId: UUID, origin: String?, ip: String, token: String, after: Long): List<ChatLine> = on(channelId, origin, ip) { tenantId, channel ->
        val contactId = visitor(tenantId, channel, token)
        val messages = conversations.visitorMessages(tenantId, contactId, after, 100)
        if (after > 0) conversations.deliveredTo(tenantId, contactId, after)
        messages.map { v -> ChatLine(v.message.seq, v.message.direction == MessageDirection.IN, v.message.body, v.message.createdAt, v.attachments.map { ChatFile(it.id, it.name, it.contentType, it.bytes) }) }
    }

    suspend fun file(channelId: UUID, origin: String?, ip: String, token: String, attachmentId: UUID): Pair<Attachment, ByteArray> = on(channelId, origin, ip) { tenantId, channel ->
        val found = conversations.visitorMessages(tenantId, visitor(tenantId, channel, token), 0, 1000).flatMap { it.attachments }.find { it.id == attachmentId } ?: throw NotFoundException("No existe ese adjunto.")
        found to (store.read(tenantId, found.file) ?: throw NotFoundException("Ese archivo ya no está disponible."))
    }

    private suspend fun <T> on(channelId: UUID, origin: String?, ip: String, block: suspend (UUID, Channel) -> T): T {
        limiter.check("ip:$ip", 1200, Duration.ofMinutes(1))
        val tenantId = directory.ofChannel(channelId) ?: throw missing()
        return tx.inTenant(tenantId) {
            val channel = channels.channel(tenantId, channelId)?.takeIf { it.kind == ChannelKind.WEB_CHAT && it.plan.active } ?: throw missing()
            val allowed = channel.plan.settings[ORIGINS]?.split(',')?.map { it.trim().trimEnd('/').lowercase() }?.filter { it.isNotEmpty() }.orEmpty()
            // Solo los navegadores envían Origin: esto evita que otra web incruste el chat, no que un programa lo use.
            if (origin != null && allowed.isNotEmpty() && origin.lowercase() !in allowed) throw ForbiddenOperationException("Este chat no está autorizado en esta página.")
            block(tenantId, channel)
        }
    }

    private suspend fun visitor(tenantId: UUID, channel: Channel, token: String): UUID {
        val id = runCatching { UUID.fromString(token.substringBefore('.')) }.getOrNull()
        val stored = id?.let { conversations.tokenHash(tenantId, channel.id, it) }
        if (stored == null || !MessageDigest.isEqual(stored, hash(token.substringAfter('.')))) throw NotFoundException("Esta sesión de chat ya no existe.")
        return id
    }

    private fun hash(secret: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(secret.encodeToByteArray())
    private fun missing() = NotFoundException("Este chat no está disponible.")

    companion object { const val ORIGINS = "allowedOrigins" }
}
