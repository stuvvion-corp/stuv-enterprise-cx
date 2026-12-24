package org.stuvvion.cx

import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** El servicio completo por HTTP, con la seguridad real, PostgreSQL real y los dos roles de base de datos. */
@Tag("integration")
@SpringBootTest
class PlatformCoreIT {
    @Autowired lateinit var context: ApplicationContext

    private val http by lazy { WebTestClient.bindToApplicationContext(context).apply(SecurityMockServerConfigurers.springSecurity()).configureClient().build() }

    // ---- ayudas ----
    private class Reply(val status: Int, val body: JsonNode)

    private fun call(who: Person?, method: HttpMethod, path: String, body: Any? = null, token: String? = null): Reply {
        val request = http.method(method).uri(path)
        (token ?: who?.let { FakeManagement.token(it) })?.let { request.header("Authorization", "Bearer $it") }
        val result = if (body == null) request.exchange() else request.contentType(MediaType.APPLICATION_JSON).bodyValue(JSON.writeValueAsString(body)).exchange()
        val response = result.expectBody(String::class.java).returnResult()
        return Reply(response.status.value(), response.responseBody?.takeIf { it.isNotBlank() }?.let(JSON::readTree) ?: JSON.createObjectNode())
    }

    private fun Person.get(path: String) = call(this, HttpMethod.GET, path)
    private fun Person.post(path: String, body: Any? = null) = call(this, HttpMethod.POST, path, body)
    private fun Person.put(path: String, body: Any) = call(this, HttpMethod.PUT, path, body)
    private fun Person.delete(path: String) = call(this, HttpMethod.DELETE, path)
    private fun Reply.ok(status: Int = 200): JsonNode = body.also { assertEquals(status, this.status, it.toString()) }
    private fun JsonNode.text(field: String) = this[field].stringValue()
    private fun JsonNode.texts(field: String) = this[field].toList().map { it.stringValue() }

    private fun owner(organization: UUID = newOrganization()) = Person(organization, "duena-${organization.toString().take(8)}@andino.ec", "OWNER")

    /** Espacio creado, con su propietaria como primera administradora. */
    private fun workspace(): Person = owner().also { it.post("/api/v1/tenant").ok(201) }

    private fun role(admin: Person, name: String, vararg permissions: String): String =
        admin.post("/api/v1/roles", mapOf("name" to name, "permissions" to permissions.toList())).ok(201).text("id")

    private fun invite(admin: Person, email: String, roleId: String): JsonNode =
        admin.post("/api/v1/members", mapOf("email" to email, "displayName" to "Persona", "roleIds" to listOf(roleId))).ok(201)

    private fun join(admin: Person, roleId: String, name: String = "agente"): Pair<Person, String> {
        val person = Person(admin.organization, "$name-${UUID.randomUUID().toString().take(8)}@andino.ec")
        val id = invite(admin, person.email, roleId).text("id")
        person.post("/api/v1/members/activation").ok()
        return person to id
    }

    private fun member(admin: Person, id: String) = admin.get("/api/v1/members").ok().toList().first { it.text("id") == id }
    private fun adminRole(admin: Person) = admin.get("/api/v1/roles").ok().toList().first { it["system"].booleanValue() }.text("id")
    private fun actions(admin: Person) = admin.get("/api/v1/audit-events?limit=200").ok().toList().map { it.text("action") }

    // ---- identidad y acceso al espacio ----
    @Test fun `only the owner of an enabled organization with verified e-mail can create the workspace`() {
        val owner = owner()
        assertEquals("NOT_PROVISIONED", owner.get("/api/v1/me").ok().text("state"))
        assertTrue(owner.get("/api/v1/me").ok()["canProvision"].booleanValue())
        owner.copy(role = "MEMBER", id = UUID.randomUUID()).post("/api/v1/tenant").ok(403)
        owner(UUID.randomUUID()).post("/api/v1/tenant").ok(403) // organización no habilitada
        owner.copy(verified = false).post("/api/v1/tenant").ok(403)

        val created = owner.post("/api/v1/tenant").ok(201)
        assertEquals("ACTIVE", created.text("state"))
        assertEquals("Contact Center Andino", created.text("tenantName"))
        assertContains(created.texts("permissions"), "members.manage")
        owner.post("/api/v1/tenant").ok(409)
        assertContains(actions(owner), "tenant.provisioned")
    }

