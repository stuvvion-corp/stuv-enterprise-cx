package org.stuvvion.cx

import java.nio.file.Files
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.contactcenter.domain.path
import org.stuvvion.cx.omnichannel.application.Keeper
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 6: atención omnicanal, con el proveedor simulado y el chat web propio. */
@Tag("integration")
class OmnichannelIT : HttpIT() {
    private val base = "/api/v1/omnichannel"
    private val cc = "/api/v1/contact-center"

    /** Espacio con [agents] personas en la cola «Atención» y una cola vacía de escalamiento. */
    private inner class Center(agents: Int = 1) {
        val admin = workspace()
        val people = role(admin, "Agente", "contact.agent", "customers.read").let { role -> List(agents) { join(admin, role) } }
        val agent = people[0].first
        val queue: String
        val second: String
        val dispositions: Map<String, String>
        val roots: List<String>
        init {
            admin.post("$cc/suggested").ok(204)
            queue = queue("Atención", people.map { it.second })
            second = queue("Escalamiento", emptyList())
            val all = admin.get("$cc/dispositions").ok().toList()
            dispositions = all.associate { it["plan"].text("name") to it.text("id") }
            roots = all.filter { it["plan"]["parentId"].isNull }.map { it.text("id") }
        }
        fun queue(name: String, members: List<String>) = admin.post("$cc/queues", mapOf("name" to name, "skills" to emptyList<String>(), "agentIds" to members)).ok(201).text("id")

        fun plan(vararg extra: Pair<String, Any?>) = mapOf("name" to "WhatsApp", "provider" to "simulated", "queueId" to queue, "escalationQueueId" to second) + extra
        fun channel(kind: String = "WHATSAPP", institutionId: String? = null, vararg extra: Pair<String, Any?>): String =
            admin.post("$base/channels", mapOf("kind" to kind, "institutionId" to institutionId, "plan" to plan("name" to "$kind ${serial.incrementAndGet()}", *extra), "secret" to KEY.takeIf { "provider" !in extra.toMap() })).ok(201)["channel"].text("id")
        fun webChat(vararg extra: Pair<String, Any?>) = channel("WEB_CHAT", null, "provider" to "stuvvion-webchat", *extra)

        fun arrives(channel: String, text: String = "Hola", from: String = "0991234567") = admin.post("$base/channels/$channel/simulate", mapOf("from" to from, "name" to "Ana", "text" to text)).ok().text("conversationId")
        fun customer(name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + extra).ok(201)["customer"].text("id")
        fun consent(id: String, channel: String, purpose: String, granted: Boolean = true) = admin.post("/api/v1/customers/$id/consents", mapOf("channel" to channel, "purpose" to purpose, "granted" to granted, "evidence" to "Formulario")).ok()
        fun sql(text: String) = database(admin.organization) { it.createStatement().executeUpdate(text) }
    }

