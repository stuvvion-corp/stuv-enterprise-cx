package org.stuvvion.cx.omnichannel.adapter

import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.util.LinkedMultiValueMap
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.Delivery
import org.stuvvion.cx.omnichannel.application.MessagingAdapter
import org.stuvvion.cx.omnichannel.application.Outgoing
import org.stuvvion.cx.omnichannel.application.SecretField
import org.stuvvion.cx.omnichannel.application.SettingField
import org.stuvvion.cx.omnichannel.application.Signal
import org.stuvvion.cx.omnichannel.application.Webhook
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

/** SMS por Twilio. [address] = la dirección pública de CX, a la que Twilio avisa de lo que llega y de las entregas. */
class TwilioSmsAdapter(private val http: ProviderHttp, url: String, address: String) : MessagingAdapter {
    private val base = url.trimEnd('/')
    private val address = address.trimEnd('/')
    private val mapper = JsonMapper()
    override val provider = "twilio"
    override val version = 1
    override val label = "SMS (Twilio)"
    override val kinds = setOf(ChannelKind.SMS)
    override val fields = listOf(SettingField(ACCOUNT, "Account SID (empieza por AC)", true), SettingField(FROM, "Número que envía, como +15551234567, o Messaging Service SID (empieza por MG)", true))
    override val secrets = listOf(SecretField(TOKEN, "Auth Token", true, 16))
    override val webhook = true

    override fun check(settings: Map<String, String>) {
        super.check(settings)
        if (!Regex("AC[0-9a-fA-F]{32}").matches(settings.getValue(ACCOUNT))) throw InvalidInputException("El Account SID empieza por AC y lleva 32 letras o números más.")
        if (!Regex("\\+[1-9][0-9]{6,14}|MG[0-9a-fA-F]{32}").matches(settings.getValue(FROM))) throw InvalidInputException("El número que envía se escribe con + y el código del país, o el identificador que empieza por MG.")
    }

    override suspend fun send(message: Outgoing): Delivery {
        val account = message.settings.getValue(ACCOUNT)
        val from = message.settings.getValue(FROM)
        val form = LinkedMultiValueMap<String, String>().apply {
            add("To", message.to)
            add(if (from.startsWith("MG")) "MessagingServiceSid" else "From", from)
            add("Body", message.text)
            if (address.isNotEmpty()) add("StatusCallback", "$address/webhooks/channels/${message.channelId}")
        }
        val credentials = Base64.getEncoder().encodeToString("$account:${message.keys.require(TOKEN)}".encodeToByteArray())
        val reply = http.send(HttpMethod.POST, "$base/2010-04-01/Accounts/$account/Messages.json", "Basic $credentials", MediaType.APPLICATION_FORM_URLENCODED, form)
        val body = try { mapper.readTree(reply.body) } catch (_: JacksonException) { null }
        val id = body.string("sid")
        if (reply.ok && id != null) return Delivery.Accepted(id)
        val reason = when (body.string("code")) {
            "20003" -> "Twilio no acepta el Account SID o el Auth Token del canal."
            "21211", "21614" -> "Ese número no puede recibir SMS."
            "21610" -> "Esa persona pidió no recibir más SMS de este número."
            else -> listOfNotNull(body.string("message") ?: "Twilio rechazó el mensaje", body.string("code")?.let { "código $it" }).joinToString(" · ")
        }
        return Delivery.Rejected(reason, reply.passing)
    }

    /** X-Twilio-Signature = HMAC-SHA1 en Base64 de la dirección completa y cada campo del formulario, en orden alfabético, con su valor. */
    override suspend fun receive(request: Webhook, keys: ChannelKeys): List<Signal> {
        val fields = request.body.decodeToString().split('&').filter { it.isNotEmpty() }.map { decode(it.substringBefore('=')) to decode(it.substringAfter('=', "")) }
        val signed = request.url + fields.distinct().sortedWith(compareBy({ it.first }, { it.second })).joinToString("") { it.first + it.second }
        val expected = Base64.getEncoder().encodeToString(Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(keys.require(TOKEN).encodeToByteArray(), "HmacSHA1")) }.doFinal(signed.encodeToByteArray()))
        if (!MessageDigest.isEqual(expected.encodeToByteArray(), request.headers["x-twilio-signature"].orEmpty().encodeToByteArray())) throw ForbiddenOperationException("El aviso no está bien firmado.")
        val all = fields.toMap()
        val id = all["MessageSid"] ?: return emptyList()
        if (all["AccountSid"] != request.settings[ACCOUNT]) return emptyList()
        val status = when (all["MessageStatus"]) { null -> null; "sent" -> MessageStatus.SENT; "delivered" -> MessageStatus.DELIVERED; "read" -> MessageStatus.READ; "failed", "undelivered" -> MessageStatus.FAILED; else -> return emptyList() }
        if (status != null) return listOf(Signal.StatusChanged(id, status, all["ErrorCode"]?.takeIf { it.isNotEmpty() }?.let { "El operador no lo entregó (Twilio, código $it)" }))
        val media = all["NumMedia"]?.toIntOrNull() ?: 0
        return listOf(Signal.Incoming(all["From"] ?: return emptyList(), null, all["Body"].orEmpty() + if (media > 0) "\n(Envió $media archivos por MMS, que este canal no recibe)" else "", externalId = id))
    }

    private fun decode(text: String) = URLDecoder.decode(text, Charsets.UTF_8)

    private companion object { const val ACCOUNT = "accountSid"; const val FROM = "from"; const val TOKEN = "authToken" }
}
