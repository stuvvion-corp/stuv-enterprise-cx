package org.stuvvion.cx

import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.util.LinkedMultiValueMap
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import tools.jackson.databind.JsonNode

/** Fase 3, segunda entrega: páginas públicas, leads repetidos, automatización y separación de fichas. */
@Tag("integration")
class AcquisitionIT : HttpIT() {
    private val content = mapOf(
        "title" to "Crédito de Navidad", "body" to "Pide tu crédito.\n\nRespuesta en un día.", "button" to "Quiero saber más", "thanks" to "Te llamaremos pronto.", "indexable" to true,
        "askCompany" to false, "askInterest" to true, "consentChannels" to listOf("EMAIL", "VOICE"), "policyUrl" to "https://andino.ec/privacidad",
    )

    private class Html(val status: Int, val text: String, val policy: String?)

    private fun visit(slug: String, query: String = "", ip: String = UUID.randomUUID().toString()): Html =
        http.get().uri("/p/$slug$query").header("X-Real-IP", ip).exchange().expectBody(String::class.java).returnResult().let { Html(it.status.value(), it.responseBody.orEmpty(), it.responseHeaders.getFirst("Content-Security-Policy")) }

    private fun send(slug: String, vararg fields: Pair<String, String>, ip: String = UUID.randomUUID().toString()): Html {
        val form = LinkedMultiValueMap<String, String>().apply { fields.forEach { (k, v) -> add(k, v) } }
        return http.post().uri("/p/$slug").header("X-Real-IP", ip).contentType(MediaType.APPLICATION_FORM_URLENCODED).bodyValue(form).exchange()
            .expectBody(String::class.java).returnResult().let { Html(it.status.value(), it.responseBody.orEmpty(), null) }
    }

