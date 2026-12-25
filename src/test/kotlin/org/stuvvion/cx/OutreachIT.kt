package org.stuvvion.cx

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.GreenMailUtil
import com.icegreen.greenmail.util.ServerSetup
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Envíos masivos, avisos y reglas que escriben. */
@Tag("integration")
class OutreachIT : HttpIT() {
    private val base = "/api/v1/outreach"
    private val omni = "/api/v1/omnichannel"

    private fun customer(admin: Person, name: String, vararg contact: Pair<String, Any?>): String = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + contact).ok(201)["customer"].text("id")
    private fun consent(admin: Person, id: String, channel: String, granted: Boolean = true, purpose: String = "MARKETING") =
        admin.post("/api/v1/customers/$id/consents", mapOf("channel" to channel, "purpose" to purpose, "granted" to granted, "evidence" to "Formulario")).ok()
    private fun segment(admin: Person) = admin.post("/api/v1/segments", mapOf("name" to "Todos", "criteria" to mapOf("kind" to "PERSON"))).ok(201).text("id")
    private fun queue(admin: Person) = admin.post("/api/v1/contact-center/queues", mapOf("name" to "Atención", "skills" to emptyList<String>(), "agentIds" to emptyList<String>())).ok(201).text("id")
    private fun simulated(admin: Person, kind: String, queue: String) = admin.post("$omni/channels", mapOf("kind" to kind, "plan" to mapOf("name" to kind, "provider" to "simulated", "queueId" to queue), "secrets" to emptyMap<String, String>())).ok(201)["channel"].text("id")
    private fun mailbox(admin: Person, queue: String): String {
        val settings = mapOf("from" to "ofertas@andino.ec", "fromName" to "Andino", "smtpHost" to "127.0.0.1", "smtpPort" to "${mail.smtp.port}")
        mail.setUser("ofertas@andino.ec", "clave")
        return admin.post("$omni/channels", mapOf("kind" to "EMAIL", "plan" to mapOf("name" to "Correo", "provider" to "mailbox", "queueId" to queue, "settings" to settings), "secrets" to mapOf("password" to "clave"))).ok(201)["channel"].text("id")
    }
    private fun template(admin: Person, kind: String, body: String, vararg extra: Pair<String, Any?>) = admin.post("$omni/templates", mapOf("name" to "Plantilla $kind ${body.hashCode()}", "kinds" to listOf(kind), "body" to body) + extra).ok(201).text("id")
    private fun mailTo(address: String) = eventually("un correo a $address") { mail.receivedMessages.lastOrNull { m -> m.allRecipients.any { it.toString() == address } } }
    private fun messages(admin: Person, query: String) = admin.get("$base/messages?$query").ok().toList()
    private fun status(admin: Person, id: String, status: String) = eventually("el envío en $status") { admin.get("$base/broadcasts/$id").ok().takeIf { it["broadcast"].text("status") == status } }
    private fun public(method: HttpMethod, path: String) = http.method(method).uri(path).exchange().expectBody(String::class.java).returnResult()

    @Test fun `a mail broadcast reaches only who agreed, counts clicks and lets people leave`() {
        val admin = workspace()
        val writer = join(admin, role(admin, "Redacción", "growth.read", "customers.read", "broadcasts.manage")).first
        val channel = mailbox(admin, queue(admin))
        val run = UUID.randomUUID().toString().take(8)
        val ana = customer(admin, "Ana <b>Pérez</b>", "email" to "ana-$run@example.com").also { consent(admin, it, "EMAIL") }
        customer(admin, "Beto", "email" to "beto-$run@example.com") // nunca autorizó
        val carla = customer(admin, "Carla", "email" to "carla-$run@example.com").also { consent(admin, it, "EMAIL") }
        customer(admin, "Dora").also { consent(admin, it, "EMAIL") } // sin correo
        val everyone = segment(admin)

        assertEquals(4 to 2, writer.get("$base/audience?segmentId=$everyone&channelId=$channel&purpose=MARKETING").ok().let { it["total"].intValue() to it["writable"].intValue() })
        val blocks = listOf(
            mapOf("type" to "HEADING", "text" to "Hola {{primer_nombre}}"), mapOf("type" to "TEXT", "text" to "Una tarjeta <b>nueva</b> de {{empresa}}."), mapOf("type" to "BUTTON", "text" to "Pídela", "url" to "https://andino.ec/tarjeta?a=1&b=2"),
        )
        val content = mapOf("subject" to "{{primer_nombre}}, una oferta", "blocks" to blocks)
        val plan = mapOf("name" to "Tarjeta", "channelId" to channel, "segmentId" to everyone, "purpose" to "MARKETING", "content" to content, "perMinute" to 600, "window" to null)
        assertContains(writer.post("$base/broadcasts", plan + ("content" to content + ("subject" to "{{saldo}}"))).ok(400).toString(), "saldo")
        writer.post("$base/broadcasts", plan + ("content" to content + ("blocks" to listOf(mapOf("type" to "BUTTON", "text" to "x", "url" to "javascript:alert(1)"))))).ok(400)
        assertContains(writer.post("$base/preview", mapOf("channelId" to channel, "content" to content)).ok().text("html"), "&lt;b&gt;nueva&lt;/b&gt;")

        val draft = writer.post("$base/broadcasts", plan).ok(201)["broadcast"]
        val id = draft.text("id")
        writer.post("$base/broadcasts/$id/test", mapOf("to" to "jefa-$run@example.com")).ok(204)
        assertEquals("[Prueba] Persona, una oferta", mailTo("jefa-$run@example.com").subject)
        writer.post("$base/broadcasts/$id/launch", mapOf("version" to 1)).ok(403)
        admin.post("$base/broadcasts/$id/launch", mapOf("version" to 7)).ok(409)
        admin.post("$base/broadcasts/$id/launch", mapOf("version" to 1)).ok()
        val done = status(admin, id, "DONE")
        assertEquals(listOf(2, 0, 2), listOf(done["progress"]["sent"].intValue(), done["progress"]["failed"].intValue(), done["broadcast"]["excluded"].intValue()))
        assertTrue(mail.receivedMessages.none { m -> m.allRecipients.any { "beto-$run" in it.toString() } })

        val letter = mailTo("ana-$run@example.com")
        assertEquals("Ana, una oferta", letter.subject)
        val html = GreenMailUtil.getBody(letter).replace("=\r\n", "").replace("=3D", "=").substringAfter("<!DOCTYPE")
        assertFalse("<b>nueva</b>" in html)
        val unsubscribe = letter.getHeader("List-Unsubscribe").single().trim('<', '>')
        assertEquals("List-Unsubscribe=One-Click", letter.getHeader("List-Unsubscribe-Post").single())
        val path = unsubscribe.removePrefix("https://cx.andino.ec")
        assertContains(html, "$unsubscribe/0")

        val hop = public(HttpMethod.GET, "$path/0")
        assertEquals(302 to "https://andino.ec/tarjeta?a=1&b=2", hop.status.value() to hop.responseHeaders.location.toString())
        assertEquals(404, public(HttpMethod.GET, "$path/9").status.value())
        assertEquals(404, public(HttpMethod.GET, "/m/${UUID.randomUUID()}").status.value())
        assertEquals(1, admin.get("$base/broadcasts/$id/links").ok()[0]["people"].intValue())

        // Abrir el enlace no da de baja: lo hacen los antivirus. Pulsar, sí.
        assertContains(public(HttpMethod.GET, path).responseBody!!, "<button>")
        fun agreed(of: String) = admin.get("/api/v1/customers/$of").ok()["consents"].toList().first { it.text("channel") == "EMAIL" && it.text("purpose") == "MARKETING" }["granted"].booleanValue()
        assertTrue(agreed(ana))
        repeat(2) { assertEquals(200, public(HttpMethod.POST, path).status.value()) }
        assertFalse(agreed(ana))
        assertEquals(1, admin.get("$base/broadcasts/$id").ok()["progress"]["unsubscribed"].intValue())
        // Aunque alguien vuelva a marcar el permiso, la dirección que pidió la baja no recibe publicidad.
        consent(admin, ana, "EMAIL")
        val second = admin.post("$base/broadcasts", plan + ("name" to "Otra")).ok(201)["broadcast"].text("id")
        admin.post("$base/broadcasts/$second/launch", mapOf("version" to 1)).ok()
        status(admin, second, "DONE")
        assertEquals(listOf(carla), messages(admin, "broadcastId=$second").map { it.text("customerId") })
        assertEquals(2, messages(admin, "customerId=$carla").size)
        assertEquals(0, workspace().get("$base/broadcasts").ok().size())
        assertTrue(actions(admin).containsAll(listOf("broadcast.created", "broadcast.launched", "broadcast.tested")))
    }

    @Test fun `a broadcast can be scheduled, paused, resumed and cancelled`() {
        val admin = workspace()
        val channel = simulated(admin, "SMS", queue(admin))
        repeat(3) { n -> customer(admin, "Cliente $n", "phone" to "099100000${n + 1}").also { consent(admin, it, "SMS") } }
        val plan = mapOf("name" to "SMS", "channelId" to channel, "segmentId" to segment(admin), "purpose" to "MARKETING", "content" to mapOf("text" to "Hola {{nombre}}"), "perMinute" to 1, "window" to null)
        fun act(id: String, action: String, vararg extra: Pair<String, Any?>): JsonNode {
            val version = admin.get("$base/broadcasts/$id").ok()["broadcast"]["version"].longValue()
            return admin.post("$base/broadcasts/$id/$action", mapOf("version" to version) + extra).ok()
        }
        val id = admin.post("$base/broadcasts", plan).ok(201)["broadcast"].text("id")
        admin.post("$base/broadcasts/$id/launch", mapOf("version" to 1, "at" to "2020-01-01T00:00:00Z")).ok(400)
        assertEquals("SCHEDULED", act(id, "launch", "at" to Instant.now().plusSeconds(3600).toString())["broadcast"].text("status"))
        assertEquals("DRAFT", act(id, "pause")["broadcast"].text("status"))
        act(id, "launch")
        // Uno por minuto: sale uno y los demás esperan.
        val first = eventually("un enviado") { admin.get("$base/broadcasts/$id").ok()["progress"].takeIf { it["delivered"].intValue() == 1 } }
        assertEquals(2, first["pending"].intValue())
        assertEquals("PAUSED", act(id, "pause")["broadcast"].text("status"))
        act(id, "resume")
        assertEquals(3, status(admin, id, "SENDING")["progress"].let { it["pending"].intValue() + it["delivered"].intValue() }) // sin repetir a nadie
        val cancelled = act(id, "cancel")
        assertEquals("CANCELLED" to 2, cancelled["broadcast"].text("status") to cancelled["progress"]["skipped"].intValue())
        admin.post("$base/broadcasts/$id/resume", mapOf("version" to cancelled["broadcast"]["version"])).ok(409)
    }

    @Test fun `whatsapp only accepts approved templates`() {
        val admin = workspace()
        val channel = simulated(admin, "WHATSAPP", queue(admin))
        customer(admin, "Ana", "phone" to "0991234567").also { consent(admin, it, "WHATSAPP") }
        val pending = template(admin, "WHATSAPP", "Hola {{nombre}}")
        val ready = template(admin, "WHATSAPP", "Hola {{nombre}}, tu código es {{codigo}}", "externalName" to "codigo", "approved" to true)
        val plan = mapOf("name" to "WA", "channelId" to channel, "segmentId" to segment(admin), "purpose" to "MARKETING", "window" to null)
        assertContains(admin.post("$base/broadcasts", plan + ("content" to mapOf("templateId" to pending))).ok(400).toString(), "aprobó")
        assertContains(admin.post("$base/broadcasts", plan + ("content" to mapOf("templateId" to ready))).ok(400).toString(), "codigo")
        val id = admin.post("$base/broadcasts", plan + ("content" to mapOf("templateId" to ready, "templateValues" to mapOf("codigo" to "ORO-10")))).ok(201)["broadcast"].text("id")
        admin.post("$base/broadcasts/$id/launch", mapOf("version" to 1)).ok()
        assertEquals(1, status(admin, id, "DONE")["progress"]["delivered"].intValue())
    }

    @Test fun `rules and notices write on their own, once, and respect who said no`() {
        val admin = workspace()
        val channel = simulated(admin, "SMS", queue(admin))
        val welcome = template(admin, "SMS", "Hola {{primer_nombre}}, vimos tu interés en {{interes}}")
        val sold = template(admin, "SMS", "{{nombre}}, registramos {{producto}} por {{valor}}")
        fun rule(name: String, trigger: String, template: String, purpose: String) = admin.post(
            "/api/v1/automation-rules", mapOf("plan" to mapOf("name" to name, "trigger" to trigger, "assignees" to emptyList<String>(), "assignOwner" to false, "active" to true, "message" to mapOf("channelId" to channel, "templateId" to template, "purpose" to purpose))),
        )
        rule("Bienvenida", "LEAD_CREATED", welcome, "SERVICE").ok(201)
        rule("Oferta", "LEAD_CREATED", welcome, "MARKETING").ok(201)
        assertContains(rule("Mal", "LEAD_CREATED", template(admin, "SMS", "{{saldo}}"), "SERVICE").ok(400).toString(), "saldo")
        val lead = admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Rosa Vera", "phone" to "0997654321", "interest" to "Tarjeta Oro")).ok(201)["lead"].text("id")
        val greeted = eventually("el saludo") { admin.get("$base/messages").ok().toList().singleOrNull { it.text("status") == "DELIVERED" } }
        assertEquals("Hola Rosa, vimos tu interés en Tarjeta Oro" to "+593997654321", greeted.text("text") to greeted.text("address"))
        eventually("la nota del que no salió") { admin.get("/api/v1/leads/$lead/history").body.toString().takeIf { "No autorizó" in it } }

        val events = admin.get("$base/notice-events").ok().toList().map { it.text("event") }
        assertTrue("SALE" in events && "CASE_RESOLVED" in events)
        val notice = mapOf("event" to "SALE", "channelId" to channel, "templateId" to sold)
        admin.post("$base/notices", notice + ("templateId" to welcome)).ok(400)
        admin.post("$base/notices", notice).ok(201)
        val ana = customer(admin, "Ana", "phone" to "0991234567")
        val luis = customer(admin, "Luis", "phone" to "0991234568").also { consent(admin, it, "SMS", false, "SERVICE") }
        for (who in listOf(luis, ana)) admin.post("/api/v1/sales", mapOf("customerId" to who, "product" to "Tarjeta Oro", "amount" to 50)).ok(201)
        val told = eventually("el aviso de la venta") { messages(admin, "customerId=$ana").singleOrNull { it.text("status") == "DELIVERED" } }
        assertContains(told.text("text"), "Ana, registramos Tarjeta Oro por 50")
        assertEquals(0, messages(admin, "customerId=$luis").size)
    }

    companion object {
        private val mail = GreenMail(arrayOf(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP))).apply { start() }

        @JvmStatic @DynamicPropertySource
        fun outreach(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { Base64.getEncoder().encodeToString(ByteArray(32) { 9 }) }
            registry.add("cx.omnichannel.simulator") { "true" }
            registry.add("cx.omnichannel.insecure-mail") { "true" }
            registry.add("cx.public.url") { "https://cx.andino.ec" }
            registry.add("cx.outreach.interval") { "300ms" }
        }
    }
}
