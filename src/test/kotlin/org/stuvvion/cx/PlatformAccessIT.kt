package org.stuvvion.cx

import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person

/** Claves de API, módulos, altas masivas, aprobación de accesos, empresas autorizadas y reportes. */
@Tag("integration")
class PlatformAccessIT : HttpIT() {
    private fun setting(admin: Person, key: String, value: Any, version: Int = 0) = admin.put("/api/v1/settings/$key", mapOf("value" to value, "expectedVersion" to version))
    private fun withKey(secret: String, path: String, method: HttpMethod = HttpMethod.GET, body: Any? = null) = call(null, method, path, body, token = secret)

    @Test fun `an api key acts with its own roles until it is revoked`() {
        val admin = workspace()
        val reader = role(admin, "Lectura", "customers.read")
        admin.post("/api/v1/api-keys", mapOf("name" to "Todo", "roleIds" to listOf(admin.get("/api/v1/roles").ok()[0].text("id")))).ok(403)
        val issued = admin.post("/api/v1/api-keys", mapOf("name" to "ERP", "roleIds" to listOf(reader), "days" to 30)).ok(201)
        val (id, secret) = issued["key"].text("id") to issued.text("secret")
        assertEquals(0, withKey(secret, "/api/v1/customers").ok().size())
        withKey(secret, "/api/v1/customers", HttpMethod.POST, mapOf("kind" to "PERSON", "name" to "Ana")).ok(403)
        assertEquals("ACTIVE", withKey(secret, "/api/v1/me").ok().text("state"))
        assertEquals(401, withKey("cxk_inventada", "/api/v1/customers").status)
        assertFalse(admin.get("/api/v1/members").ok().toString().contains("@api.cx"))
        assertFalse(admin.get("/api/v1/api-keys").ok()[0]["lastUsedAt"].isNull)
        assertEquals(0, workspace().get("/api/v1/api-keys").ok().size())

        val next = admin.post("/api/v1/api-keys/$id/rotation", mapOf("days" to 10)).ok().text("secret")
        assertEquals(401, withKey(secret, "/api/v1/customers").status)
        withKey(next, "/api/v1/customers").ok()
        admin.delete("/api/v1/api-keys/$id").ok(204)
        assertEquals(401, withKey(next, "/api/v1/customers").status)
        assertTrue(actions(admin).containsAll(listOf("api_key.created", "api_key.rotated", "api_key.revoked")))
    }

    @Test fun `a module switched off stops working for everyone and comes back`() {
        val admin = workspace()
        admin.get("/api/v1/leads").ok()
        setting(admin, "platform.disabledModules", listOf("administracion")).ok(400)
        setting(admin, "platform.disabledModules", listOf("growth")).ok()
        admin.get("/api/v1/leads").ok(403)
        assertFalse("growth.read" in admin.get("/api/v1/me").ok().texts("permissions"))
        setting(admin, "platform.disabledModules", emptyList<String>(), 1).ok()
        admin.get("/api/v1/leads").ok()
        setting(admin, "platform.locale", "en-US").ok()
        assertEquals("en-US", admin.get("/api/v1/me").ok().text("locale"))
    }

    @Test fun `people are invited from a file and each wrong line is explained`() {
        val admin = workspace()
        role(admin, "Agente", "tasks.work")
        role(admin, "Cajera", "customers.read")
        val run = UUID.randomUUID().toString().take(8)
        val file = "correo;nombre;roles\nana-$run@andino.ec;Ana;Agente|Cajera\nmal;Beto;Agente\nluis-$run@andino.ec;Luis;Jefe\nana-$run@andino.ec;Otra;Agente\nrosa-$run@andino.ec;\"Rosa\";agente\n"
        fun send(dry: Boolean) = http.post().uri("/api/v1/members/bulk?dryRun=$dry").header("Authorization", "Bearer ${FakeManagement.token(admin)}").contentType(MediaType.TEXT_PLAIN).bodyValue(file)
            .exchange().expectBody(String::class.java).returnResult().responseBody!!.let(JSON::readTree)
        assertEquals(2, send(true)["invited"].intValue())
        assertEquals(0, admin.get("/api/v1/members?search=$run").ok().size())
        val result = send(false)
        assertEquals(listOf(3, 4, 5), result["problems"].toList().map { it["line"].intValue() })
        val people = admin.get("/api/v1/members?search=$run").ok().toList()
        assertEquals(listOf("Ana", "Rosa"), people.map { it.text("displayName") })
        assertEquals(2, people[0]["roles"].size())
    }

    @Test fun `with a second person required, access changes wait for approval`() {
        val admin = workspace()
        val basic = role(admin, "Básico", "customers.read")
        val more = role(admin, "Más", "customers.read", "customers.manage")
        val (_, ana) = join(admin, basic, "ana")
        val (boss, _) = join(admin, admin.get("/api/v1/roles").ok()[0].text("id"), "jefa")
        setting(admin, "configuration.approvalRequired", true).ok()
        fun roles() = admin.get("/api/v1/members?search=ana").ok()[0]
        admin.put("/api/v1/members/$ana/roles", mapOf("roleIds" to listOf(more), "version" to roles()["version"].longValue())).ok(202)
        assertEquals("Básico", roles()["roles"][0].text("name"))
        admin.put("/api/v1/members/$ana/roles", mapOf("roleIds" to listOf(more), "version" to roles()["version"].longValue())).ok(409)
        val change = boss.get("/api/v1/access-changes").ok()[0]
        assertEquals(listOf("Básico") to listOf("Más"), change.texts("before") to change.texts("after"))
        admin.post("/api/v1/access-changes/${change.text("id")}/approval").ok(403)
        assertEquals("APPROVED", boss.post("/api/v1/access-changes/${change.text("id")}/approval").ok().text("status"))
        assertEquals("Más", roles()["roles"][0].text("name"))

        admin.put("/api/v1/roles/$more", mapOf("name" to "Más", "permissions" to listOf("customers.read", "audit.read"), "version" to 1)).ok(202)
        val second = boss.get("/api/v1/access-changes").ok()[0].text("id")
        boss.post("/api/v1/access-changes/$second/rejection", mapOf("note" to "No hace falta")).ok()
        assertFalse("audit.read" in admin.get("/api/v1/roles").ok().toList().single { it.text("id") == more }.texts("permissions"))
    }

