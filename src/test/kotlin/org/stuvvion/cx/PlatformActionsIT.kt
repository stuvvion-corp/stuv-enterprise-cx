package org.stuvvion.cx

import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.FakeApi
import org.stuvvion.cx.support.FakeSmtp
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually

/** Integraciones, avisos al equipo y lo que un flujo hace fuera de sus tareas. */
@Tag("integration")
class PlatformActionsIT : HttpIT() {
    private fun customer(admin: Person, name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + extra).ok(201)["customer"].text("id")
    private fun sale(admin: Person, customer: String, product: String) = admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to product, "amount" to "100.00")).ok(201)
    private fun step(key: String, kind: String, title: String, vararg extra: Pair<String, Any?>) = mapOf("key" to key, "kind" to kind, "title" to title) + extra
    private fun publish(admin: Person, name: String, plan: Map<String, Any?>): String {
        val id = admin.post("/api/v1/workflows", mapOf("name" to name, "plan" to plan)).ok(201).text("id")
        admin.post("/api/v1/workflows/$id/publication", mapOf("note" to "Primera", "version" to 1)).ok()
        return id
    }
    private fun trail(admin: Person, workflow: String): List<String> {
        val run = eventually("la ejecución") { admin.get("/api/v1/workflow-runs?workflowId=$workflow").ok().toList().map { it["run"] }.firstOrNull { it.text("status") != "RUNNING" } }
        assertEquals("COMPLETED", run.text("status"), run.toString())
        return admin.get("/api/v1/workflow-runs/${run.text("id")}").ok()["entries"].toList().map { it.text("text") }
    }
    private fun notices(who: Person) = who.get("/api/v1/notices").ok()

    @Test fun `an integration receives signed events, retries and warns when it stops answering`() {
        val admin = workspace()
        val answers = AtomicInteger(200)
        val api = FakeApi { FakeApi.Answer(answers.get(), "{}") }
        val base = "/api/v1/integrations"
        join(admin, role(admin, "Nadie", "tasks.work")).first.get(base).ok(403)
        assertEquals("Se registra una venta", admin.get("$base/options").ok()["events"].text("SaleRegistered"))
        val plan = mapOf("name" to "CRM", "url" to "${api.url}/hook", "events" to listOf("SaleRegistered"))
        val created = admin.post(base, plan).ok(201)
        val (id, secret) = created["integration"].text("id") to created.text("secret")
        assertFalse(secret in admin.get(base).ok().toString())

        val ana = customer(admin, "Ana")
        sale(admin, ana, "Tarjeta Oro")
        val call = eventually("el aviso de la venta") { api.calls.firstOrNull() }
        assertEquals("SaleRegistered", call.headers["x-cx-event"])
        val (at, signature) = Regex("t=(\\d+),v1=([0-9a-f]{64})").matchEntire(call.headers.getValue("x-cx-signature"))!!.destructured
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        assertEquals(HexFormat.of().formatHex(mac.doFinal("$at.${call.body}".toByteArray())), signature)
        assertEquals(ana, JSON.readTree(call.body)["data"].text("customerId"))

        answers.set(503)
        admin.post("$base/$id/test").ok(202)
        val waiting = eventually("el reintento") { admin.get("$base/$id/deliveries").ok().toList().firstOrNull { it.text("type") == "test" && !it["response"].isNull } }
        assertEquals(listOf("PENDING", 503), listOf(waiting.text("status"), waiting["response"].intValue()))
        assertContains(eventually("el aviso") { notices(admin)["notices"].toList().firstOrNull() }.text("text"), "«CRM» no responde")
        answers.set(200)
        sql(admin, "UPDATE integration_delivery SET next_attempt_at = now() WHERE status = 'PENDING'")
        eventually("la entrega") { admin.get("$base/$id/deliveries").ok().toList().all { it.text("status") == "SENT" }.takeIf { it } }
        assertTrue(admin.get(base).ok()[0]["failingSince"].isNull)

        val next = admin.post("$base/$id/secret").ok().text("secret")
        assertNotEquals(secret, next)
        admin.put("$base/$id", mapOf("plan" to plan + ("active" to false), "version" to 1)).ok()
        admin.post("$base/$id/test").ok(409)
        assertEquals(0, workspace().get(base).ok().size())
        assertTrue(actions(admin).containsAll(listOf("integration.created", "integration.secret_rotated", "integration.updated")))
    }

    @Test fun `a workflow writes to the customer, tells the team, opens a case and calls another system`() {
        val admin = workspace()
        val (ana, anaId) = join(admin, role(admin, "Operación", "tasks.work"), "ana")
        ana.put("/api/v1/notices/preferences", mapOf("email" to true)).ok()
        val api = FakeApi { FakeApi.Answer(204, ByteArray(0)) }
        val integration = admin.post("/api/v1/integrations", mapOf("name" to "ERP", "url" to api.url)).ok(201)["integration"].text("id")
        val queue = admin.post("/api/v1/contact-center/queues", mapOf("name" to "Atención", "skills" to emptyList<String>(), "agentIds" to emptyList<String>())).ok(201).text("id")
        val channel = admin.post("/api/v1/omnichannel/channels", mapOf("kind" to "SMS", "plan" to mapOf("name" to "SMS", "provider" to "simulated", "queueId" to queue), "secrets" to emptyMap<String, String>())).ok(201)["channel"].text("id")
        val template = admin.post("/api/v1/omnichannel/templates", mapOf("name" to "Gracias", "kinds" to listOf("SMS"), "body" to "Gracias {{primer_nombre}} por {{producto}}")).ok(201).text("id")
        val message = mapOf("channelId" to channel, "templateId" to template, "purpose" to "SERVICE", "values" to mapOf("producto" to "{product}"))
        val steps = listOf(
            step("a", "MESSAGE", "Agradecer", "message" to message, "otherwise" to "b"),
            step("b", "NOTIFY", "Avisar", "text" to "Se vendió {product}", "memberIds" to listOf(anaId)),
            step("c", "CASE", "Bienvenida de {product}", "caseKind" to "REQUEST"),
            step("d", "WEBHOOK", "Enviar al ERP", "integrationId" to integration),
        )
        val plan = mapOf("trigger" to "SaleRegistered", "steps" to steps)
        val broken = steps.toMutableList().also { it[0] = step("a", "MESSAGE", "Agradecer", "message" to message + ("values" to emptyMap<String, String>())) }
        assertContains(admin.post("/api/v1/workflows", mapOf("name" to "Mal", "plan" to mapOf("trigger" to "SaleRegistered", "steps" to broken))).ok(400).text("message"), "producto")
        val workflow = publish(admin, "Venta", plan)

        val rosa = customer(admin, "Rosa Paz", "phone" to "0991234567")
        sale(admin, rosa, "Tarjeta Oro")
        val trail = trail(admin, workflow)
        assertContains(trail.joinToString("\n"), "se puso el mensaje en cola")
        val sent = eventually("el SMS") { admin.get("/api/v1/outreach/messages?customerId=$rosa").ok().toList().singleOrNull { it.text("status") == "DELIVERED" } }
        assertEquals("Gracias Rosa por Tarjeta Oro", sent.text("text"))
        val notice = notices(ana)
        assertEquals(1 to "Se vendió Tarjeta Oro", notice["unread"].intValue() to notice["notices"][0].text("text"))
        eventually("el correo del aviso") { FakeSmtp.received.firstOrNull { it.to == ana.email && "vendi" in it.data } }
        ana.post("/api/v1/notices/read", mapOf("upTo" to notice["notices"][0]["seq"].longValue())).ok(204)
        assertEquals(0, notices(ana)["unread"].intValue())
        assertEquals("Bienvenida de Tarjeta Oro", admin.get("/api/v1/cases?customerId=$rosa").ok()[0]["case"].text("title"))
        val body = eventually("el envío al ERP") { api.calls.firstOrNull() }.let { JSON.readTree(it.body) }
        assertEquals("workflow.step" to "Tarjeta Oro", body.text("type") to body["data"]["facts"].text("product"))
    }

    @Test fun `a calendar workflow starts by itself and only once each time`() {
        val admin = workspace()
        val queue = admin.post("/api/v1/operations/queues", mapOf("name" to "Cierre")).ok(201).text("id")
        val task = step("a", "TASK", "Revisar cartera del {date}", "queueId" to queue)
        val plan = mapOf("trigger" to "Schedule", "schedule" to mapOf("at" to "08:00", "days" to listOf(1, 2, 3, 4, 5, 6, 7)), "steps" to listOf(task))
        admin.post("/api/v1/workflows", mapOf("name" to "Sin hora", "plan" to plan - "schedule")).ok(400)
        val workflow = publish(admin, "Diario", plan)
        assertEquals(0, admin.get("/api/v1/workflow-runs?workflowId=$workflow").ok().size())
        sql(admin, "UPDATE workflow_timer SET next_at = now() - interval '3 days' WHERE workflow_id = '$workflow'")
        assertContains(trail(admin, workflow).first(), "En una fecha u hora")
        val title = eventually("la tarea") { admin.get("/api/v1/tasks").ok().toList().firstOrNull() }["item"].text("title")
        assertEquals("Revisar cartera del ${LocalDate.now(ZoneId.of("America/Guayaquil"))}", title)
        assertEquals(1, admin.get("/api/v1/workflow-runs?workflowId=$workflow").ok().size())
    }

    private fun sql(admin: Person, statement: String) = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
        c.createStatement().executeUpdate(statement)
    }

    companion object {
        @JvmStatic @DynamicPropertySource
        fun platform(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { Base64.getEncoder().encodeToString(ByteArray(32) { 9 }) }
            registry.add("cx.omnichannel.simulator") { "true" }
            registry.add("cx.public.url") { "https://cx.andino.ec" }
            registry.add("cx.outreach.interval") { "300ms" }
            registry.add("cx.integrations.interval") { "200ms" }
            registry.add("cx.integrations.allow-internal") { "true" }
        }
    }
}