    private fun page(who: Person, vararg extra: Pair<String, Any?>, change: Map<String, Any?> = emptyMap()) = who.post("/api/v1/landing-pages", mapOf("content" to content + change) + extra).ok(201)
    private fun status(who: Person, page: JsonNode, status: String, version: Int = 1) = who.post("/api/v1/landing-pages/${page.text("id")}/status", mapOf("status" to status, "version" to version))
    private fun published(who: Person, vararg extra: Pair<String, Any?>, change: Map<String, Any?> = emptyMap()): String = status(who, page(who, *extra, change = change), "PUBLISHED").ok().text("slug")
    private fun campaign(who: Person, code: String, vararg extra: Pair<String, Any?>): String {
        val id = who.post("/api/v1/campaigns", mapOf("code" to code, "name" to code, "channel" to "SOCIAL") + extra).ok(201).text("id")
        who.post("/api/v1/campaigns/$id/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
        return id
    }
    private fun lead(who: Person, name: String, vararg extra: Pair<String, Any?>): JsonNode = who.post("/api/v1/leads", mapOf("source" to "WEB", "name" to name) + extra).ok(201)["lead"]
    private fun leads(who: Person) = who.get("/api/v1/leads").ok().toList()
    private fun history(who: Person, id: String) = who.get("/api/v1/leads/$id/history").ok().toList().map { it.text("text") }
    private fun JsonNode.version() = this["version"].longValue()
    private fun institution(admin: Person, code: String) = admin.post("/api/v1/institutions", mapOf("code" to code, "name" to "Banco $code", "kind" to "BANK")).ok(201).text("id")

    /** Las reglas se aplican en segundo plano. */
    private fun <T> eventually(what: String, check: () -> T?): T {
        repeat(100) { check()?.let { return it }; Thread.sleep(100) }
        error("No ocurrió: $what")
    }

    // ---- páginas ----
    @Test fun `a visit starts the workflows that decide on where the lead came from`() {
        val admin = workspace()
        fun flow(name: String, source: String): String {
            val note = mapOf("key" to "n", "kind" to "NOTE", "title" to "Nota", "text" to "Llegó")
            val plan = mapOf("trigger" to "LeadCreated", "condition" to mapOf("match" to "ALL", "checks" to listOf(mapOf("fact" to "source", "op" to "EQUALS", "value" to source))), "steps" to listOf(note))
            val id = admin.post("/api/v1/workflows", mapOf("name" to name, "plan" to plan)).ok(201).text("id")
            admin.post("/api/v1/workflows/$id/publication", mapOf("note" to "Primera versión", "version" to 1)).ok()
            return id
        }
        fun runs(flow: String) = admin.get("/api/v1/workflow-runs?workflowId=$flow").ok().toList()
        val calls = flow("Llamadas", "CALL")
        val web = flow("Web", "WEB")
        assertEquals(200, send(published(admin), "id" to UUID.randomUUID().toString(), "name" to "Rosa Paz", "phone" to "0991234567", "policy" to "on").status)
        eventually("el flujo de la web") { runs(web).singleOrNull() }
        assertEquals(0, runs(calls).size)
    }

    @Test fun `a visit to a published page becomes a lead with its origin and its consent`() {
        val admin = workspace()
        val campaign = campaign(admin, "NAV")
        val page = page(admin, "campaignId" to campaign)
        val slug = page.text("slug")
        assertTrue(Regex("credito-de-navidad-[a-z0-9]{6}").matches(slug), slug)
        assertEquals(404, visit(slug).status) // borrador
        status(admin, page, "PUBLISHED").ok()

        val shown = visit(slug, "?utm_source=facebook&utm_campaign=%22%3E%3Cscript%3E")
        assertEquals(200, shown.status)
        assertContains(shown.text, "Crédito de Navidad")
        assertFalse("<script" in shown.text)
        assertContains(shown.policy.orEmpty(), "default-src 'none'")
        assertFalse("checked" in shown.text) // nada viene aceptado de antemano

        val id = UUID.randomUUID().toString()
        val data = arrayOf("id" to id, "name" to "Rosa Paz", "email" to "Rosa@correo.ec", "consent" to "EMAIL", "utm_source" to "facebook")
        assertEquals(400, send(slug, *data).status) // sin aceptar la política
        val sent = send(slug, *data, "policy" to "on")
        assertEquals(200, sent.status)
        assertContains(sent.text, "Te llamaremos pronto.")
        assertEquals(200, send(slug, *data, "policy" to "on").status) // el mismo envío, dos veces

        val view = leads(admin).single()
        val lead = view["lead"]
        assertEquals(listOf(id, "CAMPAIGN", campaign, "rosa@correo.ec"), listOf("id", "source", "campaignId", "email").map { lead.text(it) })
        assertEquals("facebook", lead["origin"].text("utmSource"))
        assertEquals("Crédito de Navidad", view.text("pageTitle"))
        assertEquals(listOf("Entró por la página «Crédito de Navidad»"), history(admin, id))

        val qualified = admin.post("/api/v1/leads/$id/status", mapOf("status" to "QUALIFIED", "version" to lead.version())).ok()["lead"]
        val customer = admin.post("/api/v1/leads/$id/conversion", mapOf("version" to qualified.version())).ok()["lead"].text("customerId")
        assertContains(admin.get("/api/v1/customers/$customer").ok()["consents"].toList().single().text("evidence"), "/p/$slug")
        val listed = admin.get("/api/v1/landing-pages").ok().toList().single()
        assertTrue(listed.text("url").endsWith("/p/$slug"))
        assertEquals(listOf(1, 1), listOf("leads", "converted").map { listed["results"][it].intValue() })
        assertTrue(listed["results"]["visits"].intValue() >= 1)

        // Con la campaña en pausa, la página deja de recibir datos.
        admin.post("/api/v1/campaigns/$campaign/status", mapOf("status" to "PAUSED", "version" to 2)).ok()
        assertEquals(404, visit(slug).status)
        assertEquals(404, send(slug, "name" to "X", "phone" to "0991234567", "policy" to "on").status)
    }

    @Test fun `what a visitor writes is escaped and what the page did not ask is ignored`() {
        val admin = workspace()
        val slug = published(admin, change = mapOf("title" to "Oferta <b>", "consentChannels" to listOf("EMAIL"), "askInterest" to false))
        val rejected = send(slug, "name" to "\"><script>alert(1)</script>", "phone" to "123", "policy" to "on")
        assertEquals(400, rejected.status)
        assertFalse("<script" in rejected.text || "<b>" in rejected.text)
        assertEquals(200, send(slug, "name" to "Leo", "phone" to "0991234567", "consent" to "SMS", "interest" to "x", "company" to "y", "policy" to "on").status)
        val lead = leads(admin).single()["lead"]
        assertEquals(0, lead["consentChannels"].size())
        assertTrue(lead["interest"].isNull && lead["company"].isNull)
    }

    @Test fun `robots leave no lead and one visitor cannot flood a page`() {
        val admin = workspace()
        val slug = published(admin)
        assertEquals(200, send(slug, "name" to "Bot", "phone" to "0991234567", "policy" to "on", "website" to "http://spam").status)
        assertEquals(0, leads(admin).size)
        val answers = List(21) { send(slug, "name" to "Leo", "policy" to "on", ip = "203.0.113.7").status }
        assertEquals(429, answers.last())
        assertEquals(400, answers[19])
        assertEquals(400, send(slug, "name" to "Otra", "policy" to "on").status) // a los demás no les afecta
    }

    @Test fun `pages follow permissions, institutions and tenants`() {
        val admin = workspace()
        val bank = institution(admin, "BCO-P")
        val (agent, _) = join(admin, role(admin, "Marketing", "growth.read", "campaigns.manage"))
        val hidden = page(admin, "institutionId" to bank)
        assertEquals(0, agent.get("/api/v1/landing-pages").ok().size())
        status(agent, hidden, "PUBLISHED").ok(404)
        val (reader, _) = join(admin, role(admin, "Lectura", "growth.read"))
        reader.post("/api/v1/landing-pages", mapOf("content" to content)).ok(403)
        val other = workspace()
        status(other, hidden, "PUBLISHED").ok(404)
        assertContains(visit(status(admin, hidden, "PUBLISHED").ok().text("slug")).text, "Banco BCO-P") // quién recibe los datos
        for (bad in listOf("policyUrl" to "javascript:alert(1)", "policyUrl" to "http://andino.ec", "title" to " ")) admin.post("/api/v1/landing-pages", mapOf("content" to content + bad)).ok(400)
        status(admin, hidden, "ARCHIVED", 2).ok()
        status(admin, hidden, "PUBLISHED", 3).ok(409)
        assertEquals(404, visit(hidden.text("slug")).status)
        assertEquals(401, call(null, org.springframework.http.HttpMethod.GET, "/api/v1/landing-pages").status)
    }

    // ---- leads repetidos ----
    @Test fun `a repeated lead is discarded by a person and its campaign still counts as help`() {
        val admin = workspace()
        val first = campaign(admin, "UNO")
        val second = campaign(admin, "DOS")
        val original = lead(admin, "Rosa", "source" to "CAMPAIGN", "campaignId" to first, "phone" to "0991112233")
        val again = lead(admin, "Rosa P.", "source" to "CAMPAIGN", "campaignId" to second, "phone" to "+593991112233")
        assertEquals(listOf(1, 1), leads(admin).map { it["similar"].intValue() }) // se avisa, no se decide
        val id = original.text("id")
        assertEquals(id, admin.get("/api/v1/leads/${again.text("id")}/similar-leads").ok().toList().single()["lead"].text("id"))
        fun repeat(of: String) = admin.post("/api/v1/leads/${again.text("id")}/duplicate", mapOf("originalId" to of, "version" to 1))
        repeat(again.text("id")).ok(400)
        val marked = repeat(id).ok()["lead"]
        assertEquals(listOf("DISCARDED", id), listOf(marked.text("status"), marked.text("duplicateOf")))
        assertContains(history(admin, id), "Volvió a entrar por la campaña «DOS»")

        val qualified = admin.post("/api/v1/leads/$id/status", mapOf("status" to "QUALIFIED", "version" to 1)).ok()["lead"]
        admin.post("/api/v1/leads/$id/conversion", mapOf("version" to qualified.version())).ok()
        val results = admin.get("/api/v1/campaigns").ok().toList().associate { it["campaign"].text("code") to it["results"] }
        assertEquals(listOf(1, 0), listOf("converted", "assisted").map { results.getValue("UNO")[it].intValue() })
        assertEquals(listOf(0, 1), listOf("converted", "assisted").map { results.getValue("DOS")[it].intValue() })

        val reopened = admin.post("/api/v1/leads/${again.text("id")}/status", mapOf("status" to "NEW", "version" to 2)).ok()["lead"]
        assertTrue(reopened["duplicateOf"].isNull)
    }

    // ---- automatización ----
    @Test fun `rules assign leads in turns and plan the follow up`() {
        val admin = workspace()
        val roleId = role(admin, "Ventas", "growth.read", "leads.manage", "sales.manage")
        val (_, a) = join(admin, roleId, "ana")
        val (_, b) = join(admin, roleId, "beto")
        val plan = mapOf(
            "name" to "Reparto", "trigger" to "LEAD_CREATED", "minScore" to 15, "assignees" to listOf(a, b), "assignOwner" to true, "active" to true,
            "task" to mapOf("type" to "CALL", "subject" to "Primera llamada", "days" to 1),
        )
        val rule = admin.post("/api/v1/automation-rules", mapOf("plan" to plan)).ok(201)
        val created = List(3) { lead(admin, "Lead $it", "email" to "lead$it@correo.ec").text("id") }
        fun owner(id: String) = eventually("asignar $id") { leads(admin).first { it["lead"].text("id") == id }["lead"]["ownerId"].takeIf { !it.isNull }?.stringValue() }
        val owners = created.map { owner(it) }
        assertEquals(listOf(1, 2), owners.groupingBy { it }.eachCount().values.sorted()) // se turnan
        val activity = admin.get("/api/v1/activities?leadId=${created[0]}").ok().toList().single()["activity"]
        assertEquals(listOf("Primera llamada", owners[0]), listOf(activity.text("subject"), activity.text("ownerId")))
        assertContains(history(admin, created[0]).joinToString(), "Se asignó a")

        // Quien ya es responsable se mantiene, y una persona suspendida pierde el turno.
        val mine = lead(admin, "Con dueña", "email" to "x@correo.ec", "ownerId" to a).text("id")
        eventually("actividad de $mine") { admin.get("/api/v1/activities?leadId=$mine").ok().toList().singleOrNull() }
        assertEquals(a, owner(mine))
        admin.post("/api/v1/members/$a/suspension", mapOf("version" to member(admin, a)["version"].longValue())).ok()
        assertEquals(listOf(b, b), List(2) { owner(lead(admin, "Tras $it", "email" to "t$it@correo.ec").text("id")) })
        val listed = admin.get("/api/v1/automation-rules").ok().toList().single()
        assertEquals(6, listed["rule"]["runs"].intValue())

        // Se puede apagar aunque una de sus personas ya no tenga acceso.
        admin.put("/api/v1/automation-rules/${rule.text("id")}", mapOf("plan" to plan + mapOf("active" to false), "version" to 1)).ok()
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan)).ok(400)
    }

    @Test fun `a sale plans its follow up and rules never cross institutions`() {
        val admin = workspace()
        val adminId = admin.get("/api/v1/me").ok().text("memberId")
        val bank = institution(admin, "BCO-R")
        fun plan(name: String, trigger: String, vararg extra: Pair<String, Any?>) =
            mapOf("name" to name, "trigger" to trigger, "assignees" to listOf(adminId), "assignOwner" to false, "active" to true, "task" to mapOf("type" to "CALL", "subject" to name, "days" to 90)) + extra
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan("Postventa", "SALE_REGISTERED"))).ok(201)
        admin.post("/api/v1/automation-rules", mapOf("institutionId" to bank, "plan" to plan("Del banco", "SALE_REGISTERED"))).ok(201)
        val customer = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Ana")).ok(201)["customer"].text("id")
        admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "Seguro", "amount" to "20")).ok(201)
        val planned = eventually("seguimiento") { admin.get("/api/v1/activities?customerId=$customer").ok().toList().takeIf { it.isNotEmpty() } }
        assertEquals(listOf("Postventa"), planned.map { it["activity"].text("subject") })

        admin.post("/api/v1/automation-rules", mapOf("plan" to plan("Mal", "SALE_REGISTERED", "assignOwner" to true))).ok(400)
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan("Mal", "SALE_REGISTERED", "minScore" to 10))).ok(400)
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan("Mal", "LEAD_CREATED", "task" to null))).ok(400)
        assertEquals(0, workspace().get("/api/v1/automation-rules").ok().size())
    }

    // ---- separar fichas ----
    @Test fun `a merge can be undone and each customer gets back what it had`() {
        val admin = workspace()
        fun customer(name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + extra).ok(201)["customer"].text("id")
        fun match(vararg pair: String) = admin.get("/api/v1/customer-matches").ok().toList().first { m -> setOf(m["a"]["customer"].text("id"), m["b"]["customer"].text("id")) == pair.toSet() }.text("id")
        fun merge(id: String, survivor: String) = admin.post("/api/v1/customer-matches/$id/merge", mapOf("survivorId" to survivor)).ok()
        fun current(id: String) = admin.get("/api/v1/customers/$id").ok()["customer"]
        fun separate(id: String, status: Int = 200) = admin.post("/api/v1/customer-matches/$id/separation", mapOf("note" to "Eran distintas")).ok(status)

        val c = customer("C", "email" to "c@correo.ec")
        val b = customer("B", "email" to "c@correo.ec", "phone" to "0991234567", "documentType" to "CEDULA", "documentNumber" to "1710034065")
        val a = customer("A", "phone" to "0991234567")
        val inner = match(b, c)
        merge(inner, b)
        val outer = match(a, b)
        assertEquals("1710034065", merge(outer, a)["customer"].text("documentNumber")) // A toma el documento de B
        assertEquals(listOf("A", "B"), admin.get("/api/v1/customer-matches/merged").ok().toList().map { it.text("survivorName") })
        separate(inner, 409) // B ya está dentro de A

        separate(outer)
        assertTrue(current(a)["documentNumber"].isNull)
        assertEquals(listOf("B", "1710034065"), current(b).let { listOf(it.text("name"), it.text("documentNumber")) })
        assertEquals(b, current(c).text("id")) // C vuelve con B, como estaba
        separate(inner)
        assertEquals(c, current(c).text("id"))
        separate(outer, 404)
        assertEquals(0, admin.get("/api/v1/customer-matches").ok().size()) // no se vuelven a proponer
        assertContains(actions(admin), "customer.separated")
        val (reader, _) = join(admin, role(admin, "Clientes", "customers.read", "customers.manage"))
        reader.get("/api/v1/customer-matches/merged").ok(403)
    }
}