    @Test fun `requests without a valid customer token are refused`() {
        val person = owner()
        assertEquals(401, call(null, HttpMethod.GET, "/api/v1/me").status)
        assertEquals(401, call(null, HttpMethod.GET, "/api/v1/me", token = FakeManagement.token(person, issuer = "stuvvion-management-admin")).status)
        assertEquals(401, call(null, HttpMethod.GET, "/api/v1/me", token = FakeManagement.token(person, expires = Instant.now().minusSeconds(120))).status)
        assertEquals(401, call(null, HttpMethod.GET, "/api/v1/me", token = FakeManagement.token(person).dropLast(6) + "AAAAAA").status)
        assertEquals(401, call(null, HttpMethod.GET, "/no-existe").status)
    }

    @Test fun `an invited person activates herself only with her own verified e-mail`() {
        val admin = workspace()
        val roleId = role(admin, "Agente", "organization.read")
        val person = Person(admin.organization, "ana@andino.ec")
        assertEquals("NOT_MEMBER", person.get("/api/v1/me").ok().text("state"))
        person.post("/api/v1/members/activation").ok(403)
        person.get("/api/v1/institutions").ok(403)

        invite(admin, "  Ana@Andino.EC ", roleId)
        assertEquals("INVITED", person.get("/api/v1/me").ok().text("state"))
        person.copy(verified = false).post("/api/v1/members/activation").ok(403)
        Person(admin.organization, "otra@andino.ec").post("/api/v1/members/activation").ok(403)

        assertEquals("ACTIVE", person.post("/api/v1/members/activation").ok().text("status"))
        person.get("/api/v1/institutions").ok()
        admin.post("/api/v1/members", mapOf("email" to "ana@andino.ec", "displayName" to "Ana", "roleIds" to listOf(roleId))).ok(409)
        assertContains(actions(admin), "member.activated")
    }

    // ---- autorización ----
    @Test fun `permissions are enforced by the server and refusals are audited`() {
        val admin = workspace()
        val (reader, _) = join(admin, role(admin, "Lectura", "members.read"))
        reader.get("/api/v1/members").ok()
        reader.post("/api/v1/members", mapOf("email" to "x@andino.ec", "displayName" to "X", "roleIds" to listOf(adminRole(admin)))).ok(403)
        reader.get("/api/v1/roles").ok(403)
        reader.get("/api/v1/settings").ok(403)
        reader.get("/api/v1/audit-events").ok(403)
        val denied = admin.get("/api/v1/audit-events?action=access.denied").ok().toList()
        assertContains(denied.map { it.text("entityId") }, "members.manage")
        assertTrue(denied.all { it.text("outcome") == "DENIED" && it.text("actorEmail") == reader.email })
    }

    @Test fun `nobody can grant or manage more than they have`() {
        val admin = workspace()
        val adminRoleId = adminRole(admin)
        val (hr, hrId) = join(admin, role(admin, "Recursos humanos", "members.read", "members.manage", "roles.read", "roles.manage"))
        val ownerId = admin.get("/api/v1/me").ok().text("memberId")

        hr.post("/api/v1/members", mapOf("email" to "y@andino.ec", "displayName" to "Y", "roleIds" to listOf(adminRoleId))).ok(403)
        hr.put("/api/v1/members/$hrId/roles", mapOf("roleIds" to listOf(adminRoleId), "version" to 2)).ok(403)
        hr.post("/api/v1/roles", mapOf("name" to "Todo", "permissions" to listOf("audit.read"))).ok(403)
        hr.post("/api/v1/members/$ownerId/suspension", mapOf("version" to 1)).ok(403)
        hr.put("/api/v1/roles/$adminRoleId", mapOf("name" to "Otro", "permissions" to listOf("members.read"), "version" to 1)).ok(409)
        hr.post("/api/v1/roles", mapOf("name" to "Solo ver", "permissions" to listOf("members.read"))).ok(201)
    }

