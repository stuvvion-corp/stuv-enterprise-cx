package org.stuvvion.cx.omnichannel.adapter

import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.Delivery
import org.stuvvion.cx.omnichannel.application.IncomingFile
import org.stuvvion.cx.omnichannel.application.MessagingAdapter
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.OutgoingFile
import org.stuvvion.cx.omnichannel.application.SecretField
import org.stuvvion.cx.omnichannel.application.SettingField
import org.stuvvion.cx.omnichannel.application.Signal
import org.stuvvion.cx.omnichannel.application.Webhook
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.adapter.ProviderReply
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

private const val TOKEN = "accessToken"
private const val APP_SECRET = "appSecret"
private const val VERIFY = "verifyToken"
private val META_KEYS = listOf(
    SecretField(TOKEN, "Token de acceso permanente", true, 20), SecretField(APP_SECRET, "Clave secreta de la app de Meta (App Secret)", true, 16), SecretField(VERIFY, "Palabra para verificar los avisos: la misma que escribes en Meta", true, 12),
)

/** Lo común de la Graph API: enviar, subir y bajar archivos, comprobar firmas y entender sus errores. */
class MetaGraph(private val http: ProviderHttp, private val mapper: JsonMapper, url: String) {
    private val base = url.trimEnd('/')

    suspend fun post(path: String, keys: ChannelKeys, body: Any): ProviderReply = http.send(HttpMethod.POST, "$base/$path", bearer(keys), MediaType.APPLICATION_JSON, mapper.writeValueAsString(body))
    suspend fun get(path: String, keys: ChannelKeys, seconds: Long = 15): ProviderReply = http.send(HttpMethod.GET, "$base/$path", bearer(keys), seconds = seconds)
    suspend fun upload(path: String, keys: ChannelKeys, part: String, file: OutgoingFile, fields: Map<String, String>): ProviderReply {
        val form = MultipartBodyBuilder()
        fields.forEach { (name, value) -> form.part(name, value) }
        // Meta no admite nombres con caracteres fuera de ASCII en la subida; en WhatsApp el nombre real va luego en el mensaje.
        form.part(part, object : ByteArrayResource(file.bytes) { override fun getFilename() = "archivo." + file.name.substringAfterLast('.', "bin").filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }).contentType(MediaType.parseMediaType(file.contentType))
        return http.send(HttpMethod.POST, "$base/$path", bearer(keys), MediaType.MULTIPART_FORM_DATA, form.build(), 40)
    }
    /** [url] la da Meta y dura minutos. Con el token solo se va a los servidores de Meta. */
    suspend fun download(url: String, keys: ChannelKeys?): ProviderReply? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val ours = url.startsWith(base.substringBefore("/v"))
        if (!ours && (uri.scheme != "https" || HOSTS.none { uri.host == it || uri.host.orEmpty().endsWith(".$it") })) return null
        return http.send(HttpMethod.GET, url, keys?.let(::bearer) ?: "", seconds = 30).takeIf { it.ok }
    }
    fun json(reply: ProviderReply): JsonNode? = try { mapper.readTree(reply.body) } catch (_: JacksonException) { null }
    private fun bearer(keys: ChannelKeys) = "Bearer ${keys.require(TOKEN)}"

    fun rejected(reply: ProviderReply): Delivery.Rejected {
        val error = json(reply)?.get("error")
        val code = error?.get("code")?.asInt(0) ?: 0
        val reason = when (code) {
            190 -> "El token de acceso de Meta caducó o no vale. Escríbelo de nuevo en el canal."
            131047 -> "Pasaron más de 24 horas desde su último mensaje: usa una plantilla aprobada."
            131026 -> "Esa persona no puede recibir el mensaje en WhatsApp."
            else -> listOfNotNull(error?.get("error_data")?.get("details")?.asString("")?.takeIf { it.isNotBlank() } ?: error?.get("message")?.asString("")?.takeIf { it.isNotBlank() } ?: "Meta rechazó el mensaje", "código $code".takeIf { code != 0 }).joinToString(" · ")
        }
        return Delivery.Rejected(reason, reply.passing || code in PASSING)
    }

    /** X-Hub-Signature-256 = HMAC-SHA256 del cuerpo con el App Secret. */
    fun events(request: Webhook, keys: ChannelKeys): JsonNode {
        val expected = "sha256=" + HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keys.require(APP_SECRET).encodeToByteArray(), "HmacSHA256")) }.doFinal(request.body))
        if (!MessageDigest.isEqual(expected.encodeToByteArray(), request.headers["x-hub-signature-256"].orEmpty().encodeToByteArray())) throw ForbiddenOperationException("El aviso no está bien firmado.")
        return try { mapper.readTree(request.body) } catch (_: JacksonException) { throw InvalidInputException("El aviso no se entiende.") }
    }

    fun challenge(query: Map<String, String>, keys: ChannelKeys): String? =
        query["hub.challenge"]?.takeIf { query["hub.mode"] == "subscribe" && it.length <= 200 && MessageDigest.isEqual(keys[VERIFY].orEmpty().encodeToByteArray(), query["hub.verify_token"].orEmpty().encodeToByteArray()) && keys[VERIFY] != null }

    private companion object {
        val HOSTS = listOf("facebook.com", "fbcdn.net", "fbsbx.com", "cdninstagram.com", "whatsapp.net")
        /** Límites de velocidad y fallos internos de Meta. */
        val PASSING = setOf(1, 2, 4, 17, 32, 613, 80007, 130429, 131000, 131016, 131048, 131056)
    }
}

