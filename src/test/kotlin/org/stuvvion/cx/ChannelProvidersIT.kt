package org.stuvvion.cx

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.util.Base64
import java.util.HexFormat
import java.util.Properties
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.omnichannel.application.Collector
import org.stuvvion.cx.support.FakeApi
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Los proveedores reales de los canales contra servicios de mentira que hablan como ellos. */
@Tag("integration")
class ChannelProvidersIT : HttpIT() {
    private val base = "/api/v1/omnichannel"
    private val cc = "/api/v1/contact-center"

    private inner class Center {
        val admin = workspace()
        val agent = join(admin, role(admin, "Agente", "contact.agent", "customers.read"))
        val queue = admin.post("$cc/queues", mapOf("name" to "Atención", "skills" to emptyList<String>(), "agentIds" to listOf(agent.second))).ok(201).text("id")
        val desk = agent.first.also { it.put("$cc/desk/state", mapOf("state" to "AVAILABLE")).ok() }
        fun create(kind: String, provider: String, settings: Map<String, String>, secrets: Map<String, String>) =
            admin.post("$base/channels", mapOf("kind" to kind, "plan" to mapOf("name" to provider, "provider" to provider, "queueId" to queue, "settings" to settings), "secrets" to secrets))
        fun channel(kind: String, provider: String, settings: Map<String, String>, secrets: Map<String, String>) = create(kind, provider, settings, secrets).ok(201)["channel"].text("id")
        fun mine() = desk.post("$base/inbox").ok()["mine"].toList().map { it["conversation"].text("id") }
        fun open(id: String) = desk.get("$base/conversations/$id").ok()
        fun messages(id: String) = open(id)["messages"].toList()
        fun say(id: String, text: String, vararg attachments: String) = desk.post("$base/conversations/$id/messages", mapOf("text" to text, "attachmentIds" to attachments.toList())).ok()
        fun upload(id: String, name: String, type: String, bytes: ByteArray): String = http.post().uri("$base/conversations/$id/attachments?name=$name").header("Authorization", "Bearer ${FakeManagement.token(desk)}").header("Content-Type", type).bodyValue(bytes)
            .exchange().expectStatus().isCreated.expectBody(String::class.java).returnResult().responseBody!!.let { JSON.readTree(it).text("id") }
        fun last(id: String, status: String): JsonNode = eventually("un mensaje $status") { messages(id).map { it["message"] }.lastOrNull { it.text("direction") == "OUT" }?.takeIf { it.text("status") == status } }
    }

    private fun mac(algorithm: String, key: String, text: String) = Mac.getInstance(algorithm).apply { init(SecretKeySpec(key.toByteArray(), algorithm)) }.doFinal(text.toByteArray())
    private fun post(path: String, type: MediaType, body: String, header: String, signature: String) = http.post().uri(path).contentType(type).header(header, signature).bodyValue(body).exchange().expectBody().returnResult().status.value()
    private fun meta(channel: String, body: String, key: String = APP_SECRET) = post("/webhooks/channels/$channel", MediaType.APPLICATION_JSON, body, "X-Hub-Signature-256", "sha256=" + HexFormat.of().formatHex(mac("HmacSHA256", key, body)))
    private fun whatsapp(content: String, number: String = PHONE) = """{"object":"whatsapp_business_account","entry":[{"id":"1","changes":[{"field":"messages","value":{"messaging_product":"whatsapp","metadata":{"display_phone_number":"593","phone_number_id":"$number"},$content}}]}]}"""