    @Test fun `suspension takes effect immediately even with a valid token`() {
        val admin = workspace()
        val (agent, id) = join(admin, role(admin, "Agente", "organization.read"))
        val token = FakeManagement.token(agent)
        assertEquals(200, call(null, HttpMethod.GET, "/api/v1/institutions", token = token).status)
        admin.post("/api/v1/members/$id/suspension", mapOf("version" to 2)).ok()
        assertEquals(403, call(null, HttpMethod.GET, "/api/v1/institutions", token = token).status)
        assertEquals("SUSPENDED", agent.get("/api/v1/me").ok().text("state"))
        admin.post("/api/v1/members/$id/reactivation", mapOf("version" to 2)).ok(409) // versión vieja
        assertEquals("ACTIVE", admin.post("/api/v1/members/$id/reactivation", mapOf("version" to 3)).ok().text("status"))
    }

    @Test fun `the workspace never ends up without an administrator`() {
        val admin = workspace()
        val ownerId = admin.get("/api/v1/me").ok().text("memberId")
        val plain = role(admin, "Simple", "members.read")
        admin.put("/api/v1/members/$ownerId/roles", mapOf("roleIds" to listOf(plain), "version" to 1)).ok(409)
        admin.post("/api/v1/members/$ownerId/suspension", mapOf("version" to 1)).ok(409)
        assertEquals("ACTIVE", member(admin, ownerId).text("status"))
        assertEquals("Administrador", member(admin, ownerId)["roles"][0].text("name"))
    }

    @Test fun `two administrators cannot suspend each other at the same time`() {
        val admin = workspace()
        val ownerId = admin.get("/api/v1/me").ok().text("memberId")
        val (second, secondId) = join(admin, adminRole(admin), "jefa")
        val results = listOf(
            { admin.post("/api/v1/members/$secondId/suspension", mapOf("version" to 2)).status },
            { second.post("/api/v1/members/$ownerId/suspension", mapOf("version" to 1)).status },
        ).parallelStream().map { it() }.toList()
        assertEquals(1, results.count { it == 200 }, results.toString())
    }

    @Test fun `a role in use cannot be deleted`() {
        val admin = workspace()
        val used = role(admin, "En uso", "members.read")
        val free = role(admin, "Libre", "members.read")
        admin.post("/api/v1/roles", mapOf("name" to "en USO", "permissions" to listOf("members.read"))).ok(409)
        join(admin, used)
        admin.delete("/api/v1/roles/$used").ok(409)
        admin.delete("/api/v1/roles/$free").ok(204)
    }

    // ---- organización ----
    @Test fun `the structure keeps its hierarchy and institutions keep their code`() {
        val admin = workspace()
        val unit = admin.post("/api/v1/org-units", mapOf("kind" to "BUSINESS_UNIT", "name" to "Cobranzas")).ok(201).text("id")
        val team = admin.post("/api/v1/org-units", mapOf("kind" to "TEAM", "name" to "Turno mañana", "parentId" to unit)).ok(201).text("id")
        admin.post("/api/v1/org-units", mapOf("kind" to "DEPARTMENT", "name" to "X", "parentId" to team)).ok(400)
        admin.post("/api/v1/org-units", mapOf("kind" to "BUSINESS_UNIT", "name" to "cobranzas")).ok(409)
        admin.put("/api/v1/org-units/$unit", mapOf("name" to "Cobranzas", "active" to false, "version" to 1)).ok(409)
        val me = admin.get("/api/v1/me").ok().text("memberId")
        assertEquals(listOf(me), admin.put("/api/v1/org-units/$team/members", mapOf("memberIds" to listOf(me))).ok().texts("memberIds"))
        admin.put("/api/v1/org-units/$team/members", mapOf("memberIds" to listOf(UUID.randomUUID()))).ok(400)

        val bank = admin.post("/api/v1/institutions", mapOf("code" to "bco-1", "name" to "Banco Uno", "kind" to "BANK")).ok(201)
        assertEquals("BCO-1", bank.text("code"))
        admin.post("/api/v1/institutions", mapOf("code" to "BCO-1", "name" to "Otro", "kind" to "BANK")).ok(409)
        val change = mapOf("name" to "Banco Uno S.A.", "kind" to "BANK", "active" to true, "version" to 1)
        admin.put("/api/v1/institutions/${bank.text("id")}", change).ok()
        admin.put("/api/v1/institutions/${bank.text("id")}", change).ok(409) // versión vieja
    }