internal fun JsonNode?.list(name: String): List<JsonNode> = this?.get(name)?.takeIf { it.isArray }?.toList().orEmpty()
internal fun JsonNode?.string(name: String): String? = this?.get(name)?.takeIf { it.isValueNode && !it.isNull }?.asString()?.takeIf { it.isNotBlank() }

/** WhatsApp Business Platform (Cloud API). */
class WhatsAppAdapter(private val graph: MetaGraph) : MessagingAdapter {
    override val provider = "whatsapp-cloud"
    override val version = 1
    override val label = "WhatsApp Business (Meta)"
    override val kinds = setOf(ChannelKind.WHATSAPP)
    override val fields = listOf(SettingField(PHONE, "Identificador del número de teléfono en Meta (Phone number ID)", true))
    override val secrets = META_KEYS
    override val webhook = true

    override fun check(settings: Map<String, String>) {
        super.check(settings)
        if (!DIGITS.matches(settings.getValue(PHONE))) throw InvalidInputException("El identificador del número son solo cifras. No es el teléfono: está en la configuración de WhatsApp de tu app de Meta.")
    }

    override suspend fun send(message: Outgoing): Delivery {
        val path = "${message.settings.getValue(PHONE)}/messages"
        val to = if (ChannelKind.BUSINESS_ID.matches(message.to)) mapOf("recipient" to message.to) else mapOf("recipient_type" to "individual", "to" to message.to)
        // Un solo archivo con poco texto va en un mensaje, con el texto al pie. Lo demás, un mensaje por pieza.
        val caption = message.files.size == 1 && message.text.length <= 1024 && message.template == null && message.files[0].kind() != "audio"
        val pieces = ArrayList<suspend () -> ProviderReply>()
        message.template?.let { t ->
            val body = if (t.values.isEmpty()) emptyList() else listOf(mapOf("type" to "body", "parameters" to t.values.map { mapOf("type" to "text", "text" to it) }))
            pieces += { graph.post(path, message.keys, to + mapOf("messaging_product" to "whatsapp", "type" to "template", "template" to mapOf("name" to t.externalName, "language" to mapOf("code" to t.language), "components" to body))) }
        } ?: run { if (!caption && message.text.isNotBlank()) pieces += { graph.post(path, message.keys, to + mapOf("messaging_product" to "whatsapp", "type" to "text", "text" to mapOf("body" to message.text, "preview_url" to true))) } }
        for (file in message.files) pieces += {
            val uploaded = graph.upload("${message.settings.getValue(PHONE)}/media", message.keys, "file", file, mapOf("messaging_product" to "whatsapp", "type" to file.contentType))
            val id = graph.json(uploaded).string("id")
            if (!uploaded.ok || id == null) uploaded else {
                val kind = file.kind()
                graph.post(path, message.keys, to + mapOf("messaging_product" to "whatsapp", "type" to kind, kind to mapOf("id" to id) + listOfNotNull(("filename" to file.name).takeIf { kind == "document" }, ("caption" to message.text).takeIf { caption && message.text.isNotBlank() })))
            }
        }
        return delivered(pieces, graph) { graph.json(it).list("messages").firstOrNull().string("id") }
    }

    private fun OutgoingFile.kind() = when (contentType) { "image/jpeg", "image/png" -> "image"; "video/mp4" -> "video"; "audio/ogg", "audio/mpeg" -> "audio"; else -> "document" }

    override fun challenge(query: Map<String, String>, keys: ChannelKeys) = graph.challenge(query, keys)

    override suspend fun receive(request: Webhook, keys: ChannelKeys): List<Signal> = graph.events(request, keys).list("entry").flatMap { it.list("changes") }.mapNotNull { it["value"] }
        // Meta envía a la misma dirección los avisos de todos los números de la app: solo interesan los de este canal.
        .filter { it["metadata"].string("phone_number_id") == request.settings[PHONE] }.flatMap { value ->
            val names = value.list("contacts").flatMap { c -> listOfNotNull(c.string("wa_id"), c.string("user_id")).map { it to (c["profile"].string("name") ?: c["profile"].string("username")) } }.toMap()
            value.list("messages").mapNotNull { incoming(it, names, keys) } + value.list("statuses").mapNotNull(::status)
        }