    private fun Person.available() = put("$cc/desk/state", mapOf("state" to "AVAILABLE")).ok()
    private fun Person.inbox() = post("$base/inbox").ok()
    private fun Person.open(id: String) = get("$base/conversations/$id").ok()
    private fun Person.say(id: String, text: String) = post("$base/conversations/$id/messages", mapOf("text" to text))
    private fun JsonNode.ids(field: String) = this[field].toList().map { it["conversation"].text("id") }
    private fun JsonNode.bodies() = this["messages"].toList().map { it["message"].text("body") }
    private fun JsonNode.conversation() = this["view"]["conversation"]
    private fun Person.delivery(id: String, status: String) = eventually("un mensaje $status") { open(id)["messages"].toList().map { it["message"] }.lastOrNull { it.text("direction") == "OUT" }?.takeIf { it.text("status") == status } }
    private fun sweep() = runBlocking { context.getBean(Keeper::class.java).sweep() }
    private fun <T> database(tenant: UUID, action: (java.sql.Connection) -> T): T = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
        action(c)
    }

    private fun webhook(channel: String, payload: Any, key: String = KEY, at: Instant = Instant.now()): Int {
        val body = JSON.writeValueAsString(payload)
        val signature = HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.toByteArray(), "HmacSHA256")) }.doFinal("${at.epochSecond}.$body".toByteArray()))
        return http.post().uri("/webhooks/channels/$channel").contentType(MediaType.APPLICATION_JSON).header("X-Cx-Timestamp", "${at.epochSecond}").header("X-Cx-Signature", signature).bodyValue(body)
            .exchange().expectBody().returnResult().status.value()
    }
    private fun incoming(id: String, text: String, from: String = "0991234567", vararg files: Any) = mapOf("messages" to listOf(mapOf("id" to id, "from" to from, "name" to "Ana", "text" to text, "files" to files.toList())))

    // ---- recorrido completo ----
    @Test fun `a message goes from the provider to an agent, is answered and ends in the customer history`() {
        val c = Center()
        val channel = c.channel("WHATSAPP", null, "dispositionIds" to c.roots, "welcome" to "Gracias por escribir")
        val ana = c.customer("Ana Pérez", "phone" to "0991234567")
        val png = Base64.getEncoder().encodeToString(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1))
        val first = incoming("m-1", "Necesito ayuda", "0991234567", mapOf("name" to "foto.png", "type" to "image/png", "content" to png), mapOf("name" to "virus.exe", "type" to "application/x-msdownload", "content" to png))
        assertEquals(204, webhook(channel, first))
        assertEquals(204, webhook(channel, first)) // el proveedor repite el aviso
        assertEquals(204, webhook(channel, incoming("m-2", "¿Hay alguien?")))

        val waiting = c.agent.inbox()
        assertFalse(waiting["receiving"].booleanValue()) // sin declararse disponible, solo ve la cola
        assertEquals(0, waiting["mine"].size())
        val id = waiting.ids("queued").single()
        c.agent.available()
        assertEquals(listOf(id), c.agent.inbox().ids("mine"))
        val seen = c.agent.open(id)
        assertEquals(listOf("Necesito ayuda", "No se guardaron estos adjuntos: virus.exe", "Gracias por escribir", "¿Hay alguien?"), seen.bodies())
        assertEquals("+593991234567", seen["view"].text("address"))
        assertEquals(2, seen["view"]["unread"].intValue())
        assertEquals(ana, seen["possibleCustomers"][0].text("id"))
        val photo = seen["messages"][0]["attachments"][0].text("id")
        http.get().uri("$base/conversations/$id/attachments/$photo").header("Authorization", "Bearer ${FakeManagement.token(c.agent)}").exchange().expectStatus().isOk
            .expectHeader().contentType("image/png").expectHeader().value("Content-Disposition") { assertTrue(it.startsWith("attachment"), it) }

        assertTrue(seen.conversation()["customerId"].isNull) // el parecido no identifica a nadie
        assertEquals(ana, c.agent.post("$base/conversations/$id/customer", mapOf("customerId" to ana)).ok().conversation().text("customerId"))
        val answered = c.agent.say(id, "Hola Ana\n¿en qué te ayudo?").ok()
        assertTrue(answered.conversation()["dueAt"].isNull)
        assertEquals(0, answered["view"]["unread"].intValue())
        val sent = c.agent.delivery(id, "DELIVERED")
        assertEquals(204, webhook(channel, mapOf("statuses" to listOf(mapOf("reference" to sent.text("externalId"), "status" to "READ"), mapOf("reference" to sent.text("id"), "status" to "SENT")))))
        c.agent.delivery(id, "READ")

        c.agent.post("$base/conversations/$id/close", mapOf("notes" to "x")).ok(400) // falta la tipificación
        c.agent.post("$base/conversations/$id/close", mapOf("dispositionId" to c.dispositions.getValue("Venta"), "notes" to "Resuelto")).ok(204)
        c.agent.say(id, "Tarde").ok(404)
        eventually("el historial del cliente") { c.admin.get("/api/v1/customers/$ana/timeline").ok().toList().find { it.text("type") == "ConversationClosed" } }
        val closed = c.admin.open(id)
        assertEquals("Venta", closed["view"].text("dispositionName"))
        assertEquals(listOf("CREATED", "ASSIGNED", "IDENTIFIED", "CLOSED"), closed["events"].toList().map { it.text("kind") })
        assertTrue(actions(c.admin).containsAll(listOf("channel.created", "conversation.identified", "conversation.closed")))

        // La próxima vez ya se sabe quién es, y es otra conversación.
        webhook(channel, incoming("m-3", "Otra cosa"))
        val next = c.agent.inbox().ids("mine").single()
        assertNotEquals(id, next)
        assertEquals("Ana Pérez", c.agent.open(next)["view"].text("customerName"))
        assertEquals(listOf(id), c.agent.get("$base/conversations/$next/related").ok().toList().map { it["conversation"].text("id") })

        val total = c.admin.get("$base/report?days=1").ok()["channels"].single()
        assertEquals(listOf(2L, 1L, 1L, 3L, 0L), listOf("started", "closed", "inTime", "received", "failed").map { total[it].longValue() })
        assertEquals(1, c.admin.get("$base/report").ok()["agents"].single()["messages"].intValue())
        assertEquals(1, c.admin.get("$base/live").ok().single()["awaiting"].intValue())
    }

    @Test fun `a conversation closes with the reason and the form of its disposition`() {
        val c = Center()
        val form = c.admin.post("$cc/forms", mapOf("name" to "Encuesta", "fields" to listOf(mapOf("key" to "nota", "label" to "Nota", "type" to "NUMBER", "required" to true)))).ok(201).text("id")
        val sale = mapOf("name" to "Venta", "result" to "SUCCESS", "formId" to form, "asksReason" to true)
        c.admin.put("$cc/dispositions/${c.dispositions.getValue("Venta")}", mapOf("plan" to sale, "version" to 1)).ok()
        val id = c.arrives(c.channel("WHATSAPP", null, "dispositionIds" to c.roots))
        c.agent.available(); c.agent.inbox()
        val seen = c.agent.open(id)
        assertEquals("Nota", seen["forms"].single()["fields"][0].text("label"))
        fun close(vararg extra: Pair<String, Any?>) = c.agent.post("$base/conversations/$id/close", mapOf("dispositionId" to c.dispositions.getValue("Venta")) + extra)
        close("reason" to "Oferta").ok(400)
        close("answers" to mapOf("nota" to "9")).ok(400)
        close("reason" to "Oferta", "answers" to mapOf("nota" to "nueve")).ok(400)
        close("reason" to "Oferta", "answers" to mapOf("nota" to "9")).ok(204)
        val closed = c.admin.open(id).conversation()
        assertEquals("Oferta" to "9", closed.text("closeReason") to closed["answers"].text("nota"))
    }

    @Test fun `only a signed notice of an active channel gets in`() {
        val c = Center()
        val channel = c.channel()
        assertEquals(403, webhook(channel, incoming("a", "Hola"), key = "otra-clave-cualquiera"))
        assertEquals(403, webhook(channel, incoming("a", "Hola"), at = Instant.now().minusSeconds(600)))
        assertEquals(404, webhook("${UUID.randomUUID()}", incoming("a", "Hola")))
        assertEquals(400, webhook(channel, "texto"))
        assertEquals(403, webhook(c.webChat(), incoming("a", "Hola"))) // el chat web no recibe avisos
        c.admin.put("$base/channels/$channel", mapOf("plan" to c.plan("active" to false), "version" to 1)).ok()
        assertEquals(403, webhook(channel, incoming("a", "Hola")))
        assertEquals(0, c.agent.inbox()["queued"].size())
    }

    // ---- reparto ----
    @Test fun `each conversation goes to one person and nobody gets more than the limit`() {
        val c = Center(agents = 3)
        val channel = c.channel()
        repeat(17) { c.arrives(channel, from = "09911110${10 + it}") }
        c.people.forEach { it.first.available() }
        val inboxes = Executors.newFixedThreadPool(6).use { pool -> pool.invokeAll((c.people + c.people).map { (p, _) -> Callable { p.inbox() } }).map { it.get() } }
        assertTrue(inboxes.all { it["mine"].size() <= 5 })
        val given = c.people.map { it.first.inbox().ids("mine") }
        assertEquals(listOf(5, 5, 5), given.map { it.size })
        assertEquals(15, given.flatten().toSet().size)
        val left = c.agent.inbox().ids("queued")
        assertEquals(2, left.size)
        // A mano se puede pasar del límite, y solo la toma una persona.
        val claims = Executors.newFixedThreadPool(3).use { pool -> pool.invokeAll(c.people.map { (p, _) -> Callable { p.post("$base/conversations/${left[0]}/claim").status } }).map { it.get() } }
        assertEquals(listOf(200, 409, 409), claims.sorted())
    }

    @Test fun `keywords choose the queue and transfers reach a queue or a person`() {
        val c = Center(agents = 2)
        val channel = c.channel("WHATSAPP", null, "rules" to listOf(mapOf("keywords" to listOf("reclamo"), "queueId" to c.second, "priority" to 9)))
        val (claims, normal) = c.arrives(channel, "Tengo un RECLAMO") to c.arrives(channel, "Hola", "0987654321")
        assertEquals(c.second, c.admin.open(claims).conversation().text("queueId"))
        c.agent.get("$base/conversations/$claims").ok(404) // no es de su cola
        c.agent.post("$base/conversations/$claims/claim").ok(409)
        c.agent.post("$base/conversations/$normal/claim").ok()
        val (other, otherId) = c.people[1]
        other.get("$base/conversations/$normal").ok(404)
        other.post("$base/conversations/$normal/transfer", mapOf("queueId" to c.second, "reason" to "Mía")).ok(404)
        c.agent.post("$base/conversations/$normal/notes", mapOf("text" to "Cuidado: cliente molesto")).ok()
        c.agent.post("$base/conversations/$normal/transfer", mapOf("memberId" to otherId, "reason" to "Sabe más")).ok(204)
        c.agent.say(normal, "Hola").ok(404)
        val received = other.inbox()
        assertEquals(listOf(normal), received.ids("mine"))
        assertEquals("ASSIGNED", received["notices"].single().text("kind"))
        other.post("$base/notices/read", mapOf("upTo" to received["notices"][0]["seq"].longValue())).ok(204)
        assertEquals(0, other.inbox()["notices"].size())
        assertContains(other.open(normal).bodies(), "Cuidado: cliente molesto")
        c.admin.post("$base/conversations/$normal/transfer", mapOf("queueId" to c.second, "reason" to "Mejor aquí")).ok(204)
        assertEquals(0, other.inbox()["mine"].size())
    }

    // ---- plazos ----
    @Test fun `an overdue conversation is escalated once and supervisors know`() {
        val c = Center()
        val id = c.arrives(c.channel())
        c.sql("UPDATE conversation SET due_at = now() - interval '1 minute'")
        assertEquals(1, c.admin.get("$base/live").ok().single()["overdue"].intValue())
        sweep(); sweep()
        val escalated = c.admin.open(id)
        assertEquals(listOf(c.second, "10"), escalated.conversation().let { listOf(it.text("queueId"), it["priority"].toString()) })
        assertEquals(1, escalated["events"].toList().count { it.text("kind") == "ESCALATED" })
        assertEquals(listOf("ESCALATED"), c.admin.get("$base/notices").ok().toList().map { it.text("kind") })
    }

    @Test fun `what an absent agent left unanswered returns to the queue and what nobody continues is closed`() {
        val c = Center()
        val channel = c.channel("WHATSAPP", null, "closeAfterHours" to 72)
        c.agent.available()
        val waiting = c.arrives(channel)
        val answered = c.arrives(channel, from = "0987654321")
        assertEquals(2, c.agent.inbox()["mine"].size())
        c.agent.say(answered, "Dime").ok()
        c.sql("UPDATE conversation SET awaiting_since = now() - interval '10 minutes', assigned_at = now() - interval '10 minutes' WHERE id = '$waiting'")
        sweep()
        assertEquals("ASSIGNED", c.admin.open(waiting).conversation().text("status")) // sigue presente
        c.sql("UPDATE contact_agent SET seen_at = now() - interval '10 minutes'")
        c.sql("UPDATE conversation SET last_message_at = now() - interval '73 hours' WHERE id = '$answered'")
        sweep()
        assertEquals("QUEUED", c.admin.open(waiting).conversation().text("status"))
        assertEquals(listOf("CLOSED", "La persona dejó de responder"), c.admin.open(answered).conversation().let { listOf(it.text("status"), it.text("endReason")) })
    }

    // ---- envíos ----
    @Test fun `a failed delivery is reported and can be repeated, a passing one is retried alone`() {
        val c = Center()
        val channel = c.channel()
        c.agent.available()
        val rejected = c.arrives(channel, from = "0991230000")
        val busy = c.arrives(channel, from = "0991239999")
        c.agent.inbox()
        c.agent.say(rejected, "Hola").ok()
        val failed = c.agent.delivery(rejected, "FAILED")
        assertContains(failed.text("error"), "no existe")
        assertEquals("DELIVERY_FAILED", c.agent.inbox()["notices"].single().text("kind"))
        c.agent.post("$base/conversations/$rejected/messages/${failed.text("id")}/retry").ok()
        c.agent.delivery(rejected, "FAILED")
        c.agent.say(busy, "Uno").ok()
        c.agent.say(busy, "Dos").ok()
        val pending = eventually("un intento") { c.agent.open(busy)["messages"].toList().map { it["message"] }.first { it.text("body") == "Uno" }.takeIf { it.text("status") == "PENDING" && it["attempts"].intValue() == 1 } }
        assertContains(pending.text("error"), "saturado")
        assertEquals(0, c.agent.open(busy)["messages"].last()["message"]["attempts"].intValue()) // el segundo espera al primero
        c.sql("UPDATE conversation_message SET attempts = 4, next_attempt_at = now() WHERE body = 'Uno'")
        eventually("el abandono") { c.agent.open(busy)["messages"].toList().map { it["message"] }.first { it.text("body") == "Uno" }.takeIf { it.text("status") == "FAILED" } }
    }

    @Test fun `attachments are checked and go out only with a message`() {
        val c = Center()
        val id = c.arrives(c.channel())
        c.agent.post("$base/conversations/$id/claim").ok()
        fun upload(name: String, type: String, bytes: ByteArray) = http.post().uri { it.path("$base/conversations/$id/attachments").queryParam("name", name).build() }.header("Authorization", "Bearer ${FakeManagement.token(c.agent)}")
            .contentType(MediaType.parseMediaType(type)).bodyValue(bytes).exchange().expectBody(String::class.java).returnResult().let { it.status.value() to JSON.readTree(it.responseBody) }
        val pdf = "%PDF-".toByteArray() + ByteArray(3_000_000)
        val (status, file) = upload("contrato.pdf", "application/pdf", pdf)
        assertEquals(201, status)
        assertEquals(400, upload("pagina.html", "text/html", "<p>".toByteArray()).first)
        assertEquals(400, upload("foto.png", "image/png", pdf).first)
        assertEquals(400, upload("grande.pdf", "application/pdf", "%PDF-".toByteArray() + ByteArray(10 * 1024 * 1024)).first)
        val sent = c.agent.post("$base/conversations/$id/messages", mapOf("attachmentIds" to listOf(file.text("id")))).ok()
        assertEquals("contrato.pdf", sent["messages"].last()["attachments"].single().text("name"))
        c.agent.post("$base/conversations/$id/messages", mapOf("text" to "Otra vez", "attachmentIds" to listOf(file.text("id")))).ok(400)
        c.agent.delivery(id, "DELIVERED")
        val back = http.mutate().codecs { it.defaultCodecs().maxInMemorySize(-1) }.build().get().uri("$base/conversations/$id/attachments/${file.text("id")}").header("Authorization", "Bearer ${FakeManagement.token(c.agent)}").exchange().expectBody().returnResult().responseBody
        assertContentEquals(pdf, back)
    }

    // ---- permiso de la persona ----
    @Test fun `writing first needs consent and, out of the window, an approved template`() {
        val c = Center()
        val channel = c.channel()
        val ana = c.customer("Ana", "phone" to "0991234567")
        fun start(purpose: String, vararg draft: Pair<String, Any?>) = c.agent.post("$base/conversations", mapOf("channelId" to channel, "customerId" to ana, "purpose" to purpose, "draft" to mapOf(*draft)))
        val template = c.admin.post("$base/templates", mapOf("name" to "Aviso", "kinds" to listOf("WHATSAPP"), "body" to "Hola {{nombre}}")).ok(201)
        val id = template.text("id")
        val filled = arrayOf("templateId" to id, "values" to mapOf("nombre" to "Ana"))
        start("SALES", *filled).ok(409) // sin consentimiento
        c.consent(ana, "WHATSAPP", "SALES")
        start("SALES", "text" to "Hola").ok(409) // fuera de la ventana de 24 horas
        start("SALES", *filled).ok(400) // la plantilla no está aprobada
        c.admin.put("$base/templates/$id", mapOf("plan" to mapOf("name" to "Aviso", "kinds" to listOf("WHATSAPP"), "body" to "Hola {{nombre}}", "externalName" to "aviso_1", "approved" to true), "version" to 1)).ok()
        assertEquals(2, c.admin.get("$base/versions/TEMPLATE/$id").ok().size())
        val conversation = start("SALES", *filled).ok(201)
        assertEquals(listOf("Hola Ana"), conversation.bodies())
        assertFalse(conversation["freeText"].booleanValue())
        start("SALES", *filled).ok(409) // ya hay una abierta
        assertEquals(listOf(id), c.agent.get("$base/options").ok()["templates"].toList().map { it.text("id") })

        c.arrives(channel, "Baja")
        val opted = c.agent.open(conversation.conversation().text("id"))
        assertTrue(opted["optedOut"].booleanValue() && opted["freeText"].booleanValue())
        c.agent.post("$base/conversations/${opted.conversation().text("id")}/close", mapOf("notes" to null)).ok(204)
        start("SALES", "text" to "Una oferta").ok(409)
        val consents = c.admin.get("/api/v1/customers/$ana").ok()["consents"].toList().filter { it.text("purpose") == "SALES" && it.text("channel") == "WHATSAPP" }
        assertTrue(consents.any { !it["granted"].booleanValue() })
        start("SERVICE", "text" to "Tu trámite está listo").ok(201)
    }

    // ---- chat web y video ----
    @Test fun `a visitor chats from an allowed page and sees only their own conversation`() {
        val c = Center()
        val channel = c.webChat("settings" to mapOf("allowedOrigins" to "https://tienda.example"))
        val chat = "/public/webchat/$channel"
        fun visitor(method: String, path: String, token: String? = null, body: Any? = null, origin: String? = null): Pair<Int, JsonNode> {
            val request = http.method(org.springframework.http.HttpMethod.valueOf(method)).uri("http://cx.test$chat$path")
            token?.let { request.header("X-Chat-Token", it) }
            origin?.let { request.header("Origin", it) }
            val result = (if (body == null) request.exchange() else request.contentType(MediaType.APPLICATION_JSON).bodyValue(JSON.writeValueAsString(body)).exchange()).expectBody(String::class.java).returnResult()
            return result.status.value() to (result.responseBody?.takeIf { it.isNotBlank() }?.let(JSON::readTree) ?: JSON.createObjectNode())
        }
        assertEquals(403, visitor("GET", "", origin = "https://otra.example").first)
        assertTrue(visitor("GET", "", origin = "https://tienda.example").second["open"].booleanValue())
        assertContains(http.get().uri("$chat/widget.js").exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!, "attachShadow")
        val token = visitor("POST", "/sessions", body = mapOf("name" to "Luis", "email" to "luis@ejemplo.ec")).also { assertEquals(201, it.first) }.second.text("token")
        val other = visitor("POST", "/sessions", body = emptyMap<String, String>()).second.text("token")
        assertEquals(202, visitor("POST", "/messages", token, mapOf("text" to "<b>Hola</b>")).first)
        assertEquals(400, visitor("POST", "/messages", token, mapOf("text" to " ")).first)
        assertEquals(404, visitor("POST", "/messages", token.substringBefore('.') + ".falsa", mapOf("text" to "Hola")).first)

        val id = c.agent.inbox().ids("queued").single()
        c.agent.post("$base/conversations/$id/claim").ok()
        c.agent.post("$base/conversations/$id/notes", mapOf("text" to "Nota secreta")).ok()
        c.admin.post("$base/channels", mapOf("kind" to "VIDEO", "plan" to mapOf("name" to "Video", "provider" to "video-link", "settings" to mapOf("baseUrl" to "https://video.example")))).ok(201)
        val room = c.agent.post("$base/conversations/$id/video").ok().text("url")
        c.agent.delivery(id, "SENT")
        val lines = visitor("GET", "/messages", token).second.toList()
        assertEquals("<b>Hola</b>", lines[0].text("text"))
        assertContains(lines[1].text("text"), room)
        assertEquals(2, lines.size) // la nota interna no aparece
        assertEquals(listOf("seq", "mine", "text", "at", "files"), lines[1].propertyNames().toList()) // ni quién escribió
        visitor("GET", "/messages?after=${lines[1]["seq"]}", token)
        c.agent.delivery(id, "DELIVERED")
        assertEquals(0, visitor("GET", "/messages", other).second.size())
        assertEquals(0, database(c.admin.organization) { it.createStatement().executeQuery("SELECT count(*) FROM channel_contact WHERE encode(token_hash, 'escape') LIKE '%${token.substringAfter('.')}%'").run { next(); getInt(1) } })
    }

    // ---- permisos y configuración ----
    @Test fun `secrets, permissions, institutions and tenants are respected`() {
        val c = Center()
        val bank = c.admin.post("/api/v1/institutions", mapOf("code" to "BCO", "name" to "Banco", "kind" to "BANK")).ok(201).text("id")
        val channel = c.channel(institutionId = bank)
        val listed = c.admin.get("$base/channels").ok().single()
        assertTrue(listed["hasSecret"].booleanValue() && listed["simulated"].booleanValue())
        for (path in listOf("$base/channels", "$base/versions/CHANNEL/$channel", "/api/v1/audit-events?limit=200")) assertFalse(KEY in c.admin.get(path).ok().toString())
        val id = c.arrives(channel)
        c.agent.available()
        assertEquals(0, c.agent.inbox().let { it["mine"].size() + it["queued"].size() }) // no está autorizada en el banco
        c.agent.get("$base/conversations/$id").ok(404)
        c.admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(c.people[0].second))).ok()
        assertEquals(listOf(id), c.agent.inbox().ids("mine"))

        for (path in listOf("channels", "templates", "conversations", "live", "report")) c.agent.get("$base/$path").ok(403)
        c.agent.post("$base/channels", mapOf("kind" to "WHATSAPP", "plan" to c.plan())).ok(403)
        val stranger = Center()
        stranger.admin.get("$base/conversations/$id").ok(404)
        stranger.admin.put("$base/channels/$channel", mapOf("plan" to stranger.plan(), "version" to 1)).ok(404)
        assertEquals(0, stranger.admin.get("$base/conversations").ok().size())
        assertEquals(0, database(stranger.admin.organization) { it.createStatement().executeQuery("SELECT count(*) FROM conversation_message").run { next(); getInt(1) } })
        call(null, org.springframework.http.HttpMethod.GET, "$base/channels").ok(401)

        c.admin.put("$base/channels/$channel", mapOf("plan" to c.plan("name" to "Nuevo"), "version" to 1)).ok()
        c.admin.put("$base/channels/$channel", mapOf("plan" to c.plan("name" to "Viejo"), "version" to 1)).ok(409)
        c.admin.post("$base/channels", mapOf("kind" to "WHATSAPP", "plan" to c.plan("provider" to "inventado"))).ok(400)
        c.admin.post("$base/channels", mapOf("kind" to "WHATSAPP", "plan" to c.plan("queueId" to "${UUID.randomUUID()}"))).ok(400)
        c.admin.post("$base/channels", mapOf("kind" to "WHATSAPP", "plan" to c.plan("name" to "Corta"), "secret" to "corta")).ok(400)
    }

    companion object {
        private const val KEY = "clave-de-prueba-larga"
        private val serial = AtomicInteger()
        private val attachments = Files.createTempDirectory("adjuntos")

        @JvmStatic @DynamicPropertySource
        fun omnichannel(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.omnichannel.simulator") { "true" }
            registry.add("cx.omnichannel.attachments-dir") { attachments.toString() }
            registry.add("cx.omnichannel.delivery-interval") { "200ms" }
        }
    }
}