    // ---- configuración ----
    @Test fun `settings are versioned, reversible and enforced`() {
        val admin = workspace()
        val key = "security.allowedEmailDomains"
        val path = "/api/v1/settings/$key"
        val roleId = role(admin, "Agente", "members.read")
        admin.put(path, mapOf("value" to listOf("no es dominio"), "expectedVersion" to 0)).ok(400)
        admin.put(path, mapOf("value" to listOf("Andino.ec"), "expectedVersion" to 0)).ok()
        admin.put(path, mapOf("value" to emptyList<String>(), "expectedVersion" to 0)).ok(409)
        admin.post("/api/v1/members", mapOf("email" to "z@gmail.com", "displayName" to "Z", "roleIds" to listOf(roleId))).ok(400)
        invite(admin, "z@andino.ec", roleId)

        val restored = admin.post("$path/restoration", mapOf("version" to 0, "expectedVersion" to 1)).ok()
        assertEquals(2, restored["version"].intValue())
        invite(admin, "z@gmail.com", roleId)
        val history = admin.get("$path/history").ok().toList()
        assertEquals(listOf(2, 1), history.map { it["version"].intValue() })
        assertContains(actions(admin), "setting.restored")
        admin.put("/api/v1/settings/platform.timezone", mapOf("value" to "Marte/Base", "expectedVersion" to 0)).ok(400)
    }

    // ---- aislamiento ----
    @Test fun `one tenant cannot see or change the data of another`() {
        val a = workspace()
        val b = workspace()
        val roleA = role(a, "Solo de A", "members.read")
        val memberA = a.get("/api/v1/me").ok().text("memberId")
        val unitA = a.post("/api/v1/org-units", mapOf("kind" to "TEAM", "name" to "Equipo A")).ok(201).text("id")
        val bankA = a.post("/api/v1/institutions", mapOf("code" to "BANCO", "name" to "Banco de A", "kind" to "BANK")).ok(201).text("id")

        assertEquals(1, b.get("/api/v1/members").ok().size())
        assertEquals(1, b.get("/api/v1/roles").ok().size())
        assertEquals(0, b.get("/api/v1/org-units").ok().size())
        assertEquals(0, b.get("/api/v1/institutions").ok().size())
        assertTrue(b.get("/api/v1/audit-events").ok().toList().all { it.text("actorEmail") == b.email })
        b.post("/api/v1/members/$memberA/suspension", mapOf("version" to 1)).ok(404)
        b.put("/api/v1/roles/$roleA", mapOf("name" to "Mío", "permissions" to listOf("members.read"), "version" to 1)).ok(404)
        b.put("/api/v1/org-units/$unitA", mapOf("name" to "Mío", "active" to true, "version" to 1)).ok(404)
        b.put("/api/v1/institutions/$bankA", mapOf("name" to "Mío", "kind" to "BANK", "active" to true, "version" to 1)).ok(404)
        b.post("/api/v1/members", mapOf("email" to "k@andino.ec", "displayName" to "K", "roleIds" to listOf(roleA))).ok(400)
        // El mismo código en otro tenant no choca.
        b.post("/api/v1/institutions", mapOf("code" to "BANCO", "name" to "Banco de B", "kind" to "BANK")).ok(201)
    }