    private suspend fun incoming(m: JsonNode, names: Map<String, String?>, keys: ChannelKeys): Signal? {
        val user = m.string("from_user_id")
        val phone = m.string("from")?.let { if (it.startsWith("+") || ChannelKind.BUSINESS_ID.matches(it)) it else "+$it" }
        val from = phone ?: user ?: return null
        val type = m.string("type") ?: return null
        val content = m[type]
        val text = when (type) {
            "text" -> content.string("body")
            "button" -> content.string("text")
            "interactive" -> (content?.get("button_reply") ?: content?.get("list_reply")).string("title")
            "location" -> listOfNotNull(content.string("name"), content.string("address"), "https://maps.google.com/?q=${content.string("latitude")},${content.string("longitude")}").joinToString("\n")
            "contacts" -> m.list("contacts").joinToString("\n") { c -> listOfNotNull(c["name"].string("formatted_name")).plus(c.list("phones").mapNotNull { it.string("phone") }).joinToString(" · ") }
            // Una reacción no es un mensaje que haya que atender.
            "reaction", "system" -> return null
            in MEDIA -> content.string("caption").orEmpty()
            else -> "(Envió algo que WhatsApp no comparte con CX: $type)"
        }
        val files = if (type in MEDIA) listOf(media(content, type, keys)) else emptyList()
        return Signal.Incoming(from, names[m.string("from")] ?: names[user], text.orEmpty(), externalId = m.string("id"), files = files, alias = user.takeIf { it != from })
    }

    /** Si no se puede bajar queda vacío: quien atiende ve que llegó algo y no se guardó. */
    private suspend fun media(content: JsonNode?, type: String, keys: ChannelKeys): IncomingFile {
        val mime = content.string("mime_type").orEmpty()
        val name = content.string("filename") ?: "$type.${EXTENSIONS[mime.substringBefore(';').trim()] ?: "bin"}"
        val bytes = try {
            content.string("id")?.takeIf { ID.matches(it) }?.let { graph.get(it, keys) }?.takeIf { it.ok }?.let { graph.json(it) }.string("url")?.let { graph.download(it, keys) }?.body
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        return IncomingFile(name, mime, bytes ?: ByteArray(0))
    }

    private fun status(s: JsonNode): Signal? {
        val status = when (s.string("status")) { "sent" -> MessageStatus.SENT; "delivered" -> MessageStatus.DELIVERED; "read", "played" -> MessageStatus.READ; "failed" -> MessageStatus.FAILED; else -> return null }
        val error = s.list("errors").firstOrNull()
        return Signal.StatusChanged(s.string("id") ?: return null, status, error?.get("error_data").string("details") ?: error.string("title"))
    }

    private companion object {
        const val PHONE = "phoneNumberId"
        val DIGITS = Regex("[0-9]{5,30}")
        val ID = Regex("[A-Za-z0-9_-]{1,100}")
        val MEDIA = setOf("image", "video", "audio", "document", "sticker")
    }
}

internal val EXTENSIONS = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/gif" to "gif", "image/webp" to "webp", "audio/ogg" to "ogg", "audio/mpeg" to "mp3", "video/mp4" to "mp4", "application/pdf" to "pdf", "text/plain" to "txt")

/** Envía las piezas en orden. Si ya salió alguna, no se reintenta el conjunto: la persona la recibiría dos veces. */
private suspend fun delivered(pieces: List<suspend () -> ProviderReply>, graph: MetaGraph, id: (ProviderReply) -> String?): Delivery {
    var first: String? = null
    for ((index, piece) in pieces.withIndex()) {
        val reply = try { piece() } catch (e: CancellationException) { throw e } catch (e: Exception) { if (index == 0) throw e else return Delivery.Rejected("Solo salió una parte del mensaje: se cortó la conexión con Meta", false) }
        val sent = id(reply)
        if (!reply.ok || sent == null) return graph.rejected(reply).let { if (index == 0) it else Delivery.Rejected("Solo salió una parte del mensaje. ${it.reason}", false) }
        if (index == 0) first = sent
    }
    return if (first == null) Delivery.Rejected("El mensaje está vacío", false) else Delivery.Accepted(first)
}

/** Mensajes de una página de Facebook (Messenger) o de la cuenta de Instagram enlazada a ella. */
class MetaInboxAdapter(private val graph: MetaGraph, private val instagram: Boolean) : MessagingAdapter {
    override val provider = if (instagram) "instagram" else "messenger"
    override val version = 1
    override val label = if (instagram) "Instagram (Meta)" else "Messenger de Facebook (Meta)"
    override val kinds = setOf(ChannelKind.SOCIAL)
    override val fields = listOfNotNull(SettingField(PAGE, "Identificador de la página de Facebook", true), if (instagram) SettingField(ACCOUNT, "Identificador de la cuenta profesional de Instagram", true) else null)
    override val secrets = META_KEYS
    override val webhook = true