    // ---- WhatsApp ----
    @Test fun `whatsapp verifies its address, receives, answers and follows who hides the phone number`() {
        val c = Center()
        assertContains(c.create("WHATSAPP", "whatsapp-cloud", mapOf("phoneNumberId" to "mi-numero"), META).ok(400).toString(), "solo cifras")
        val channel = c.channel("WHATSAPP", "whatsapp-cloud", mapOf("phoneNumberId" to PHONE), META)
        val view = c.admin.get("$base/channels").ok()[0]
        assertEquals(setOf("accessToken", "appSecret", "verifyToken"), view.texts("keys").toSet())
        assertFalse(APP_SECRET in view.toString())

        fun verify(token: String) = http.get().uri("/webhooks/channels/$channel?hub.mode=subscribe&hub.verify_token=$token&hub.challenge=12345").exchange().expectBody(String::class.java).returnResult().let { it.status.value() to it.responseBody }
        assertEquals(200 to "12345", verify(META.getValue("verifyToken")))
        assertEquals(403, verify("otra-palabra").first)

        val hello = whatsapp(""""contacts":[{"profile":{"name":"Ana"},"wa_id":"593991234567","user_id":"EC.777"}],"messages":[{"from":"593991234567","from_user_id":"EC.777","id":"wamid.1","timestamp":"1","type":"text","text":{"body":"Hola"}}]""")
        assertEquals(403, meta(channel, hello, "otra-clave-de-la-app"))
        assertEquals(204, meta(channel, hello))
        assertEquals(204, meta(channel, hello)) // Meta repite lo que no sabe si llegó
        assertEquals(204, meta(channel, whatsapp(""""messages":[{"from":"593990000001","id":"wamid.x","type":"text","text":{"body":"Para otro número"}}]""", "999")))
        // Adoptó un nombre de usuario: Meta ya no da su teléfono, pero es la misma persona y la misma conversación.
        assertEquals(204, meta(channel, whatsapp(""""contacts":[{"profile":{"name":"Ana","username":"ana"},"user_id":"EC.777"}],"messages":[{"from_user_id":"EC.777","id":"wamid.2","type":"image","image":{"id":"media1","mime_type":"image/png","caption":"Mira"}},{"from_user_id":"EC.777","id":"wamid.3","type":"reaction","reaction":{"emoji":"👍"}}]""")))
        val id = c.mine().single()
        assertEquals(listOf("Hola", "Mira"), c.messages(id).map { it["message"].text("body") })
        assertEquals("image.png", c.messages(id)[1]["attachments"][0].text("name"))
        assertEquals("+593991234567", c.open(id)["view"].text("address"))

        c.say(id, "Gracias, te ayudo")
        val sent = c.last(id, "SENT")
        assertEquals("wamid.out", sent.text("externalId").take(9))
        val call = graph.calls.last { it.path.endsWith("/$PHONE/messages") }
        assertEquals("Bearer ${META["accessToken"]}", call.headers["authorization"])
        assertEquals("+593991234567" to "Gracias, te ayudo", JSON.readTree(call.body).let { it.text("to") to it["text"].text("body") })
        assertEquals(204, meta(channel, whatsapp(""""statuses":[{"id":"${sent.text("externalId")}","status":"read","recipient_user_id":"EC.777"}]""")))
        c.last(id, "READ")

        // Un archivo con texto sale en un solo mensaje.
        c.say(id, "Tu contrato", c.upload(id, "contrato.pdf", "application/pdf", "%PDF-1.7".toByteArray()))
        c.last(id, "SENT")
        assertEquals("contrato.pdf" to "Tu contrato", JSON.readTree(graph.calls.last { it.path.endsWith("/$PHONE/messages") }.body)["document"].let { it.text("filename") to it.text("caption") })
        assertContains(graph.calls.last { it.path.endsWith("/media") }.body, "%PDF-1.7")

        c.say(id, "falla")
        assertContains(c.last(id, "FAILED").text("error"), "24 horas")
    }

    @Test fun `someone known only by a business id gets answers through it`() {
        val c = Center()
        val channel = c.channel("WHATSAPP", "whatsapp-cloud", mapOf("phoneNumberId" to PHONE), META)
        assertEquals(204, meta(channel, whatsapp(""""contacts":[{"profile":{"username":"luis"},"user_id":"EC.888"}],"messages":[{"from_user_id":"EC.888","id":"wamid.9","type":"text","text":{"body":"Hola"}}]""")))
        val id = c.mine().single()
        c.say(id, "Hola Luis")
        c.last(id, "SENT")
        assertEquals("EC.888", JSON.readTree(graph.calls.last { "Hola Luis" in it.body }.body).also { assertNull(it["to"]) }.text("recipient"))
        // Después se conoce su teléfono: sigue siendo la misma conversación.
        assertEquals(204, meta(channel, whatsapp(""""contacts":[{"profile":{"name":"Luis"},"wa_id":"593998888888","user_id":"EC.888"}],"messages":[{"from":"593998888888","from_user_id":"EC.888","id":"wamid.10","type":"text","text":{"body":"Soy yo"}}]""")))
        assertEquals(listOf(id), c.mine())
        assertEquals("+593998888888", c.open(id)["view"].text("address"))
    }

