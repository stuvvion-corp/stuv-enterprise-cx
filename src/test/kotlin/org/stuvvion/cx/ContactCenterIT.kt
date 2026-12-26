package org.stuvvion.cx

import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 4: Contact Center. */
@Tag("integration")
class ContactCenterIT : HttpIT() {
    private val base = "/api/v1/contact-center"

    /** Espacio con tipificaciones sugeridas, una cola y [agents] personas en ella. */
    private inner class Center(agents: Int = 1, skills: List<String> = emptyList()) {
        val admin = workspace()
        val role = role(admin, "Agente", "contact.agent", "customers.read")
        val people = List(agents) { join(admin, role) }
        val agent = people[0].first
        val queue: String
        val dispositions: Map<String, String>
        init {
            admin.post("$base/suggested").ok(204)
            queue = admin.post("$base/queues", mapOf("name" to "Ventas", "skills" to skills, "agentIds" to people.map { it.second })).ok(201).text("id")
            dispositions = admin.get("$base/dispositions").ok().toList().associate { it["plan"].text("name") to it.text("id") }
        }

        fun plan(vararg extra: Pair<String, Any?>) = mapOf(
            "name" to "Tarjetas", "direction" to "OUTBOUND", "purpose" to "SALES", "queueId" to queue, "dispositionIds" to admin.get("$base/dispositions").ok().toList().filter { it["plan"]["parentId"].isNull }.map { it.text("id") },
            "days" to (1..7).toList(), "opensAt" to "00:00", "closesAt" to "23:59:59", "script" to "Buenos días",
        ) + extra

        fun campaign(code: String = "TAR", institutionId: String? = null, vararg extra: Pair<String, Any?>): String {
            val id = admin.post("$base/campaigns", mapOf("code" to code, "institutionId" to institutionId, "plan" to plan(*extra))).ok(201).text("id")
            admin.post("$base/campaigns/$id/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
            return id
        }

        fun customer(name: String, phone: String? = "0991234567", consent: Boolean? = true, institutionId: String? = null): String {
            val id = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name, "phone" to phone, "institutionId" to institutionId)).ok(201)["customer"].text("id")
            if (consent != null) consent(id, consent)
            return id
        }
        fun consent(id: String, granted: Boolean) = admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "VOICE", "purpose" to "SALES", "granted" to granted, "evidence" to "Formulario")).ok()

        val everyone by lazy { admin.post("/api/v1/segments", mapOf("name" to "Todos", "criteria" to emptyMap<String, Any>())).ok(201).text("id") }
        fun load(campaign: String): JsonNode = admin.post("$base/campaigns/$campaign/contacts", mapOf("segmentId" to everyone)).ok()
        fun contact(campaign: String) = admin.get("$base/campaigns/$campaign/contacts").ok().toList().single()["contact"]
        fun makeDue() = database(admin.organization) { it.createStatement().execute("UPDATE campaign_contact SET next_attempt_at = now() - interval '1 minute' WHERE status = 'PENDING'") }

        fun close(who: Person, id: String, disposition: String, vararg extra: Pair<String, Any?>) = who.post("$base/desk/calls/$id/close", mapOf("dispositionId" to dispositions.getValue(disposition)) + extra)
        /** Acepta, habla y termina lo que se le ofreció. */
        fun talk(who: Person): String {
            val id = who.sync().work().text("id")
            who.post("$base/desk/calls/$id/start").ok()
            who.post("$base/desk/calls/$id/end").ok()
            return id
        }
    }

    private fun Person.available() = put("$base/desk/state", mapOf("state" to "AVAILABLE")).ok()
    private fun Person.sync() = post("$base/desk/sync").ok()
    private fun JsonNode.work() = this["work"]["interaction"]
    /** Hora del espacio dentro de [seconds]. */
    private fun local(seconds: Long) = LocalDateTime.now(ZoneId.of("America/Guayaquil")).plusSeconds(seconds).toString()
    private fun <T> database(tenant: UUID, action: (java.sql.Connection) -> T): T = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
        action(c)
    }

    // ---- recorrido completo ----
    @Test fun `an outbound call goes from the segment to the customer history`() {
        val c = Center()
        val form = c.admin.post("$base/forms", mapOf("name" to "Venta", "fields" to listOf(mapOf("key" to "plan", "label" to "Plan", "type" to "CHOICE", "required" to true, "options" to listOf("Oro", "Plata"))))).ok(201)
        val sale = c.admin.get("$base/dispositions").ok().toList().first { it["plan"].text("name") == "Venta" }
        c.admin.put("$base/dispositions/${sale.text("id")}", mapOf("plan" to mapOf("name" to "Venta", "category" to "Contacto efectivo", "result" to "SUCCESS", "formId" to form.text("id")), "version" to 1)).ok()
        val ana = c.customer("Ana")
        c.customer("Sin permiso", "0987654321", consent = null)
        c.customer("Sin teléfono", null)
        val campaign = c.campaign()
        assertEquals(listOf(1, 0, 1, 1), c.load(campaign).let { r -> listOf("added", "already", "withoutPhone", "withoutConsent").map { r[it].intValue() } })
        assertEquals(1, c.load(campaign)["already"].intValue())

        assertEquals("OFFLINE", c.agent.sync().text("state")) // sin declararse disponible no recibe nada
        c.agent.available()
        val offered = c.agent.sync()
        assertEquals("RINGING", offered.text("state"))
        val call = offered.work()
        assertEquals(listOf(ana, "+593991234567", "OFFERED"), listOf(call.text("customerId"), call.text("phone"), call.text("status")))
        val id = call.text("id")
        assertEquals(id, c.agent.sync().work().text("id")) // repetir no entrega otra
        val work = c.agent.get("$base/desk/work").ok()
        assertEquals("Buenos días", work["campaign"]["plan"].text("script"))
        assertEquals("Venta", work["forms"][0]["plan"].text("name"))

        c.agent.post("$base/desk/calls/$id/end").ok(409) // todavía no empezó
        assertEquals("ON_CALL", c.agent.post("$base/desk/calls/$id/start").ok().text("state"))
        c.agent.put("$base/desk/state", mapOf("state" to "OFFLINE")).ok(409)
        c.close(c.agent, id, "Venta").ok(409) // primero termina la llamada
        assertEquals("WRAP_UP", c.agent.post("$base/desk/calls/$id/end").ok().text("state"))
        c.close(c.agent, id, "Venta").ok(400) // falta el formulario
        c.close(c.agent, id, "No le interesa").ok(400) // tiene subtipificaciones
        val pause = c.agent.get("$base/desk/options").ok()["pauses"].toList().first { it["plan"].text("name") == "Almuerzo" }.text("id")
        val closed = c.close(c.agent, id, "Venta", "answers" to mapOf("plan" to "Oro"), "notes" to "Quiere entrega\nel lunes", "pauseId" to pause).ok()
        assertEquals("PAUSED", closed.text("state"))
        assertEquals(1, closed["today"]["successes"].intValue())
        c.close(c.agent, id, "Venta", "answers" to mapOf("plan" to "Oro")).ok(404)
        assertEquals("DONE", c.contact(campaign).text("status"))

        // El formulario cambia después; lo respondido se lee con las preguntas de entonces.
        c.admin.put("$base/forms/${form.text("id")}", mapOf("plan" to mapOf("name" to "Venta", "fields" to listOf(mapOf("key" to "otro", "label" to "Otro", "type" to "TEXT"))), "version" to 1)).ok()
        val detail = c.admin.get("$base/interactions/$id").ok()
        assertEquals("Oro", detail["view"]["interaction"]["answers"].text("plan"))
        assertEquals("Plan", detail["form"]["fields"][0].text("label"))
        assertEquals(2, c.admin.get("$base/versions/FORM/${form.text("id")}").ok().size())
        repeat(100) {
            if (c.admin.get("/api/v1/customers/$ana/timeline").ok().toList().any { it.text("type") == "InteractionClosed" }) {
                // Ejerce su derecho a la eliminación: la llamada sigue contando, sin decir de quién fue ni qué dijo.
                forget(c.admin, ana, "991234567", "Quiere entrega")
                assertTrue(c.admin.get("$base/interactions/$id").ok()["view"]["interaction"]["answers"].let { it == null || it.isNull || it.isEmpty })
                assertEquals("(eliminado)", c.admin.get("$base/interactions/$id").ok()["view"]["interaction"].text("phone"))
                assertEquals("EXCLUDED", c.contact(campaign).text("status"))
                return
            }
            Thread.sleep(100)
        }
        error("El historial del cliente no recibió la llamada")
    }

    // ---- reparto ----
    @Test fun `dispositions have several levels and their own reason, and goals are measured`() {
        val c = Center()
        fun disposition(name: String, parent: String?, vararg extra: Pair<String, Any?>) = c.admin.post("$base/dispositions", mapOf("name" to name, "parentId" to parent, "result" to "SUCCESS") + extra)
        val root = c.dispositions.getValue("Consulta resuelta")
        val second = disposition("Tarjeta", root).ok(201).text("id")
        val third = disposition("Bloqueo", second).ok(201).text("id")
        val last = disposition("Robo", third, "asksReason" to true).ok(201).text("id")
        disposition("Demasiado", last).ok(400)
        c.admin.post("$base/campaigns", mapOf("code" to "META", "plan" to c.plan("goalTotal" to 5, "goalDaily" to 9))).ok(400)
        val campaign = c.campaign("TAR", null, "goalTotal" to 100, "goalDaily" to 10)
        val ana = c.customer("Ana")
        c.load(campaign)
        c.agent.available()
        val id = c.talk(c.agent)
        assertTrue(c.agent.get("$base/desk/work").ok()["history"].isArray)
        fun close(disposition: String, vararg extra: Pair<String, Any?>) = c.agent.post("$base/desk/calls/$id/close", mapOf("dispositionId" to disposition) + extra)
        close(third).ok(400) // tiene otra dentro
        close(last).ok(400) // falta el motivo
        close(last, "reason" to "Le robaron la cartera").ok()
        assertEquals("Le robaron la cartera", c.admin.get("$base/interactions/$id").ok()["view"]["interaction"].text("closeReason"))
        val entry = eventually("el historial") { c.admin.get("/api/v1/customers/$ana/timeline").ok().toList().find { it.text("type") == "InteractionClosed" } }
        assertTrue("Consulta resuelta · Tarjeta · Bloqueo · Robo. Le robaron la cartera" in entry.text("text"), entry.text("text"))
        val view = c.admin.get("$base/campaigns").ok().toList().single()
        assertEquals(listOf(100, 10, 1, 1), listOf(view["campaign"]["plan"]["goalTotal"], view["campaign"]["plan"]["goalDaily"], view["successes"], view["successesToday"]).map { it.intValue() })
        // La siguiente llamada llega con lo que ya pasó.
        c.agent.post("$base/desk/calls", mapOf("campaignId" to c.campaign("OTRA"), "phone" to "0991234567", "customerId" to ana)).ok()
        assertTrue(c.agent.get("$base/desk/work").ok()["history"].toList().any { "Robo" in it.text("text") })
    }

    @Test fun `each contact is given to one person even when all ask at once`() {
        val c = Center(agents = 6)
        repeat(6) { c.customer("Cliente $it", "099000000$it") }
        c.load(c.campaign("PRO", null, "strategy" to "PROGRESSIVE"))
        c.people.forEach { (p, _) -> p.available() }
        val desks = c.people.map { (p, _) -> { p.sync() } }.parallelStream().map { it() }.toList()
        assertTrue(desks.all { it.text("state") == "ON_CALL" }, desks.toString()) // progresiva: la llamada ya está en curso
        assertEquals(6, desks.map { it.work().text("customerId") }.toSet().size)
    }

    @Test fun `someone waiting goes before outbound calls and nobody is offered what they cannot attend`() {
        val c = Center(agents = 2, skills = listOf("Inglés"))
        val (skilled, skilledId) = c.people[1]
        c.admin.put("$base/agents/$skilledId/skills", mapOf("skills" to listOf("INGLÉS"))).ok()
        c.customer("Ana")
        c.load(c.campaign())
        val inbound = c.campaign("ENT", null, "direction" to "INBOUND", "purpose" to "SERVICE")
        val waiting = c.admin.post("$base/campaigns/$inbound/waiting", mapOf("phone" to "0991234567")).ok(201)["interaction"].text("id")
        c.agent.available()
        assertTrue(c.agent.sync()["work"].isNull) // le falta la habilidad
        skilled.available()
        val offered = skilled.sync().work()
        assertEquals(waiting, offered.text("id"))
        skilled.post("$base/desk/calls/$waiting/skip", mapOf("reason" to "x")).ok(409)

        // Si no contesta a tiempo, la llamada vuelve a la cola con su antigüedad y la persona queda fuera de línea.
        database(c.admin.organization) { it.createStatement().execute("UPDATE interaction SET offered_at = now() - interval '1 minute' WHERE id = '$waiting'") }
        val live = c.admin.get("$base/live").ok()
        assertEquals(1, live["queues"][0]["waiting"].intValue())
        assertEquals("OFFLINE", skilled.sync().text("state"))
        skilled.available()
        assertEquals(waiting, skilled.sync().work().text("id"))
        skilled.post("$base/desk/calls/$waiting/start").ok()
        assertEquals(listOf("Ana"), skilled.get("$base/desk/work").ok()["possibleCustomers"].toList().map { it.text("name") }) // se sugiere, no se decide
        val queue = c.admin.get("$base/live").ok()["queues"][0]
        assertEquals(listOf(0, 1, 1), listOf("waiting", "answered", "inTime").map { queue[it].intValue() })
    }

    @Test fun `who closes the browser stops receiving calls`() {
        val c = Center()
        c.agent.available()
        database(c.admin.organization) { it.createStatement().execute("UPDATE contact_agent SET seen_at = now() - interval '5 minutes'") }
        assertEquals(0, c.admin.get("$base/live").ok()["agents"].size())
        assertEquals("OFFLINE", c.agent.sync().text("state"))
        // El historial de estados no se reescribe.
        database(c.admin.organization) { db ->
            assertContains(assertFailsWith<SQLException> { db.createStatement().execute("DELETE FROM contact_agent_log") }.message.orEmpty(), "permission denied")
        }
    }

    // ---- reglas de contacto ----
    @Test fun `unanswered calls are retried up to the limit`() {
        val c = Center()
        c.customer("Ana")
        val campaign = c.campaign("REI", null, "maxAttempts" to 2)
        c.load(campaign)
        c.agent.available()
        c.close(c.agent, c.talk(c.agent), "Ocupado").ok()
        val waiting = c.contact(campaign)
        assertEquals(listOf("PENDING", "1"), listOf(waiting.text("status"), waiting["attempts"].toString()))
        assertTrue(Instant.parse(waiting.text("nextAttemptAt")) > Instant.now() + Duration.ofMinutes(28)) // la espera propia de «Ocupado»
        assertTrue(c.agent.sync()["work"].isNull)
        c.makeDue()
        c.close(c.agent, c.talk(c.agent), "No contesta").ok()
        assertEquals("EXHAUSTED", c.contact(campaign).text("status"))
    }

    @Test fun `a refusal is respected at once in every campaign`() {
        val c = Center()
        val ana = c.customer("Ana")
        val first = c.campaign("UNO", null, "priority" to 9)
        val second = c.campaign("DOS")
        c.load(first)
        c.load(second)
        c.agent.available()
        c.close(c.agent, c.talk(c.agent), "Pide que no le llamen").ok()
        val consent = c.admin.get("/api/v1/customers/$ana").ok()["consents"].toList().first { it.text("purpose") == "SALES" }
        assertEquals(false, consent["granted"].booleanValue())
        assertTrue(c.agent.sync()["work"].isNull)
        assertEquals("EXCLUDED", c.contact(second).text("status"))
        c.agent.post("$base/desk/calls", mapOf("campaignId" to second, "phone" to "0991234567", "customerId" to ana)).ok(409)
    }

    @Test fun `a promise to call back is kept by who made it, or by anyone if it is late`() {
        val c = Center(agents = 2)
        val other = c.people[1].first
        c.customer("Ana")
        val campaign = c.campaign()
        c.load(campaign)
        c.agent.available()
        val id = c.talk(c.agent)
        c.close(c.agent, id, "Volver a llamar").ok(400)
        c.close(c.agent, id, "Volver a llamar", "callbackAt" to local(-60)).ok(400)
        c.close(c.agent, id, "Volver a llamar", "callbackAt" to local(7200), "callbackMine" to true, "notes" to "Prefiere la tarde").ok()
        val promise = c.agent.get("$base/desk/promises").ok().toList().single()
        assertEquals("Prefiere la tarde", promise.text("note"))
        other.available()
        c.makeDue()
        assertTrue(other.sync()["work"].isNull)
        database(c.admin.organization) { it.createStatement().execute("UPDATE campaign_contact SET next_attempt_at = now() - interval '2 hours'") }
        assertEquals("Ana", other.sync()["work"].text("customerName"))
    }

    @Test fun `a skipped contact goes back without counting an attempt`() {
        val c = Center()
        c.customer("Ana")
        val campaign = c.campaign()
        c.load(campaign)
        c.agent.available()
        val id = c.agent.sync().work().text("id")
        assertEquals("AVAILABLE", c.agent.post("$base/desk/calls/$id/skip", mapOf("reason" to "Es familiar mío")).ok().text("state"))
        assertEquals(listOf("PENDING", "0"), c.contact(campaign).let { listOf(it.text("status"), it["attempts"].toString()) })
        assertTrue(c.agent.sync()["work"].isNull)
        database(c.admin.organization) { db ->
            assertContains(assertFailsWith<SQLException> { db.createStatement().execute("UPDATE interaction SET notes = 'x' WHERE id = '$id'") }.message.orEmpty(), "append-only")
        }
    }

    @Test fun `a call from the own phone is registered and identified`() {
        val c = Center()
        val ana = c.customer("Ana", consent = null)
        val campaign = c.campaign("ENT", null, "direction" to "INBOUND", "purpose" to "SERVICE")
        val id = c.agent.post("$base/desk/calls", mapOf("campaignId" to campaign, "phone" to "022345678")).ok().work().text("id")
        c.agent.post("$base/desk/calls/$id/end").ok()
        val at = local(3600)
        c.close(c.agent, id, "Volver a llamar", "callbackAt" to at).ok(409) // ¿a quién?
        c.agent.put("$base/desk/calls/$id/customer", mapOf("customerId" to ana)).ok()
        c.close(c.agent, id, "Volver a llamar", "callbackAt" to at).ok()
        assertEquals(ana, c.contact(campaign).text("customerId")) // el compromiso entra en la base
        assertEquals(0, c.admin.get("$base/live").ok()["queues"][0]["answered"].intValue()) // no esperó en cola
    }

    // ---- configuración ----
    @Test fun `a campaign is not activated until it can work, and keeps its versions`() {
        val c = Center()
        fun draft(code: String, vararg extra: Pair<String, Any?>) = c.admin.post("$base/campaigns", mapOf("code" to code, "plan" to c.plan(*extra))).ok(201).text("id")
        fun activate(id: String) = c.admin.post("$base/campaigns/$id/status", mapOf("status" to "ACTIVE", "version" to 1))
        activate(draft("PRE", "strategy" to "PREDICTIVE")).ok(409) // necesita telefonía
        activate(draft("SIN", "dispositionIds" to emptyList<String>())).ok(409)
        val empty = c.admin.post("$base/queues", mapOf("name" to "Vacía")).ok(201).text("id")
        activate(draft("COL", "queueId" to empty)).ok(409)
        c.admin.post("$base/campaigns", mapOf("code" to "MAL", "plan" to c.plan("dispositionIds" to listOf(c.dispositions["Precio"])))).ok(400) // subtipificación

        val id = draft("OK")
        activate(id).ok()
        c.admin.put("$base/campaigns/$id", mapOf("plan" to c.plan("direction" to "INBOUND"), "version" to 2)).ok(409)
        c.admin.put("$base/campaigns/$id", mapOf("plan" to c.plan("script" to "Nuevo guion"), "version" to 2)).ok()
        c.admin.put("$base/campaigns/$id", mapOf("plan" to c.plan(), "version" to 2)).ok(409)
        val versions = c.admin.get("$base/campaigns/$id/versions").ok().toList()
        assertEquals(listOf(3, 2, 1), versions.map { it["version"].intValue() })
        val restored = c.admin.put("$base/campaigns/$id", mapOf("plan" to versions.last()["plan"], "version" to 3)).ok()
        assertEquals("Buenos días", restored["plan"].text("script"))
        c.admin.post("$base/suggested").ok(409)
    }

    @Test fun `a disabled disposition stays in the reports`() {
        val c = Center()
        c.customer("Ana")
        c.load(c.campaign())
        c.agent.available()
        val id = c.talk(c.agent)
        c.close(c.agent, id, "Precio").ok()
        val used = c.admin.get("$base/dispositions").ok().toList().first { it.text("id") == c.dispositions["Precio"] }
        val plan = mapOf("parentId" to used["plan"].text("parentId"), "name" to "Precio", "result" to "REFUSED", "active" to false)
        c.admin.put("$base/dispositions/${used.text("id")}", mapOf("plan" to plan - "parentId", "version" to 1)).ok(400) // no cambia de lugar
        c.admin.put("$base/dispositions/${used.text("id")}", mapOf("plan" to plan, "version" to 1)).ok()

        c.admin.post("$base/interactions/$id/review", mapOf("score" to 90, "comment" to "Buen trato")).ok()
        c.admin.post("$base/interactions/$id/review", mapOf("score" to 10, "comment" to "Otra")).ok(409)
        val report = c.admin.get("$base/report?days=1").ok()
        val total = report["dispositions"].toList().single()
        assertEquals(listOf("Precio", "No le interesa", "false", "1"), listOf(total.text("name"), total.text("parentName"), total["active"].toString(), total["count"].toString()))
        assertEquals(1, report["campaigns"][0]["results"]["REFUSED"].intValue())
        assertEquals(90, report["agents"][0]["quality"].intValue())
        assertContains(report["states"].toList().map { it.text("state") }, "WRAP_UP")
        assertEquals(id, c.admin.get("$base/interactions?dispositionId=${c.dispositions["No le interesa"]}").ok().toList().single()["interaction"].text("id"))
    }

    // ---- supervisión y fronteras ----
    @Test fun `supervision can move, release and close what is stuck`() {
        val c = Center()
        val campaign = c.campaign("ENT", null, "direction" to "INBOUND", "purpose" to "SERVICE")
        fun incoming() = c.admin.post("$base/campaigns/$campaign/waiting", mapOf("phone" to "0991234567")).ok(201)["interaction"].text("id")
        val first = incoming()
        val other = c.admin.post("$base/queues", mapOf("name" to "Soporte")).ok(201).text("id")
        assertEquals("Soporte", c.admin.put("$base/interactions/$first/queue", mapOf("queueId" to other)).ok().text("queueName"))
        c.agent.available()
        assertTrue(c.agent.sync()["work"].isNull)
        c.admin.post("$base/interactions/$first/abandonment").ok()
        c.admin.post("$base/interactions/$first/abandonment").ok(409)

        incoming()
        val second = c.agent.sync().work().text("id")
        c.agent.post("$base/desk/calls/$second/start").ok()
        val memberId = c.people[0].second
        c.admin.post("$base/agents/$memberId/release", mapOf("reason" to "Se cortó la luz")).ok(204)
        assertEquals("OFFLINE", c.agent.sync().text("state"))
        assertContains(c.admin.get("$base/interactions/$second").ok()["view"]["interaction"].text("endReason"), "Se cortó la luz")
        assertContains(actions(c.admin), "contact_agent.released")
    }

    @Test fun `permissions and institutions limit who attends and who looks`() {
        val c = Center(agents = 2)
        val bank = c.admin.post("/api/v1/institutions", mapOf("code" to "BCO", "name" to "Banco", "kind" to "BANK")).ok(201).text("id")
        c.customer("Del banco", institutionId = bank)
        c.customer("Propio")
        val campaign = c.campaign("BCO", bank)
        assertEquals(1, c.load(campaign)["added"].intValue()) // solo los clientes de esa institución
        val (supervisor, _) = join(c.admin, role(c.admin, "Supervisión", "contact.supervise"))
        c.agent.available()
        assertTrue(c.agent.sync()["work"].isNull)
        assertEquals(0, c.agent.get("$base/desk/options").ok()["campaigns"].size())
        c.admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(c.people[0].second))).ok()
        val id = c.agent.sync().work().text("id")

        val seen = supervisor.get("$base/live").ok()["agents"].toList().single()
        assertEquals("RINGING", seen.text("state"))
        assertTrue(seen["customerName"].isNull)
        supervisor.get("$base/interactions/$id").ok(404)
        supervisor.get("$base/campaigns/$campaign/contacts").ok(404)
        assertEquals(0, supervisor.get("$base/interactions").ok().size())
        supervisor.post("$base/agents/${c.people[0].second}/release", mapOf("reason" to "x")).ok(403)

        c.people[1].first.post("$base/desk/calls/$id/start").ok(404) // la llamada de otra persona
        c.agent.get("$base/live").ok(403)
        c.agent.post("$base/queues", mapOf("name" to "X")).ok(403)
        supervisor.post("$base/desk/sync").ok(403)
        supervisor.post("$base/queues", mapOf("name" to "X")).ok(403)
        val outsider = join(c.admin, role(c.admin, "Lectura", "customers.read")).second
        c.admin.post("$base/queues", mapOf("name" to "X", "agentIds" to listOf(outsider))).ok(400)
    }

    @Test fun `one tenant cannot reach the contact center of another`() {
        val a = Center()
        a.customer("Ana")
        val campaign = a.campaign()
        a.load(campaign)
        a.agent.available()
        val id = a.agent.sync().work().text("id")
        val b = workspace()
        for (path in listOf("queues", "forms", "dispositions", "pauses", "campaigns", "interactions")) assertEquals(0, b.get("$base/$path").ok().size(), path)
        assertEquals(0, b.get("$base/live").ok()["agents"].size())
        b.get("$base/interactions/$id").ok(404)
        b.post("$base/campaigns/$campaign/status", mapOf("status" to "PAUSED", "version" to 2)).ok(404)
        b.get("$base/versions/QUEUE/${a.queue}").ok(404)
        b.post("$base/desk/calls/$id/start").ok(404)
        assertNull(b.post("$base/desk/sync").ok()["work"].takeUnless { it.isNull })
    }
}