    @Test fun `the database itself isolates tenants and protects history`() {
        val a = workspace()
        val b = workspace()
        TestDatabase.connect(TestDatabase.APP).use { c ->
            fun count(table: String) = c.createStatement().executeQuery("SELECT count(*) FROM $table").use { it.next(); it.getInt(1) }
            fun tenant(id: UUID) = c.createStatement().execute("SELECT set_config('app.tenant_id', '$id', false)")
            fun refused(sql: String) = assertFailsWith<SQLException> { c.createStatement().execute(sql) }.message.orEmpty()

            for (table in TABLES) assertEquals(0, count(table), "sin tenant no se ve nada en $table")
            tenant(b.organization)
            assertEquals(1, count("member"))
            assertContains(
                refused("INSERT INTO institution (id, tenant_id, code, name, kind, active) VALUES (gen_random_uuid(), '${a.organization}', 'XX', 'x', 'BANK', true)"),
                "row-level security",
            )
            assertContains(refused("UPDATE audit_event SET action = 'x'"), "permission denied")
            assertContains(refused("DELETE FROM setting_version"), "permission denied")
            assertContains(refused("DELETE FROM member"), "permission denied")
        }
        TestDatabase.connect(TestDatabase.MIGRATOR).use { c ->
            val error = assertFailsWith<SQLException> { c.createStatement().execute("DELETE FROM audit_event") }
            assertContains(error.message.orEmpty(), "append-only")
        }
    }