    // ---- Messenger e Instagram ----
    @Test fun `messenger and instagram messages reach the inbox and are answered`() {
        val c = Center()
        for ((provider, kind, own) in listOf(Triple("messenger", "page", "555"), Triple("instagram", "instagram", "666"))) {
            val channel = c.channel("SOCIAL", provider, mapOf("pageId" to "555") + if (provider == "instagram") mapOf("instagramId" to "666") else emptyMap(), META)
            fun event(content: String) = """{"object":"$kind","entry":[{"id":"$own","time":1,"messaging":[{"sender":{"id":"42"},"recipient":{"id":"$own"},$content}]}]}"""
            assertEquals(204, meta(channel, event(""""message":{"mid":"m-$provider","text":"Hola desde $provider"}""")))
            assertEquals(204, meta(channel, event(""""message":{"mid":"eco","is_echo":true,"text":"propio"}""")))
            val id = c.mine().single { it != "" && c.open(it)["view"].text("channelName") == provider }
            assertEquals("Rosa Vera", c.open(id)["view"].text("contactName"))
            c.say(id, "Te leemos")
            val sent = c.last(id, "SENT")
            assertEquals("42", JSON.readTree(graph.calls.last { it.path.endsWith("/555/messages") }.body)["recipient"].text("id"))
            assertEquals(204, meta(channel, event(""""delivery":{"mids":["${sent.text("externalId")}"],"watermark":1}""")))
            c.last(id, "DELIVERED")
        }
    }

