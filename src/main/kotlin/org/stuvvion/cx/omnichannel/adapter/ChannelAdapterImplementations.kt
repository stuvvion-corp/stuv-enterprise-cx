package org.stuvvion.cx.omnichannel.adapter

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.stuvvion.cx.omnichannel.application.AttachmentStore
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.Delivery
import org.stuvvion.cx.omnichannel.application.IncomingFile
import org.stuvvion.cx.omnichannel.application.MessagingAdapter
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.SettingField
import org.stuvvion.cx.omnichannel.application.Signal
import org.stuvvion.cx.omnichannel.application.VideoAdapter
import org.stuvvion.cx.omnichannel.application.WebChatService
import org.stuvvion.cx.omnichannel.application.Webhook
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.privacy.api.FileEraser
import org.stuvvion.cx.privacy.api.FileStore
import org.stuvvion.cx.shared.application.ContentVault
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

/** Chat de la propia web del cliente: no necesita proveedor. El mensaje queda enviado al guardarse y entregado cuando el navegador lo recoge. */
class WebChatAdapter : MessagingAdapter {
    override val provider = "stuvvion-webchat"
    override val version = 1
    override val label = "Chat web de STUVVION"
    override val kinds = setOf(ChannelKind.WEB_CHAT)
    override val fields = listOf(SettingField(WebChatService.ORIGINS, "Páginas que pueden mostrar el chat, separadas por comas (vacío = cualquiera)", false))
    override fun check(settings: Map<String, String>) {
        super.check(settings)
        val origins = settings[WebChatService.ORIGINS].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (origins.any { !ORIGIN.matches(it) }) throw InvalidInputException("Escribe cada página como https://www.ejemplo.com, sin nada después.")
    }
    override suspend fun send(message: Outgoing): Delivery = Delivery.Accepted(null)

    private companion object { val ORIGIN = Regex("https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?/?") }
}

/** Sala de video por enlace: cualquier servicio en el que abrir una dirección nueva cree la sala, como Jitsi Meet. */
class LinkVideoAdapter : VideoAdapter {
    override val provider = "video-link"
    override val version = 1
    override val label = "Sala por enlace (Jitsi Meet o similar)"
    override val kinds = setOf(ChannelKind.VIDEO)
    override val fields = listOf(SettingField(BASE, "Dirección del servicio, por ejemplo https://video.miempresa.com", true))
    private val random = SecureRandom()

    override fun check(settings: Map<String, String>) {
        super.check(settings)
        val uri = runCatching { URI(settings.getValue(BASE)) }.getOrNull()
        if (uri?.scheme != "https" || uri.host == null || uri.query != null || uri.fragment != null || uri.userInfo != null) throw InvalidInputException("La dirección del servicio de video debe empezar por https:// y no llevar parámetros.")
    }

    /** El nombre no se puede adivinar: quien lo conoce entra. */
    override fun room(settings: Map<String, String>): String =
        settings.getValue(BASE).trimEnd('/') + "/cx-" + HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

    private companion object { const val BASE = "baseUrl" }
}

/**
 * Proveedor de mentira para desarrollar, probar y formar: nada sale de CX. Solo existe si el servidor lo activa.
 * Un destino terminado en 0000 se rechaza y uno terminado en 9999 falla siempre de forma pasajera.
 */
class SimulatedAdapter(private val mapper: JsonMapper, private val clock: Clock) : MessagingAdapter {
    override val provider = "simulated"
    override val version = 1
    override val label = "Simulado (no envía nada)"
    override val kinds = setOf(ChannelKind.WHATSAPP, ChannelKind.SMS, ChannelKind.EMAIL, ChannelKind.SOCIAL)
    override val fields = emptyList<SettingField>()
    override val simulated = true
    override val webhook = true

    override suspend fun send(message: Outgoing): Delivery = message.to.substringBefore('@').let { to ->
        when {
            to.endsWith("0000") -> Delivery.Rejected("El destino no existe (simulado)", false)
            to.endsWith("9999") -> Delivery.Rejected("Proveedor saturado (simulado)", true)
            else -> Delivery.Accepted("sim-${message.reference}", MessageStatus.DELIVERED)
        }
    }

    data class Payload(val messages: List<Received> = emptyList(), val statuses: List<Status> = emptyList())
    data class Received(val id: String, val from: String, val name: String? = null, val text: String = "", val subject: String? = null, val files: List<File> = emptyList())
    data class File(val name: String, val type: String, val content: String)
    data class Status(val reference: String, val status: MessageStatus, val error: String? = null)

    /** X-Cx-Signature = HMAC-SHA256 en hexadecimal de «X-Cx-Timestamp.cuerpo». Una firma vieja no vale: así no se puede repetir un aviso capturado. */
    override suspend fun receive(request: Webhook, keys: ChannelKeys): List<Signal> {
        val secret = keys.require(ChannelKeys.MAIN)
        val timestamp = request.headers["x-cx-timestamp"].orEmpty()
        val seconds = timestamp.toLongOrNull()
        val expected = HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.encodeToByteArray(), "HmacSHA256")); update("$timestamp.".encodeToByteArray()) }.doFinal(request.body))
        val signed = MessageDigest.isEqual(expected.encodeToByteArray(), request.headers["x-cx-signature"].orEmpty().lowercase().encodeToByteArray())
        if (!signed || seconds == null || abs(clock.instant().epochSecond - seconds) > 300) throw ForbiddenOperationException("El aviso no está bien firmado.")
        val payload = try { mapper.readValue(request.body, Payload::class.java) } catch (_: JacksonException) { throw InvalidInputException("El aviso no se entiende.") }
        return payload.messages.map { m ->
            val files = m.files.map { IncomingFile(it.name, it.type, runCatching { Base64.getDecoder().decode(it.content) }.getOrDefault(ByteArray(0))) }
            Signal.Incoming(m.from, m.name, m.text, m.subject, m.id, files)
        } + payload.statuses.map { Signal.StatusChanged(it.reference, it.status, it.error) }
    }
}

/** Una carpeta del servidor. Vacía = no se admiten adjuntos. El nombre original solo está en la base. */
class DiskAttachmentStore(directory: String, private val vault: ContentVault) : AttachmentStore, FileEraser {
    override val fileStore = FileStore.ATTACHMENT
    private val base = directory.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
    override val ready = base != null

    override suspend fun save(tenantId: UUID, bytes: ByteArray): String {
        val name = UUID.randomUUID().toString()
        val file = "${name.take(2)}/$name"
        val sealed = vault.seal(tenantId, file, bytes)
        withContext(Dispatchers.IO) {
            val path = base!!.resolve(file)
            Files.createDirectories(path.parent)
            Files.write(path, sealed)
        }
        return file
    }
    override suspend fun read(tenantId: UUID, file: String): ByteArray? = withContext(Dispatchers.IO) { path(file)?.takeIf(Files::isRegularFile)?.let(Files::readAllBytes) }?.let { vault.open(tenantId, file, it) }
    override suspend fun delete(file: String) { withContext(Dispatchers.IO) { path(file)?.let(Files::deleteIfExists) } }
    override suspend fun eraseFile(file: String) = ready && try { delete(file); true } catch (e: IOException) { log.error("attachment not erased: {}", e.javaClass.name); false }
    private val log = LoggerFactory.getLogger(javaClass)

    private fun path(file: String) = base?.resolve(file)?.normalize()?.takeIf { it.startsWith(base) }
}