    // ---- administración ----
    @Test fun `with approval required a change waits for a second person`() {
        val admin = workspace()
        val gate = "/api/v1/settings/configuration.approvalRequired"
        val zone = "/api/v1/settings/platform.timezone"
        admin.put(gate, mapOf("value" to true, "expectedVersion" to 0)).ok(409) // no hay quien apruebe
        val (other, _) = join(admin, role(admin, "Aprobador", "configuration.read", "configuration.manage", "configuration.approve"))
        admin.put(gate, mapOf("value" to true, "expectedVersion" to 0)).ok()

        val proposed = admin.put(zone, mapOf("value" to "America/Lima", "expectedVersion" to 0)).ok()
        assertEquals("America/Guayaquil", proposed.text("value"))
        val id = proposed["pending"].text("id")
        admin.put(zone, mapOf("value" to "America/Bogota", "expectedVersion" to 0)).ok(409) // ya hay una pendiente
        admin.post("/api/v1/config-changes/$id/approval").ok(403)
        other.post("/api/v1/config-changes/$id/approval").ok()
        other.post("/api/v1/config-changes/$id/approval").ok(409)
        val version = admin.get("$zone/history").ok().toList().single()
        assertEquals(admin.email, version.text("createdBy"))
        assertEquals(other.email, version.text("approvedBy"))

        // Quitar la exigencia también necesita aprobación.
        val off = admin.put(gate, mapOf("value" to false, "expectedVersion" to 1)).ok()["pending"].text("id")
        other.post("/api/v1/config-changes/$off/rejection", mapOf("note" to "Aún no")).ok()
        val again = admin.put(gate, mapOf("value" to false, "expectedVersion" to 1)).ok()["pending"].text("id")
        other.post("/api/v1/config-changes/$again/withdrawal").ok(403)
        admin.post("/api/v1/config-changes/$again/withdrawal").ok()
        val statuses = admin.get("/api/v1/config-changes").ok().toList().map { it.text("status") }.sorted()
        assertEquals(listOf("APPROVED", "REJECTED", "WITHDRAWN"), statuses)
        assertContains(actions(admin), "setting.change_approved")
        TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
            assertContains(assertFailsWith<SQLException> { c.createStatement().execute("UPDATE config_change SET status = 'PENDING'") }.message.orEmpty(), "append-only")
        }
    }

    @Test fun `teams can move and have a leader, never an invalid one`() {
        val admin = workspace()
        val (_, leader) = join(admin, role(admin, "Supervisor", "organization.read"))
        val area = admin.post("/api/v1/org-units", mapOf("kind" to "DEPARTMENT", "name" to "Cobranza")).ok(201).text("id")
        val team = admin.post("/api/v1/org-units", mapOf("kind" to "TEAM", "name" to "Mora temprana")).ok(201).text("id")
        val path = "/api/v1/org-units/$team"
        val moved = admin.put(path, mapOf("name" to "Mora temprana", "active" to true, "parentId" to area, "leaderId" to leader, "version" to 1)).ok()
        assertEquals(area, moved.text("parentId"))
        assertEquals(leader, moved.text("leaderId"))
        admin.put("/api/v1/org-units/$area", mapOf("name" to "Cobranza", "active" to true, "parentId" to team, "version" to 1)).ok(400)
        admin.put(path, mapOf("name" to "Mora temprana", "active" to true, "leaderId" to UUID.randomUUID(), "version" to 2)).ok(400)
        admin.post("/api/v1/members/$leader/suspension", mapOf("version" to member(admin, leader)["version"].longValue())).ok()
        val other = admin.post("/api/v1/org-units", mapOf("kind" to "TEAM", "name" to "Otro")).ok(201).text("id")
        admin.put("/api/v1/org-units/$other", mapOf("name" to "Otro", "active" to true, "leaderId" to leader, "version" to 1)).ok(400)
    }

    @Test fun `people can be renamed and filtered, and the workspace renamed`() {
        val admin = workspace()
        val roleId = role(admin, "Agente", "members.read")
        val (agent, id) = join(admin, roleId)
        invite(admin, "pendiente@andino.ec", roleId)
        val renamed = admin.put("/api/v1/members/$id", mapOf("displayName" to "Ana Vera", "version" to member(admin, id)["version"].longValue())).ok()
        assertEquals("Ana Vera", renamed.text("displayName"))
        assertEquals(listOf("members.read"), renamed.texts("permissions"))
        agent.put("/api/v1/members/$id", mapOf("displayName" to "Otra", "version" to 1)).ok(403)
        assertEquals(1, admin.get("/api/v1/members?status=INVITED").ok().size())
        assertEquals(2, admin.get("/api/v1/members?roleId=$roleId").ok().size())
        agent.put("/api/v1/tenant", mapOf("name" to "Mío")).ok(403)
        assertEquals("Andino CX", admin.put("/api/v1/tenant", mapOf("name" to "Andino CX")).ok().text("tenantName"))
    }

    @Test fun `audit can be filtered and exported without formulas`() {
        val admin = workspace()
        role(admin, "=HYPERLINK(1)", "members.read")
        assertEquals(listOf("role.created"), admin.get("/api/v1/audit-events?entityType=role").ok().toList().map { it.text("action") })
        assertEquals(0, admin.get("/api/v1/audit-events?actor=nadie").ok().size())
        assertEquals(0, admin.get("/api/v1/audit-events?to=2000-01-01T00:00:00Z").ok().size())
        val csv = http.get().uri("/api/v1/audit-events/export?entityType=role").header("Authorization", "Bearer ${FakeManagement.token(admin)}").accept(MediaType.APPLICATION_JSON)
            .exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!
        assertTrue(csv.startsWith("seq,fecha,actor"))
        assertEquals(2, csv.trim().lines().size)
        assertContains(actions(admin), "audit.exported")
        val (agent, _) = join(admin, role(admin, "Sin auditoría", "members.read"))
        agent.get("/api/v1/audit-events/export").ok(403)
    }

    @Test fun `health is public and the rest is closed`() {
        assertEquals("UP", call(null, HttpMethod.GET, "/actuator/health/readiness").ok().text("status"))
        assertEquals(401, call(null, HttpMethod.GET, "/actuator/prometheus").status)
    }

    companion object {
        private val JSON = JsonMapper.builder().build()
        private val TABLES = listOf("tenant", "member", "role", "member_role", "org_unit", "org_unit_member", "institution", "setting_version", "audit_event", "config_change")
        private val enabled = List(60) { UUID.randomUUID() }
        private val next = java.util.concurrent.atomic.AtomicInteger()
        private fun newOrganization() = enabled[next.getAndIncrement()]

        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            val db = "${TestDatabase.host}:${TestDatabase.port}/${TestDatabase.database}"
            registry.add("spring.r2dbc.url") { "r2dbc:postgresql://$db" }
            registry.add("spring.r2dbc.username") { TestDatabase.APP }
            registry.add("spring.r2dbc.password") { TestDatabase.PASSWORD }
            registry.add("spring.flyway.url") { "jdbc:postgresql://$db" }
            registry.add("spring.flyway.user") { TestDatabase.MIGRATOR }
            registry.add("spring.flyway.password") { TestDatabase.PASSWORD }
            registry.add("cx.security.jwks-uri") { "${FakeManagement.url}/.well-known/jwks.json" }
            registry.add("cx.management.url") { FakeManagement.url }
            registry.add("cx.provisioning.allowed-organizations") { enabled.joinToString(",") }
        }
    }
}