    // ---- SMS ----
    @Test fun `sms are signed, sent with a callback and marked when the carrier fails`() {
        val c = Center()
        val account = "AC" + "a".repeat(32)
        val token = "token-de-twilio-largo"
        val channel = c.channel("SMS", "twilio", mapOf("accountSid" to account, "from" to "+15550001111"), mapOf("authToken" to token))
        fun notify(vararg fields: Pair<String, String>, key: String = token): Int {
            val signed = "https://cx.andino.ec/webhooks/channels/$channel" + (fields.toMap() + ("AccountSid" to account)).toSortedMap().entries.joinToString("") { it.key + it.value }
            val body = (fields.toList() + ("AccountSid" to account)).joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, Charsets.UTF_8)}" }
            return post("/webhooks/channels/$channel", MediaType.APPLICATION_FORM_URLENCODED, body, "X-Twilio-Signature", Base64.getEncoder().encodeToString(mac("HmacSHA1", key, signed)))
        }
        assertEquals(403, notify("MessageSid" to "SM1", "From" to "+593991112222", "Body" to "Hola", key = "otro-token-cualquiera"))
        assertEquals(204, notify("MessageSid" to "SM1", "From" to "+593991112222", "Body" to "¿Están abiertos?"))
        val id = c.mine().single()
        c.say(id, "Sí, hasta las 18:00")
        val sent = c.last(id, "SENT")
        val form = twilio.calls.last().body.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        assertEquals(mapOf("To" to "+593991112222", "From" to "+15550001111", "Body" to "Sí, hasta las 18:00", "StatusCallback" to "https://cx.andino.ec/webhooks/channels/$channel"), form)
        assertEquals(204, notify("MessageSid" to sent.text("externalId"), "MessageStatus" to "undelivered", "ErrorCode" to "30003"))
        assertContains(c.last(id, "FAILED").text("error"), "30003")
    }

    // ---- correo ----
    @Test fun `a mailbox is read without touching the old mail, answered in its thread and bounces are noticed`() {
        val c = Center()
        val user = mail.setUser("atencion-${UUID.randomUUID().toString().take(8)}@andino.ec", "clave")
        fun arrives(change: MimeMessage.() -> Unit) = user.deliver(MimeMessage(Session.getInstance(Properties())).apply { setFrom(InternetAddress("maria@example.com", "María")); setRecipients(Message.RecipientType.TO, user.email); subject = "Mi pedido"; setText("Hola"); change(); saveChanges() })
        arrives { setText("Correo de antes de conectar el buzón") }
        val settings = mapOf("from" to user.email, "fromName" to "Andino", "smtpHost" to "127.0.0.1", "smtpPort" to "${mail.smtp.port}", "imapHost" to "127.0.0.1", "imapPort" to "${mail.imap.port}")
        c.channel("EMAIL", "mailbox", settings, mapOf("password" to "clave"))
        collect(c)
        assertEquals(emptyList(), c.mine())

        arrives { setText("¿Dónde está mi pedido?\n\nEl lun, 1 dic 2026, Andino <x@andino.ec> escribió:\n> Hola\n> Adiós") }
        arrives { setHeader("Auto-Submitted", "auto-replied"); setText("Estoy de vacaciones") }
        collect(c)
        val id = c.mine().single()
        val first = c.messages(id).single()["message"]
        assertEquals("¿Dónde está mi pedido?", first.text("body"))
        assertEquals("Mi pedido", c.open(id)["view"]["conversation"].text("subject"))

        mail.setUser("maria@example.com", "x")
        c.say(id, "Llega mañana", c.upload(id, "guia.pdf", "application/pdf", "%PDF-1.7".toByteArray()))
        val sent = c.last(id, "SENT")
        val received = mail.receivedMessages.last { it.allRecipients.any { r -> r.toString() == "maria@example.com" } }
        assertEquals("Re: Mi pedido", received.subject)
        assertEquals(first.text("externalId"), received.getHeader("In-Reply-To").single())
        assertEquals(sent.text("externalId"), received.messageID)

        arrives { setFrom(InternetAddress("mailer-daemon@example.com")); setText("Final-Recipient: rfc822; maria@example.com\nAction: failed\nDiagnostic-Code: smtp; 550 no such user\n\nMessage-ID: ${sent.text("externalId")}") }
        collect(c)
        assertContains(c.last(id, "FAILED").text("error"), "550 no such user")

        val channel = c.admin.get("$base/channels").ok()[0]
        assertTrue(channel["problem"].isNull)
        c.admin.put("$base/channels/${channel["channel"].text("id")}", mapOf("plan" to channel["channel"]["plan"], "version" to channel["channel"]["version"], "secrets" to mapOf("password" to "mala"))).ok()
        collect(c)
        assertContains(c.admin.get("$base/channels").ok()[0].text("problem"), "contraseña")
    }

    /** Una lectura ahora, sin esperar a que toque. */
    private fun collect(c: Center) {
        TestDatabase.connect(TestDatabase.APP).use { x -> x.createStatement().execute("SELECT set_config('app.tenant_id', '${c.admin.organization}', false)"); x.createStatement().executeUpdate("UPDATE channel_poll SET next_at = now() - interval '1 minute'") }
        runBlocking { context.getBean(Collector::class.java).collect() }
    }

    // ---- chat web ----
    @Test fun `a visitor of the web chat can send a file, but not any file`() {
        val c = Center()
        val channel = c.channel("WEB_CHAT", "stuvvion-webchat", emptyMap(), emptyMap())
        val token = JSON.readTree(http.post().uri("/public/webchat/$channel/sessions").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectBody(String::class.java).returnResult().responseBody).text("token")
        fun send(name: String, type: String, bytes: ByteArray) = http.post().uri("/public/webchat/$channel/attachments?name=$name").header("X-Chat-Token", token).header("Content-Type", type).bodyValue(bytes).exchange().expectBody().returnResult().status.value()
        assertEquals(202, send("cedula.pdf", "application/pdf", "%PDF-1.7".toByteArray()))
        assertEquals(400, send("virus.pdf", "application/pdf", byteArrayOf(0x4D, 0x5A)))
        assertEquals("cedula.pdf", c.messages(c.mine().single()).single()["attachments"][0].text("name"))
    }

    companion object {
        private const val PHONE = "1065550001"
        private const val APP_SECRET = "clave-secreta-de-la-app"
        private val META = mapOf("accessToken" to "token-permanente-de-prueba", "appSecret" to APP_SECRET, "verifyToken" to "palabra-para-verificar")
        private val serial = AtomicInteger()
        private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1)
        private val graph: FakeApi = FakeApi { call -> graphAnswer(call) }
        private fun graphAnswer(call: FakeApi.Call) = when {
            call.path.endsWith("/media") -> FakeApi.Answer(200, """{"id":"subido1"}""")
            call.path.endsWith("/media1") -> FakeApi.Answer(200, """{"url":"${graph.url}/v26.0/descarga","mime_type":"image/png"}""")
            call.path.endsWith("/descarga") -> FakeApi.Answer(200, PNG, "image/png")
            call.path.contains("/42?fields=name") -> FakeApi.Answer(200, """{"name":"Rosa Vera","id":"42"}""")
            "\"falla\"" in call.body -> FakeApi.Answer(400, """{"error":{"message":"Re-engagement message","code":131047}}""")
            call.path.endsWith("/$PHONE/messages") -> FakeApi.Answer(200, """{"messages":[{"id":"wamid.out${serial.incrementAndGet()}"}]}""")
            else -> FakeApi.Answer(200, """{"recipient_id":"42","message_id":"mid.${serial.incrementAndGet()}"}""")
        }
        private val twilio = FakeApi { FakeApi.Answer(201, """{"sid":"SM${serial.incrementAndGet()}x","status":"queued"}""") }
        private val mail = GreenMail(arrayOf(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP), ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP))).apply { start() }

        @JvmStatic @DynamicPropertySource
        fun providers(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.omnichannel.attachments-dir") { Files.createTempDirectory("adjuntos").toString() }
            registry.add("cx.omnichannel.delivery-interval") { "200ms" }
            registry.add("cx.omnichannel.meta-url") { "${graph.url}/v26.0" }
            registry.add("cx.omnichannel.twilio-url") { twilio.url }
            registry.add("cx.omnichannel.insecure-mail") { "true" }
            registry.add("cx.public.url") { "https://cx.andino.ec" }
        }
    }
}
