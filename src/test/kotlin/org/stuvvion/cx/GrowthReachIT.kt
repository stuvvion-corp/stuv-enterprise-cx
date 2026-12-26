package org.stuvvion.cx

import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.LinkedMultiValueMap
import org.stuvvion.cx.contactcenter.domain.path
import org.stuvvion.cx.support.FakeDns
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import tools.jackson.databind.JsonNode

/** Páginas con imágenes, vista previa y dominio propio; recorrido, atribución y leads que nadie atiende. */
@Tag("integration")
class GrowthReachIT : HttpIT() {
    private val content = mapOf(
        "title" to "Crédito de Navidad", "body" to "Pide tu crédito.", "button" to "Enviar", "thanks" to "Gracias.", "indexable" to true,
        "askCompany" to false, "askInterest" to false, "consentChannels" to emptyList<String>(), "policyUrl" to "https://andino.ec/privacidad",
    )
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)

    private class Seen(val status: Int, val text: String, val bytes: ByteArray, val type: String?)
    private fun open(url: String): Seen = http.get().uri(url).header("X-Real-IP", UUID.randomUUID().toString()).exchange().expectBody().returnResult()
        .let { Seen(it.status.value(), it.responseBody?.decodeToString().orEmpty(), it.responseBody ?: ByteArray(0), it.responseHeaders.contentType?.toString()) }
    private fun send(url: String, vararg fields: Pair<String, String>): Int {
        val form = LinkedMultiValueMap<String, String>().apply { fields.forEach { (k, v) -> add(k, v) } }
        return http.post().uri(url).header("X-Real-IP", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_FORM_URLENCODED).bodyValue(form).exchange().expectBody().returnResult().status.value()
    }
    private fun Person.upload(page: String, alt: String, bytes: ByteArray, type: String = "image/png"): Reply =
        http.post().uri { it.path("/api/v1/landing-pages/$page/images").queryParam("alt", "{alt}").build(alt) }.header("Authorization", "Bearer ${FakeManagement.token(this)}").header("Content-Type", type).bodyValue(bytes)
            .exchange().expectBody(String::class.java).returnResult().let { Reply(it.status.value(), JSON.readTree(it.responseBody ?: "{}")) }

    private fun page(who: Person, title: String = "Crédito de Navidad", vararg extra: Pair<String, Any?>) = who.post("/api/v1/landing-pages", mapOf("content" to content + ("title" to title)) + extra).ok(201)
    private fun publish(who: Person, page: JsonNode, version: Int = 1) = who.post("/api/v1/landing-pages/${page.text("id")}/status", mapOf("status" to "PUBLISHED", "version" to version)).ok()
    private fun lead(who: Person, name: String, vararg extra: Pair<String, Any?>) = who.post("/api/v1/leads", mapOf("source" to "WEB", "name" to name, "phone" to "0991112233") + extra).ok(201)["lead"]
    private fun step(who: Person, id: String, status: String, version: Int) = who.post("/api/v1/leads/$id/status", mapOf("status" to status, "version" to version, "reason" to "Ya compró")).ok()
    private fun campaign(who: Person, code: String): String = who.post("/api/v1/campaigns", mapOf("code" to code, "name" to code, "channel" to "SOCIAL", "budget" to 500)).ok(201).text("id")
        .also { who.post("/api/v1/campaigns/$it/status", mapOf("status" to "ACTIVE", "version" to 1)).ok() }
    private fun sql(who: Person, statement: String) = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.autoCommit = false
        c.createStatement().execute("SELECT set_config('app.tenant_id', '${who.organization}', true)")
        c.createStatement().executeUpdate(statement).also { c.commit() }
    }
    private fun <T> eventually(what: String, check: () -> T?): T {
        repeat(100) { check()?.let { return it }; Thread.sleep(100) }
        error("No ocurrió: $what")
    }

    @Test fun `a page shows its images in order and only images are accepted`() {
        val admin = workspace()
        val page = page(admin)
        val id = page.text("id")
        admin.upload(id, "Contrato", "%PDF-1.7".toByteArray(), "application/pdf").ok(400)
        admin.upload(id, "Falsa", "<svg onload=alert(1)>".toByteArray(), "image/png").ok(400)
        admin.upload(id, " ", png).ok(400)
        admin.upload(id, "Grande", png + ByteArray(2 * 1024 * 1024)).ok(400)
        val first = admin.upload(id, "Una \"casa\"", png).ok(201).single()
        val both = admin.upload(id, "Un auto", png + 9).ok(201).toList()
        assertEquals(2, both.size)
        val order = admin.put("/api/v1/landing-pages/$id/images", mapOf("images" to both.reversed().map { mapOf("id" to it.text("id"), "alt" to it.text("alt")) })).ok()
        assertEquals("Un auto", order[0].text("alt"))
        admin.put("/api/v1/landing-pages/$id/images", mapOf("images" to listOf(mapOf("id" to UUID.randomUUID(), "alt" to "Ajena")))).ok(409)

        val slug = page.text("slug")
        val address = "/p/$slug/i/${first.text("id")}"
        assertEquals(404, open(address).status) // en borrador tampoco se ven sus imágenes
        publish(admin, page)
        val shown = open("/p/$slug")
        assertTrue(shown.text.indexOf("Un auto") in 0 until shown.text.indexOf("alt=\"Una &quot;casa&quot;\""))
        assertContains(shown.text, "/i/${both[1].text("id")}\"><meta property=\"og:image:alt\"")
        val image = open(address)
        assertEquals("image/png", image.type)
        assertTrue(png.contentEquals(image.bytes))

        admin.put("/api/v1/landing-pages/$id/images", mapOf("images" to emptyList<Any>())).ok()
        assertEquals(404, open(address).status)
        workspace().upload(id, "De otro espacio", png).ok(404)
    }

    @Test fun `a draft can be seen with a signed link but receives nothing`() {
        val admin = workspace()
        val page = page(admin)
        val image = admin.upload(page.text("id"), "Casa", png).ok(201).single().text("id")
        val url = admin.post("/api/v1/landing-pages/${page.text("id")}/preview").ok().text("url")
        val token = url.substringAfter("preview=")
        val shown = open(url)
        assertEquals(200, shown.status)
        assertContains(shown.text, "la página no está publicada")
        assertContains(shown.text, "noindex")
        assertContains(shown.text, "<button disabled>")
        assertEquals(200, open("/p/${page.text("slug")}/i/$image?preview=$token").status)
        assertEquals(404, open("/p/${page.text("slug")}").status)
        assertEquals(404, send(url, "name" to "Leo", "phone" to "0991234567", "policy" to "on"))
        assertEquals(404, open(url.dropLast(1) + (if (url.last() == 'A') 'B' else 'A')).status)
        assertEquals(404, open("/p/${page(admin, "Otra").text("slug")}?preview=$token").status) // solo vale para su página
        assertEquals(0, admin.get("/api/v1/landing-pages").ok().first { it["page"].text("id") == page.text("id") }["results"]["visits"].intValue())
    }

    @Test fun `a company publishes on its own domain once it proves that it is theirs`() {
        val admin = workspace()
        val host = "creditos-${UUID.randomUUID().toString().take(8)}.andino.ec"
        for (bad in listOf("localhost", "10.0.0.1", "andino.ec/otra", "a b.ec", "-x.ec")) admin.post("/api/v1/landing-domains", mapOf("host" to bad)).ok(400)
        val added = admin.post("/api/v1/landing-domains", mapOf("host" to "https://${host.uppercase()}/")).ok(201)
        val domain = added["domain"].text("id")
        assertEquals(host, added["domain"].text("host"))
        admin.post("/api/v1/landing-domains", mapOf("host" to host)).ok(409)
        val txt = added["records"].first { it.text("type") == "TXT" }
        val page = page(admin)
        val id = page.text("id")
        val slug = page.text("slug")
        fun onDomain(version: Int) = admin.put("/api/v1/landing-pages/$id/domain", mapOf("domainId" to domain, "version" to version))
        onDomain(1).ok(409) // sin comprobar
        admin.post("/api/v1/landing-domains/$domain/verification").ok(409)
        FakeDns.texts[txt.text("name")] = "otra cosa"
        admin.post("/api/v1/landing-domains/$domain/verification").ok(409)
        assertEquals(404, open("/public/landing-domains?domain=$host").status)
        FakeDns.texts[txt.text("name")] = txt.text("value")
        assertFalse(admin.post("/api/v1/landing-domains/$domain/verification").ok()["domain"]["verifiedAt"].isNull)
        assertEquals(204, open("/public/landing-domains?domain=$host").status)

        onDomain(1).ok()
        publish(admin, page, 2)
        assertEquals(404, open("http://$host/").status)
        val home = admin.put("/api/v1/landing-domains/$domain/home", mapOf("pageId" to id, "version" to 2)).ok()
        assertEquals(1, home["pages"].intValue())
        assertContains(open("http://$host/").text, "<link rel=\"canonical\" href=\"https://$host/\">")
        assertContains(open("/p/$slug").text, "<link rel=\"canonical\" href=\"https://$host/\">") // los enlaces de antes siguen valiendo
        assertEquals(200, send("http://$host/p/$slug", "name" to "Leo", "phone" to "0991234567", "policy" to "on"))
        assertEquals("https://$host/", admin.get("/api/v1/landing-pages").ok().single().text("url"))
        assertContains(open("http://$host/robots.txt").text, "Sitemap: https://$host/sitemap.xml")
        assertContains(open("http://$host/sitemap.xml").text, "<loc>https://$host/</loc>")
        assertEquals(404, open("/sitemap.xml").status)
        assertFalse("Sitemap" in open("/robots.txt").text)

        // Nadie más lo puede usar ni enseñar en él sus páginas.
        val other = workspace()
        val theirs = page(other, "Ajena")
        publish(other, theirs)
        assertEquals(200, open("/p/${theirs.text("slug")}").status)
        assertEquals(404, open("http://$host/p/${theirs.text("slug")}").status)
        val rival = other.post("/api/v1/landing-domains", mapOf("host" to host)).ok(201)
        FakeDns.texts[txt.text("name")] = rival["records"].first { it.text("type") == "TXT" }.text("value")
        other.post("/api/v1/landing-domains/${rival["domain"].text("id")}/verification").ok(409)
        other.delete("/api/v1/landing-domains/$domain").ok(404)

        admin.delete("/api/v1/landing-domains/$domain").ok(204)
        assertEquals(404, open("http://$host/").status)
        assertEquals(200, open("/p/$slug").status)
    }

    @Test fun `the journey joins every entry of a person with what happened after`() {
        val admin = workspace()
        val (first, second) = campaign(admin, "UNO") to campaign(admin, "DOS")
        val original = lead(admin, "Rosa", "source" to "CAMPAIGN", "campaignId" to first).text("id")
        val again = lead(admin, "Rosa P.", "source" to "CAMPAIGN", "campaignId" to second).text("id")
        val activity = admin.post("/api/v1/activities", mapOf("leadId" to again, "type" to "CALL", "subject" to "Llamar")).ok(201)["activity"].text("id")
        admin.post("/api/v1/leads/$again/duplicate", mapOf("originalId" to original, "version" to 1)).ok()
        val closed = admin.get("/api/v1/activities?leadId=$again").ok().single()["activity"]
        assertEquals(activity, closed.text("id"))
        assertContains(closed.text("outcome"), "se descartó") // no queda pendiente llamar a quien ya se atiende

        fun kinds(path: String) = admin.get(path).ok()["steps"].toList().map { it.text("kind") }
        assertEquals(listOf("ENTRY", "ENTRY", "ACTIVITY"), kinds("/api/v1/leads/$again/journey"))
        step(admin, original, "CONTACTED", 1)
        step(admin, original, "QUALIFIED", 2)
        val customer = admin.post("/api/v1/leads/$original/conversion", mapOf("version" to 3)).ok()["lead"].text("customerId")
        admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "Tarjeta", "amount" to 100)).ok(201)
        val undone = admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "Seguro", "amount" to 40)).ok(201)["sale"].text("id")
        admin.post("/api/v1/sales/$undone/cancellation", mapOf("reason" to "Se arrepintió", "version" to 1)).ok()

        val journey = admin.get("/api/v1/customers/$customer/journey").ok()
        assertEquals(listOf("ENTRY", "ENTRY", "ACTIVITY", "CONTACTED", "QUALIFIED", "CONVERTED", "SALE", "SALE", "SALE_CANCELLED"), journey["steps"].toList().map { it.text("kind") })
        assertEquals(100.0, journey["total"].asString().toDouble())
        assertEquals(kinds("/api/v1/customers/$customer/journey"), kinds("/api/v1/leads/$original/journey"))
        workspace().get("/api/v1/customers/$customer/journey").ok(404)

        val funnel = admin.get("/api/v1/growth/funnel?days=30").ok().associate { it.text("stage") to it["count"].intValue() }
        assertEquals(mapOf("ENTERED" to 1, "CONTACTED" to 1, "QUALIFIED" to 1, "CONVERTED" to 1, "BOUGHT" to 1), funnel)

        fun revenue(model: String) = admin.get("/api/v1/growth/attribution?by=CAMPAIGN&model=$model").ok().associate { it.text("name") to it["revenue"].asString().toDouble() }
        assertEquals(mapOf("UNO" to 100.0, "DOS" to 0.0), revenue("FIRST"))
        assertEquals(mapOf("UNO" to 0.0, "DOS" to 100.0), revenue("LAST"))
        assertEquals(mapOf("UNO" to 50.0, "DOS" to 50.0), revenue("LINEAR"))
        // Quien compró sin haber entrado por ningún lead aparece aparte, no repartido.
        val direct = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Directo")).ok(201)["customer"].text("id")
        admin.post("/api/v1/sales", mapOf("customerId" to direct, "product" to "Tarjeta", "amount" to 30)).ok(201)
        for (by in listOf("SOURCE", "PAGE", "UTM_SOURCE", "UTM_MEDIUM", "UTM_CAMPAIGN", "CAMPAIGN")) {
            val rows = admin.get("/api/v1/growth/attribution?by=$by&days=30").ok().toList()
            assertEquals(130.0, rows.sumOf { it["revenue"].asString().toDouble() }, by)
        }
    }

    @Test fun `a lead that nobody touches is followed up once until someone moves it`() {
        val admin = workspace()
        val (_, seller) = join(admin, role(admin, "Ventas", "growth.read", "leads.manage"), "ana")
        val plan = mapOf(
            "name" to "Olvidados", "trigger" to "LEAD_IDLE", "idleDays" to 3, "assignees" to listOf(seller), "assignOwner" to true, "active" to true, "task" to mapOf("type" to "CALL", "subject" to "Retomar", "days" to 0),
        )
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan - "idleDays")).ok(400)
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan + ("trigger" to "LEAD_CREATED"))).ok(400)
        fun old(name: String) = UUID.randomUUID().toString().also {
            sql(admin, "INSERT INTO lead (id, tenant_id, name, phone, source, consent_channels, status, score, score_factors, created_at) VALUES ('$it', '${admin.organization}', '$name', '+593991112233', 'WEB', '{}', 'NEW', 0, '{}', now() - interval '5 days')")
        }
        val forgotten = old("Olvidada")
        val attended = old("Atendida")
        step(admin, attended, "CONTACTED", 1)
        val recent = lead(admin, "Reciente").text("id")
        admin.post("/api/v1/automation-rules", mapOf("plan" to plan)).ok(201)
        fun tasks(id: String) = admin.get("/api/v1/activities?leadId=$id").ok().size()
        eventually("retomar el lead") { tasks(forgotten).takeIf { it == 1 } }
        Thread.sleep(1200) // otros repasos
        assertEquals(listOf(1, 0, 0), listOf(forgotten, attended, recent).map { tasks(it) })
        assertEquals(seller, admin.get("/api/v1/leads").ok().first { it["lead"].text("id") == forgotten }["lead"].text("ownerId"))
    }

    @Test fun `a segment finds the customers without news`() {
        val admin = workspace()
        admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Nueva")).ok(201)
        val quiet = UUID.randomUUID()
        sql(admin, "INSERT INTO customer (id, tenant_id, kind, name, created_at, created_by) VALUES ('$quiet', '${admin.organization}', 'PERSON', 'Callada', now() - interval '90 days', 'x')")
        fun segment(days: Int) = admin.post("/api/v1/segments", mapOf("name" to "Sin novedad $days", "criteria" to mapOf("inactiveDays" to days))).ok(201)
        segment(60)
        segment(120)
        assertEquals(mapOf("Sin novedad 60" to 1, "Sin novedad 120" to 0), admin.get("/api/v1/segments").ok().associate { it.text("name") to it["customers"].intValue() })
        admin.post("/api/v1/segments", mapOf("name" to "Mal", "criteria" to mapOf("inactiveDays" to 0))).ok(400)
    }

    @Test fun `a segment finds who has a product, who could buy it and who came from a campaign`() {
        val admin = workspace()
        fun customer(name: String) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name)).ok(201)["customer"].text("id")
        fun product(id: String) = admin.post("/api/v1/customers/$id/products", mapOf("kind" to "PRODUCT", "name" to "Tarjeta Oro")).let { assertTrue(it.status < 300, "${it.body}") }
        product(customer("Ana"))
        val buyer = customer("Luis")
        admin.post("/api/v1/sales", mapOf("customerId" to buyer, "product" to "Tarjeta oro", "amount" to "50.00")).ok(201)
        // Dos fichas unidas cuentan como una sola persona.
        val kept = customer("Eva"); val merged = customer("Eva dos")
        product(merged)
        sql(admin, "UPDATE customer SET merged_into = '$kept' WHERE id = '$merged'")
        val spring = campaign(admin, "PRIMAVERA")
        val arrived = lead(admin, "Marta", "source" to "CAMPAIGN", "campaignId" to spring).text("id")
        step(admin, arrived, "QUALIFIED", 1)
        admin.post("/api/v1/leads/$arrived/conversion", mapOf("version" to 2)).ok()
        fun segment(name: String, vararg criteria: Pair<String, Any?>) = admin.post("/api/v1/segments", mapOf("name" to name, "criteria" to criteria.toMap())).ok(201)
        assertEquals(3, segment("Con tarjeta", "hasProduct" to " TARJETA ")["customers"].intValue())
        segment("Para ofrecer", "lacksProduct" to "tarjeta")
        segment("Primavera", "campaignId" to spring)
        segment("Primavera con tarjeta", "campaignId" to spring, "hasProduct" to "tarjeta")
        assertEquals(mapOf("Con tarjeta" to 3, "Para ofrecer" to 1, "Primavera" to 1, "Primavera con tarjeta" to 0), admin.get("/api/v1/segments").ok().associate { it.text("name") to it["customers"].intValue() })
        // La lista de clientes filtra por lo mismo.
        fun names(filter: String) = admin.get("/api/v1/customers?$filter").ok().toList().map { it.text("name") }
        assertEquals(listOf("Ana", "Eva", "Luis"), names("hasProduct=tarjeta"))
        assertEquals(listOf("Marta"), names("lacksProduct=tarjeta"))
        assertEquals(listOf("Marta"), names("campaignId=$spring"))
        assertEquals(emptyList(), names("batchId=${UUID.randomUUID()}"))
        assertEquals(emptyList(), names("inactiveDays=30"))
        admin.get("/api/v1/customers?inactiveDays=0").ok(400)
    }

    companion object {
        @JvmStatic @DynamicPropertySource
        fun growth(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.growth.dns-server") { FakeDns.address }
            registry.add("cx.growth.idle-interval") { "300ms" }
        }
    }
}