    override fun check(settings: Map<String, String>) {
        super.check(settings)
        if (settings.values.any { v -> v.any { it !in '0'..'9' } }) throw InvalidInputException("Los identificadores de Meta son solo cifras.")
    }

    override suspend fun send(message: Outgoing): Delivery {
        if (instagram && message.text.encodeToByteArray().size > 1000) return Delivery.Rejected("Instagram admite unos 1000 caracteres por mensaje (menos si hay tildes o emojis)", false)
        val path = "${message.settings.getValue(PAGE)}/messages"
        val to = mapOf("id" to message.to)
        val pieces = ArrayList<suspend () -> ProviderReply>()
        if (message.text.isNotBlank()) pieces += { graph.post(path, message.keys, mapOf("recipient" to to, "messaging_type" to "RESPONSE", "message" to mapOf("text" to message.text))) }
        for (file in message.files) pieces += {
            val kind = when (file.contentType.substringBefore('/')) { "image" -> "image"; "video" -> "video"; "audio" -> "audio"; else -> "file" }
            graph.upload(path, message.keys, "filedata", file, mapOf("recipient" to """{"id":"${message.to.filter { it in '0'..'9' }}"}""", "messaging_type" to "RESPONSE", "message" to """{"attachment":{"type":"$kind","payload":{"is_reusable":true}}}"""))
        }
        return delivered(pieces, graph) { graph.json(it).string("message_id") }
    }

    override fun challenge(query: Map<String, String>, keys: ChannelKeys) = graph.challenge(query, keys)

    override suspend fun receive(request: Webhook, keys: ChannelKeys): List<Signal> {
        val body = graph.events(request, keys)
        if (body.string("object") != if (instagram) "instagram" else "page") return emptyList()
        val own = request.settings[if (instagram) ACCOUNT else PAGE]
        val names = HashMap<String, String?>()
        return body.list("entry").filter { it.string("id") == own }.flatMap { it.list("messaging") }.flatMap { event ->
            val from = event["sender"].string("id")
            val message = event["message"]
            val postback = event["postback"]
            when {
                from == null || from == own || message?.get("is_echo")?.asBoolean(false) == true || message?.get("is_deleted")?.asBoolean(false) == true -> emptyList()
                message != null -> {
                    val attachments = message.list("attachments")
                    val files = attachments.filter { it.string("type") in setOf("image", "video", "audio", "file") }.map { file(it) }
                    val others = attachments.filter { it.string("type") !in setOf("image", "video", "audio", "file") }.map { it["payload"].string("url") ?: "(Compartió algo que Meta no entrega a CX)" }
                    listOf(Signal.Incoming(from, names.getOrPut(from) { name(from, keys) }, (listOfNotNull(message.string("text")) + others).joinToString("\n"), externalId = message.string("mid"), files = files))
                }
                postback != null -> listOf(Signal.Incoming(from, names.getOrPut(from) { name(from, keys) }, postback.string("title").orEmpty(), externalId = postback.string("mid")))
                event["delivery"] != null -> event["delivery"].let { d -> d?.get("mids")?.toList().orEmpty().map { Signal.StatusChanged(it.asString(), MessageStatus.DELIVERED, null) } }
                event["read"].string("mid") != null -> listOf(Signal.StatusChanged(event["read"].string("mid")!!, MessageStatus.READ, null))
                else -> emptyList()
            }
        }
    }

    private suspend fun file(attachment: JsonNode): IncomingFile {
        val reply = try { attachment["payload"].string("url")?.let { graph.download(it, null) } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val mime = reply?.type?.substringBefore(';')?.trim().orEmpty()
        return IncomingFile("${attachment.string("type")}.${EXTENSIONS[mime] ?: "bin"}", mime, reply?.body ?: ByteArray(0))
    }

    /** Solo ayuda a reconocerla: si Meta no lo da, se atiende igual. */
    private suspend fun name(id: String, keys: ChannelKeys): String? = if (id.any { it !in '0'..'9' }) null else try {
        graph.get("$id?fields=name", keys, 3).takeIf { it.ok }?.let { graph.json(it) }.string("name")
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private companion object { const val PAGE = "pageId"; const val ACCOUNT = "instagramId" }
}