    @Test fun `the operator authorizes a company, which can then create its space`() {
        val operator = owner(OPERATOR)
        operator.post("/api/v1/tenant").ok(201)
        val company = owner(UUID.randomUUID())
        company.post("/api/v1/tenant").ok(403)
        workspace().put("/api/v1/organizations/${company.organization}", mapOf("name" to "Banco")).ok(403)
        assertTrue(operator.get("/api/v1/me").ok()["operator"].booleanValue())
        operator.put("/api/v1/organizations/${company.organization}", mapOf("name" to "Cooperativa")).ok()
        assertTrue(company.get("/api/v1/me").ok()["canProvision"].booleanValue())
        company.post("/api/v1/tenant").ok(201)
        assertFalse(operator.get("/api/v1/organizations").ok().toList().single { it.text("id") == company.organization.toString() }["provisionedAt"].isNull)
        operator.put("/api/v1/organizations/${company.organization}", mapOf("name" to "Cooperativa", "allowed" to false)).ok()
        assertEquals("ACTIVE", company.get("/api/v1/me").ok().text("state"))
    }

    @Test fun `a person builds, saves and exports a report of what they may see`() {
        val admin = workspace()
        val customer = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "=Ana")).ok(201)["customer"].text("id")
        for ((product, amount) in listOf("Oro" to "100.50", "Oro" to "50.00", "Azul" to "10.00")) admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to product, "amount" to amount)).ok(201)
        val seller = join(admin, role(admin, "Ventas", "growth.read")).first
        assertTrue(seller.get("/api/v1/reports/datasets").ok().toList().map { it.text("key") }.containsAll(listOf("sales", "leads")))
        assertFalse("tasks" in seller.get("/api/v1/reports/datasets").ok().toList().map { it.text("key") })
        seller.post("/api/v1/reports/result", mapOf("dataset" to "tasks", "columns" to listOf("title"))).ok(403)

        val measures = listOf(mapOf("calculation" to "COUNT"), mapOf("calculation" to "SUM", "field" to "amount"))
        val plan = mapOf("dataset" to "sales", "groups" to listOf(mapOf("field" to "product")), "measures" to measures, "dateField" to "sold", "lastDays" to 30, "sortBy" to 3, "descending" to true)
        val rows = seller.post("/api/v1/reports/result", plan).ok()["rows"].toList()
        assertEquals(listOf("Oro", "2", "150.50"), rows[0].toList().map { it.asString() })
        assertEquals("Azul", rows[1][0].stringValue())
        val list = mapOf("dataset" to "sales", "columns" to listOf("customer", "amount", "sold"), "filters" to listOf(mapOf("field" to "amount", "compare" to "AT_LEAST", "value" to "50"), mapOf("field" to "product", "compare" to "EQUALS", "value" to "oro")))
        assertEquals(2, seller.post("/api/v1/reports/result", list).ok()["rows"].size())
        seller.post("/api/v1/reports/result", list + ("filters" to listOf(mapOf("field" to "amount", "compare" to "EQUALS", "value" to "1; DROP TABLE sale")))).ok(400)
        // Todas las fuentes y todas sus columnas se pueden consultar.
        for (source in admin.get("/api/v1/reports/datasets").ok()) {
            val fields = source["fields"].toList()
            admin.post("/api/v1/reports/result", mapOf("dataset" to source.text("key"), "columns" to fields.map { it.text("key") }.take(20))).ok()
            val day = fields.first { it.text("type") == "DATE" }.text("key")
            admin.post("/api/v1/reports/result", mapOf("dataset" to source.text("key"), "groups" to listOf(mapOf("field" to day, "dates" to "MONTH")))).ok()
        }

        val csv = http.post().uri("/api/v1/reports/export").header("Authorization", "Bearer ${FakeManagement.token(seller)}").contentType(MediaType.APPLICATION_JSON).bodyValue(JSON.writeValueAsString(list)).exchange().expectBody(String::class.java).returnResult().responseBody!!
        assertContains(csv, "\"'=Ana\"")
        val saved = seller.post("/api/v1/reports", mapOf("name" to "Por producto", "plan" to plan)).ok(201).text("id")
        assertEquals(0, admin.get("/api/v1/reports").ok().size())
        seller.put("/api/v1/reports/$saved", mapOf("report" to mapOf("name" to "Por producto", "shared" to true, "plan" to plan), "version" to 1)).ok()
        assertEquals("sales", admin.get("/api/v1/reports").ok()[0]["plan"].text("dataset"))
        admin.delete("/api/v1/reports/$saved").ok(403)
        seller.delete("/api/v1/reports/$saved").ok(204)
        assertContains(actions(admin), "report.exported")
    }

    companion object {
        private val OPERATOR = UUID.randomUUID()

        @JvmStatic @DynamicPropertySource
        fun platform(registry: DynamicPropertyRegistry) {
            registry.add("cx.provisioning.operator") { OPERATOR.toString() }
        }
    }
}
