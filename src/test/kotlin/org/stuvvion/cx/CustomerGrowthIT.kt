package org.stuvvion.cx

import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import tools.jackson.databind.JsonNode

/** Fase 3: Customer 360, Growth y entrega de eventos. */
@Tag("integration")
class CustomerGrowthIT : HttpIT() {
    private fun customer(who: Person, name: String, vararg extra: Pair<String, Any?>): JsonNode =
        who.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + extra).ok(201)["customer"]

    private fun lead(who: Person, name: String, vararg extra: Pair<String, Any?>): JsonNode = who.post("/api/v1/leads", mapOf("source" to "WEB", "name" to name) + extra).ok(201)["lead"]
    private fun qualified(who: Person, lead: JsonNode): JsonNode = who.post("/api/v1/leads/${lead.text("id")}/status", mapOf("status" to "QUALIFIED", "version" to lead.version())).ok()["lead"]
    private fun institution(admin: Person, code: String) = admin.post("/api/v1/institutions", mapOf("code" to code, "name" to "Banco $code", "kind" to "BANK")).ok(201).text("id")
    private fun JsonNode.version() = this["version"].longValue()

    /** Los eventos se entregan en segundo plano: espera hasta que el historial contenga [type]. */
    private fun timelineWith(who: Person, id: String, type: String): List<JsonNode> {
        repeat(100) {
            val entries = who.get("/api/v1/customers/$id/timeline").ok().toList()
            if (entries.any { it.text("type") == type }) return entries
            Thread.sleep(100)
        }
        error("El historial no recibió $type")
    }

    private fun <T> database(tenant: UUID, action: (java.sql.Connection) -> T): T = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
        action(c)
    }

    // ---- recorrido completo ----
    @Test fun `a lead can be followed from its campaign to the sale`() {
        val admin = workspace()
        assertEquals(4, admin.post("/api/v1/pipeline-stages/suggested").ok(201).size())
        admin.post("/api/v1/pipeline-stages/suggested").ok(409)
        val draft = admin.post("/api/v1/campaigns", mapOf("code" to "nav-26", "name" to "Navidad", "channel" to "SOCIAL", "budget" to "500.00")).ok(201)
        val campaign = draft.text("id")
        val data = mapOf("source" to "CAMPAIGN", "campaignId" to campaign, "name" to "Rosa Paz", "email" to "Rosa@correo.ec", "phone" to "0991112233", "consentChannels" to listOf("EMAIL"))
        admin.post("/api/v1/leads", data).ok(409) // campaña en borrador
        admin.post("/api/v1/campaigns/$campaign/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
        val created = admin.post("/api/v1/leads", data).ok(201)
        assertEquals("Navidad", created.text("campaignName"))
        assertEquals(40, created["lead"]["score"].intValue()) // correo 15 + teléfono 15 + campaña 10
        val id = created["lead"].text("id")

        admin.post("/api/v1/leads/$id/conversion", mapOf("version" to 1)).ok(409) // sin calificar
        val lead = qualified(admin, created["lead"])
        assertEquals(70, lead["score"].intValue()) // calificado 20 y contactado 10
        val converted = admin.post("/api/v1/leads/$id/conversion", mapOf("opportunityName" to "Tarjeta oro", "amount" to "1200.5", "version" to lead.version())).ok()["lead"]
        assertEquals("CONVERTED", converted.text("status"))
        val customer = converted.text("customerId")
        val profile = admin.get("/api/v1/customers/$customer").ok()
        assertEquals(listOf("+593991112233", "rosa@correo.ec"), profile["contacts"].toList().map { it.text("value") }.sorted())
        val consent = profile["consents"].toList().single()
        assertEquals(listOf("EMAIL", "MARKETING"), listOf(consent.text("channel"), consent.text("purpose")))

        val opportunity = admin.get("/api/v1/opportunities?customerId=$customer").ok().toList().single()
        assertEquals("Rosa Paz", opportunity.text("customerName"))
        assertEquals("1200.50", opportunity["opportunity"].text("amount"))
        val won = "/api/v1/opportunities/${opportunity["opportunity"].text("id")}/win"
        admin.post(won, mapOf("product" to "Tarjeta oro", "amount" to "1200.50", "externalReference" to "000123", "version" to 1)).ok()
        admin.post(won, mapOf("product" to "Tarjeta oro", "amount" to "1200.50", "version" to 2)).ok(409)
        val sale = admin.get("/api/v1/sales?customerId=$customer").ok().toList().single()
        assertEquals("000123", sale["sale"].text("externalReference"))

        val timeline = timelineWith(admin, customer, "SaleRegistered")
        assertEquals(1, timeline.count { it.text("type") == "SaleRegistered" })
        assertContains(timelineWith(admin, customer, "LeadConverted").first { it.text("type") == "LeadConverted" }.text("text"), "Navidad")
        val history = admin.get("/api/v1/leads/$id/history").ok().toList().map { it.text("text") }
        assertEquals(listOf("Entró por la campaña «Navidad»", "Se calificó", "Se convirtió en cliente"), history)

        val results = admin.get("/api/v1/campaigns").ok().toList().single()["results"]
        assertEquals(listOf(1, 1, 1), listOf("leads", "converted", "sales").map { results[it].intValue() })
        assertEquals("1200.50", results.text("revenue"))
        val summary = admin.get("/api/v1/growth/summary?days=30").ok()
        assertEquals(100, summary["conversionRate"].intValue())
        assertEquals("1200.50", summary.text("revenue"))

        // Una venta anulada deja de contar, pero no desaparece.
        admin.post("/api/v1/sales/${sale["sale"].text("id")}/cancellation", mapOf("reason" to "Desistió", "version" to 1)).ok()
        assertEquals("0.00", admin.get("/api/v1/growth/summary").ok().text("revenue"))
        assertEquals("CANCELLED", admin.get("/api/v1/sales").ok().toList().single()["sale"].text("status"))
        for (action in listOf("lead.converted", "opportunity.won", "sale.registered", "sale.cancelled")) assertContains(actions(admin), action)
    }

    // ---- identidad del cliente ----
    @Test fun `possible duplicates wait for a person and merging keeps everything`() {
        val admin = workspace()
        val first = customer(admin, "Ana Vera", "documentType" to "CEDULA", "documentNumber" to "1710034065", "phone" to "0991234567")
        admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Otra", "documentType" to "CEDULA", "documentNumber" to "1710034065")).ok(409)
        val second = customer(admin, "Ana V.", "phone" to "+593 99 123 4567", "email" to "ana@correo.ec")
        val (a, b) = first.text("id") to second.text("id")
        admin.post("/api/v1/customers/$b/interactions", mapOf("type" to "CALL", "text" to "Pidió información")).ok(204)
        admin.post("/api/v1/customers/$b/consents", mapOf("channel" to "VOICE", "purpose" to "SALES", "granted" to true, "evidence" to "Llamada grabada")).ok()
        assertEquals(2, admin.get("/api/v1/customers").ok().size()) // no se unieron solas

        val match = admin.get("/api/v1/customer-matches").ok().toList().single()
        assertEquals(listOf("teléfono"), match.texts("reasons"))
        val merged = admin.post("/api/v1/customer-matches/${match.text("id")}/merge", mapOf("survivorId" to a)).ok()
        assertEquals(a, merged["customer"].text("id"))
        assertEquals(2, merged["contacts"].size()) // teléfono compartido una vez, más el correo
        assertEquals(1, merged["consents"].size())
        assertEquals(a, admin.get("/api/v1/customers/$b").ok()["customer"].text("id")) // el identificador viejo sigue sirviendo
        assertEquals(1, admin.get("/api/v1/customers").ok().size())
        assertContains(admin.get("/api/v1/customers/$a/timeline").ok().toList().map { it.text("type") }, "CALL")
        assertEquals(a, admin.get("/api/v1/customers?search=ana@correo").ok().toList().single().text("id"))
        admin.post("/api/v1/customer-matches/${match.text("id")}/merge", mapOf("survivorId" to a)).ok(409)

        // El RUC de una persona natural contiene su cédula. Lo descartado no vuelve a proponerse.
        val third = customer(admin, "Ana Vera Negocio", "documentType" to "RUC", "documentNumber" to "1710034065001")
        val other = admin.get("/api/v1/customer-matches").ok().toList().single()
        assertEquals(listOf("documento"), other.texts("reasons"))
        admin.post("/api/v1/customer-matches/${other.text("id")}/dismissal", mapOf("note" to "Se atiende aparte")).ok(204)
        admin.post("/api/v1/customers/${third.text("id")}/contacts", mapOf("type" to "PHONE", "value" to "0991234567")).ok()
        assertEquals(0, admin.get("/api/v1/customer-matches").ok().size())
    }

    @Test fun `two people with different documents are never merged`() {
        val admin = workspace()
        val a = customer(admin, "Madre", "documentType" to "CEDULA", "documentNumber" to "1710034065", "phone" to "0991234567")
        customer(admin, "Hija", "documentType" to "CEDULA", "documentNumber" to "0102030400", "phone" to "0991234567")
        val match = admin.get("/api/v1/customer-matches").ok().toList().single().text("id")
        admin.post("/api/v1/customer-matches/$match/merge", mapOf("survivorId" to a.text("id"))).ok(409)
        assertEquals(2, admin.get("/api/v1/customers").ok().size())
    }

    @Test fun `other pending pairs follow the customer that survives`() {
        val admin = workspace()
        val a = customer(admin, "A", "email" to "a@correo.ec").text("id")
        val b = customer(admin, "B", "email" to "a@correo.ec", "phone" to "0991234567").text("id")
        val c = customer(admin, "C", "phone" to "0991234567").text("id")
        fun pairs() = admin.get("/api/v1/customer-matches").ok().toList().associate { m -> setOf(m["a"]["customer"].text("id"), m["b"]["customer"].text("id")) to m.text("id") }
        assertEquals(setOf(setOf(a, b), setOf(b, c)), pairs().keys)
        admin.post("/api/v1/customer-matches/${pairs().getValue(setOf(a, b))}/merge", mapOf("survivorId" to a)).ok()
        assertEquals(setOf(setOf(a, c)), pairs().keys)
        admin.post("/api/v1/customer-matches/${pairs().getValue(setOf(a, c))}/merge", mapOf("survivorId" to c)).ok()
        assertEquals(c, admin.get("/api/v1/customers/$b").ok()["customer"].text("id"))
    }

    @Test fun `converting a lead never links it to a similar customer without asking`() {
        val admin = workspace()
        val existing = customer(admin, "Luis", "email" to "luis@correo.ec").text("id")
        val lead = qualified(admin, lead(admin, "Luis M.", "email" to "luis@correo.ec"))
        val path = "/api/v1/leads/${lead.text("id")}"
        assertEquals(existing, admin.get("$path/similar-customers").ok().toList().single().text("id"))
        admin.post("$path/conversion", mapOf("version" to lead.version())).ok(409)
        assertEquals(existing, admin.post("$path/conversion", mapOf("customerId" to existing, "version" to lead.version())).ok()["lead"].text("customerId"))
        assertEquals(1, admin.get("/api/v1/customers").ok().size())
    }

    // ---- autorización y fronteras ----
    @Test fun `data of an institution is only for the people authorized in it`() {
        val admin = workspace()
        val bank = institution(admin, "BCO-A")
        val other = institution(admin, "BCO-B")
        val roleId = role(admin, "Asesor", "customers.read", "customers.manage", "customers.merge", "growth.read", "leads.manage", "sales.manage", "campaigns.manage")
        val (agent, agentId) = join(admin, roleId)
        val mine = customer(admin, "Propio", "phone" to "0991234567").text("id")
        val hidden = customer(admin, "Del banco", "phone" to "0991234567", "institutionId" to bank).text("id")
        assertEquals(0, admin.get("/api/v1/customer-matches").ok().size()) // no se cruzan datos entre instituciones
        val hiddenLead = lead(admin, "Lead banco", "phone" to "0991234567", "institutionId" to bank).text("id")

        assertEquals(listOf(mine), agent.get("/api/v1/customers").ok().toList().map { it.text("id") })
        agent.get("/api/v1/customers/$hidden").ok(404)
        agent.get("/api/v1/customers/$hidden/timeline").ok(404)
        agent.post("/api/v1/customers/$hidden/interactions", mapOf("type" to "NOTE", "text" to "x")).ok(404)
        agent.get("/api/v1/leads/$hiddenLead/history").ok(404)
        agent.post("/api/v1/activities", mapOf("customerId" to hidden, "type" to "CALL", "subject" to "x")).ok(400)
        agent.post("/api/v1/sales", mapOf("customerId" to hidden, "product" to "x", "amount" to "1")).ok(400)
        agent.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "X", "institutionId" to bank)).ok(400)
        assertEquals(0, agent.get("/api/v1/leads").ok().size())
        assertEquals(0, agent.get("/api/v1/institutions/usable").ok().size())
        admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Y", "phone" to "0991234567", "institutionId" to bank, "ownerId" to agentId)).ok(400)

        admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(agentId))).ok()
        assertEquals(2, agent.get("/api/v1/customers").ok().size())
        assertEquals(1, agent.get("/api/v1/leads").ok().size())
        assertEquals(listOf(bank), agent.get("/api/v1/institutions/usable").ok().toList().map { it.text("id") })
        agent.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "X", "institutionId" to other)).ok(400)
    }

    @Test fun `nobody opens an institution they cannot see`() {
        val admin = workspace()
        val bank = institution(admin, "BCO-A")
        val (manager, managerId) = join(admin, role(admin, "Organización", "organization.read", "organization.manage"))
        manager.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(managerId))).ok(403)
        val own = institution(manager, "BCO-M")
        assertEquals(listOf(managerId), manager.get("/api/v1/institutions").ok().toList().first { it.text("id") == own }.texts("memberIds"))
    }

    @Test fun `permissions apply and documents are masked`() {
        val admin = workspace()
        val id = customer(admin, "Ana", "documentType" to "CEDULA", "documentNumber" to "1710034065").text("id")
        admin.post("/api/v1/customers/$id/products", mapOf("kind" to "ACCOUNT", "name" to "Ahorros", "reference" to "0022334455", "openedOn" to "2020-01-31")).ok()
        val (reader, _) = join(admin, role(admin, "Lectura", "customers.read"))
        val seen = reader.get("/api/v1/customers/$id").ok()
        assertEquals("••••••4065", seen["customer"].text("documentNumber"))
        assertEquals("••••••4455", seen["products"][0].text("reference"))
        assertEquals("0022334455", admin.get("/api/v1/customers/$id").ok()["products"][0].text("reference"))
        reader.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "X")).ok(403)
        reader.get("/api/v1/customer-matches").ok(403)
        reader.get("/api/v1/leads").ok(403)
        reader.get("/api/v1/growth/summary").ok(403)
        reader.get("/api/v1/failed-events").ok(403)
        assertTrue("1710034065" !in admin.get("/api/v1/audit-events?limit=200").ok().toString())

        // Quien ve el documento enmascarado puede editar el nombre sin perderlo.
        val (editor, _) = join(admin, role(admin, "Edición", "customers.read", "customers.manage"))
        editor.put("/api/v1/customers/$id", mapOf("name" to "Ana Vera", "version" to 1)).ok()
        assertEquals("1710034065", admin.get("/api/v1/customers/$id").ok()["customer"].text("documentNumber"))
        editor.put("/api/v1/customers/$id", mapOf("name" to "Otra", "version" to 1)).ok(409)
    }

    @Test fun `one tenant cannot reach the customers or sales of another`() {
        val a = workspace()
        val b = workspace()
        a.post("/api/v1/pipeline-stages/suggested").ok(201)
        val customer = customer(a, "Ana", "email" to "ana@correo.ec").text("id")
        val opportunity = a.post("/api/v1/opportunities", mapOf("customerId" to customer, "name" to "Crédito", "amount" to "10")).ok(201)["opportunity"].text("id")
        val lead = lead(a, "Leo", "email" to "leo@correo.ec").text("id")
        for (path in listOf("customers", "leads", "opportunities", "sales", "campaigns", "activities", "segments", "pipeline-stages")) assertEquals(0, b.get("/api/v1/$path").ok().size(), path)
        b.get("/api/v1/customers/$customer").ok(404)
        b.get("/api/v1/leads/$lead/history").ok(404)
        b.post("/api/v1/opportunities/$opportunity/loss", mapOf("reason" to "x", "version" to 1)).ok(404)
        b.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "x", "amount" to "1")).ok(400)
        customer(b, "Ana", "email" to "ana@correo.ec")
        assertEquals(0, b.get("/api/v1/customer-matches").ok().size())
    }

    // ---- consentimientos y segmentos ----
    @Test fun `a segment follows the latest consent`() {
        val admin = workspace()
        val id = customer(admin, "Ana").text("id")
        customer(admin, "Sin consentimiento")
        fun consent(granted: Boolean) = admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "WHATSAPP", "purpose" to "MARKETING", "granted" to granted, "evidence" to "Formulario firmado")).ok()
        val segment = admin.post("/api/v1/segments", mapOf("name" to "WhatsApp", "criteria" to mapOf("consentChannel" to "WHATSAPP", "consentPurpose" to "MARKETING"))).ok(201)
        assertEquals(0, segment["customers"].intValue())
        consent(true)
        assertEquals(1, admin.get("/api/v1/segments").ok()[0]["customers"].intValue())
        assertEquals(id, admin.get("/api/v1/customers?consentChannel=WHATSAPP&consentPurpose=MARKETING").ok().toList().single().text("id"))
        consent(false)
        assertEquals(0, admin.get("/api/v1/segments").ok()[0]["customers"].intValue())
        admin.post("/api/v1/segments", mapOf("name" to "Mal", "criteria" to mapOf("consentChannel" to "SMS"))).ok(400)
        admin.delete("/api/v1/segments/${segment.text("id")}").ok(204)
        database(admin.organization) { c ->
            assertEquals(2, c.createStatement().executeQuery("SELECT count(*) FROM consent_event").use { it.next(); it.getInt(1) }) // queda la evidencia de ambos
            assertContains(assertFailsWith<SQLException> { c.createStatement().execute("DELETE FROM consent_event") }.message.orEmpty(), "permission denied")
        }
    }

    // ---- embudo y agenda ----
    @Test fun `a stage in use cannot be closed and a move leaves its trace`() {
        val admin = workspace()
        val id = customer(admin, "Ana").text("id")
        admin.post("/api/v1/opportunities", mapOf("customerId" to id, "name" to "Crédito", "amount" to "10")).ok(409) // sin etapas
        val stages = admin.post("/api/v1/pipeline-stages/suggested").ok(201).toList()
        val opportunity = admin.post("/api/v1/opportunities", mapOf("customerId" to id, "name" to "Crédito", "amount" to "1000")).ok(201)["opportunity"]
        fun stage(s: JsonNode, active: Boolean) = admin.put("/api/v1/pipeline-stages/${s.text("id")}", mapOf("name" to s.text("name"), "position" to s["position"].intValue(), "probability" to s["probability"].intValue(), "active" to active, "version" to 1))
        stage(stages[0], false).ok(409)
        val path = "/api/v1/opportunities/${opportunity.text("id")}"
        val move = mapOf("name" to "Crédito", "amount" to "1000", "stageId" to stages[1].text("id"), "version" to 1)
        admin.put(path, move).ok()
        admin.put(path, move).ok(409) // versión vieja
        stage(stages[0], false).ok()
        assertContains(admin.get("$path/history").ok().toList().last().text("text"), "«Contacto inicial» a «Propuesta»")
        val proposal = admin.get("/api/v1/growth/summary").ok()["pipeline"].toList().first { it.text("name") == "Propuesta" }
        assertEquals("400.00", proposal.text("weighted"))
        admin.post("$path/loss", mapOf("reason" to "Eligió otro banco", "version" to 2)).ok()
        assertContains(timelineWith(admin, id, "OpportunityLost").first { it.text("type") == "OpportunityLost" }.text("text"), "Eligió otro banco")
    }

    @Test fun `activities belong to one subject and are completed once`() {
        val admin = workspace()
        val id = customer(admin, "Ana").text("id")
        admin.post("/api/v1/activities", mapOf("type" to "CALL", "subject" to "Llamar")).ok(400)
        val activity = admin.post("/api/v1/activities", mapOf("customerId" to id, "type" to "CALL", "subject" to "Llamar", "dueOn" to "2020-01-01")).ok(201)["activity"].text("id")
        admin.post("/api/v1/activities", mapOf("customerId" to id, "type" to "TASK", "subject" to "Sin fecha")).ok(201)
        assertEquals("Llamar", admin.get("/api/v1/activities?mine=true&open=true").ok()[0]["activity"].text("subject"))
        assertEquals("Sin fecha", admin.get("/api/v1/activities?after=$activity").ok().toList().single()["activity"].text("subject"))
        assertEquals(1, admin.get("/api/v1/growth/summary").ok()["overdueActivities"].intValue())
        val results = List(2) { { admin.post("/api/v1/activities/$activity/completion", mapOf("outcome" to "Aceptó")).status } }.parallelStream().map { it() }.toList()
        assertEquals(listOf(200, 409), results.sorted())
        timelineWith(admin, id, "ActivityCompleted")
    }

    @Test fun `the same bank reference cannot be sold twice`() {
        val admin = workspace()
        val id = customer(admin, "Ana").text("id")
        val sale = mapOf("customerId" to id, "product" to "Seguro", "amount" to "20.00", "externalReference" to "OP-1")
        val results = List(2) { { admin.post("/api/v1/sales", sale).status } }.parallelStream().map { it() }.toList()
        assertEquals(listOf(201, 409), results.sorted())
        admin.post("/api/v1/sales", sale + mapOf("amount" to "20.005", "externalReference" to "OP-2")).ok(400)
    }

    @Test fun `lead scoring follows the configuration`() {
        val admin = workspace()
        val path = "/api/v1/settings/growth.leadScoring"
        admin.put(path, mapOf("value" to listOf("inventado=5"), "expectedVersion" to 0)).ok(400)
        admin.put(path, mapOf("value" to listOf("correo = 70"), "expectedVersion" to 0)).ok()
        assertEquals(70, lead(admin, "Leo", "email" to "leo@correo.ec", "phone" to "0991234567")["score"].intValue())
    }

    // ---- eventos ----
    @Test fun `an event that keeps failing is kept until someone retries it`() {
        val admin = workspace()
        val event = UUID.randomUUID()
        database(admin.organization) { c ->
            c.createStatement().execute(
                """INSERT INTO outbox_event (id, tenant_id, type, schema_version, entity_id, payload, actor_email, correlation_id, occurred_at, status, attempts, next_attempt_at)
                   VALUES ('$event', '${admin.organization}', 'SaleRegistered', 1, gen_random_uuid(), '{"customerId":"${UUID.randomUUID()}"}', 'x@y.ec', 'prueba-1', now(), 'PENDING', 7, now())""",
            )
        }
        fun failed() = admin.get("/api/v1/failed-events").ok().toList()
        fun waitForFailure() { repeat(100) { if (failed().isNotEmpty()) return; Thread.sleep(100) }; error("El evento no quedó como fallido") }
        waitForFailure()
        assertEquals(8, failed().single()["attempts"].intValue())
        admin.post("/api/v1/failed-events/$event/retry").ok(204)
        assertEquals(0, failed().size)
        admin.post("/api/v1/failed-events/$event/retry").ok(404)
        assertContains(actions(admin), "event.retried")
        // Un evento fallido no detiene a los siguientes, y su contenido no se puede alterar.
        val id = customer(admin, "Ana").text("id")
        admin.post("/api/v1/sales", mapOf("customerId" to id, "product" to "Seguro", "amount" to "20")).ok(201)
        timelineWith(admin, id, "SaleRegistered")
        database(admin.organization) { c -> assertContains(assertFailsWith<SQLException> { c.createStatement().execute("UPDATE outbox_event SET payload = '{}'") }.message.orEmpty(), "permission denied") }
    }
}
