package org.stuvvion.cx

import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.BodyInserters
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually

/** Espacios en la base compartida y en bases dedicadas, con el mismo servicio. */
@Tag("integration")
class PlacementIT : HttpIT() {
    private fun count(database: String, table: String, tenant: UUID): Long = TestDatabase.connect(TestDatabase.APP, database).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
        c.createStatement().executeQuery("SELECT count(*) FROM $table").use { it.next(); it.getLong(1) }
    }

    private fun customer(who: Person, name: String) = who.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name, "contacts" to listOf(mapOf("type" to "PHONE", "value" to "0991234567", "label" to "Principal")))).ok(201)

    /** Una visita anónima deja un lead, y su evento llega al recorrido: pasa por la búsqueda sin espacio, las tareas periódicas y la base de cada uno. */
    private fun visitAndDeliver(who: Person) {
        val content = mapOf(
            "title" to "Crédito", "body" to TEXT, "button" to "Enviar", "thanks" to "Gracias", "indexable" to false, "askCompany" to false, "askInterest" to false, "consentChannels" to emptyList<String>(),
            "policyUrl" to "https://andino.ec/privacidad",
        )
        val page = who.post("/api/v1/landing-pages", mapOf("content" to content)).ok(201)
        who.post("/api/v1/landing-pages/${page.text("id")}/status", mapOf("status" to "PUBLISHED", "version" to 1)).ok()
        val form = LinkedMultiValueMap<String, String>().apply { mapOf("id" to "${UUID.randomUUID()}", "name" to "Rosa Paz", "phone" to "0991234567", "policy" to "on").forEach { (k, v) -> add(k, v) } }
        http.post().uri("/p/${page.text("slug")}").header("X-Real-IP", "198.51.100.${(1..250).random()}").contentType(MediaType.APPLICATION_FORM_URLENCODED).body(BodyInserters.fromFormData(form)).exchange().expectStatus().isOk
        assertEquals(1, who.get("/api/v1/leads").ok().size())
        eventually("los eventos entregados") { if (pendingEvents(who.organization) == 0L) true else null }
    }

    private fun pendingEvents(tenant: UUID) = listOf(TestDatabase.database, BANK_DB, MOVER_DB).sumOf { database -> count(database, "outbox_event WHERE status <> 'PUBLISHED'", tenant) }

    @Test fun `each workspace lives in its own database and both work`() {
        val shared = workspace()
        val own = owner(bank).also { it.post("/api/v1/tenant").ok(201) }
        customer(shared, "Ana")
        customer(own, "Berta")
        assertEquals(listOf(1L, 0L), listOf(TestDatabase.database, BANK_DB).map { count(it, "customer", shared.organization) })
        assertEquals(listOf(0L, 1L), listOf(TestDatabase.database, BANK_DB).map { count(it, "customer", own.organization) })
        visitAndDeliver(shared)
        visitAndDeliver(own)
    }

    @Test fun `a dedicated database that does not answer only stops its own workspace`() {
        val reply = owner(broken).get("/api/v1/me")
        assertEquals(503, reply.status)
        assertEquals("workspace_unavailable", reply.body.text("code"))
        visitAndDeliver(workspace())
    }

    @Test fun `a workspace moves to its own database with everything it had`() {
        val who = settled
        val id = customer(who, "Carla, con \"comillas\" y \\N")["customer"].text("id")
        visitAndDeliver(who)
        assertEquals(1, count(TestDatabase.database, "customer", mover)) // todavía en la compartida, aunque ya tiene base
        val audit = actions(who)

        // Una base ocupada o una copia cortada no cambian nada.
        assertFailsWith<IllegalStateException> { TestDatabase.tenantScript("move", "$mover", to = TestDatabase.database) }
        assertEquals(200, who.get("/api/v1/me").status)

        TestDatabase.tenantScript("move", "$mover", to = MOVER_DB)
        eventually("el espacio en su base") { who.get("/api/v1/me").takeIf { it.status == 200 } }
        assertEquals("Carla, con \"comillas\" y \\N", who.get("/api/v1/customers/$id").ok()["customer"].text("name"))
        assertEquals(TEXT, who.get("/api/v1/landing-pages").ok().single()["page"]["content"].text("body"))
        assertEquals(audit, actions(who))
        customer(who, "Diana") // las secuencias siguen donde iban
        assertEquals(listOf(1L, 2L), listOf(TestDatabase.database, MOVER_DB).map { count(it, "customer", mover) })
    }

    @Test fun `a closed workspace is refused and can be reopened`() {
        val who = workspace()
        TestDatabase.connect(TestDatabase.MIGRATOR).use { c ->
            c.createStatement().execute("SELECT set_config('app.tenant_id', '${who.organization}', false)")
            c.createStatement().execute("INSERT INTO tenant_closure (tenant_id, reason) VALUES ('${who.organization}', 'MOVING')")
        }
        assertEquals(503, who.get("/api/v1/me").status)
        assertEquals(200, workspace().get("/api/v1/me").status)
        TestDatabase.tenantScript("reopen", "${who.organization}")
        assertEquals(200, who.get("/api/v1/me").status)
    }

    @Test fun `the application cannot close a workspace`() {
        val who = workspace()
        TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().execute("SELECT set_config('app.tenant_id', '${who.organization}', false)")
            val refused = assertFailsWith<java.sql.SQLException> { c.createStatement().execute("INSERT INTO tenant_closure (tenant_id, reason) VALUES ('${who.organization}', 'MOVED')") }
            assertTrue("permission denied" in refused.message.orEmpty())
        }
    }

    /** Como al arrancar varias réplicas: todas repiten los permisos de la base. */
    @Test fun `several processes can start at the same time`() {
        val starts = Executors.newFixedThreadPool(6)
        try { repeat(5) { (1..6).map { starts.submit { migrate() } }.forEach { it.get() } } } finally { starts.shutdownNow() }
    }

    companion object {
        private const val BANK_DB = "stuvcx_banco"
        private const val MOVER_DB = "stuvcx_mudanza"
        /** Lo que confundiría a una copia mal hecha. */
        private const val TEXT = "Pide el tuyo\n\\.\nCOMMIT;\n\\N"
        private val bank = newOrganization()
        private val broken = newOrganization()
        private val mover = newOrganization()
        private val settled = Person(mover, "duena-mudanza@andino.ec", "OWNER")

        private fun migrate() = Flyway.configure().dataSource("jdbc:postgresql://${TestDatabase.host}:${TestDatabase.port}/${TestDatabase.database}", TestDatabase.MIGRATOR, TestDatabase.PASSWORD).outOfOrder(true).load().migrate()

        /** Un espacio que ya estaba en la compartida cuando se le asignó su base. */
        private fun settle() {
            migrate()
            TestDatabase.connect(TestDatabase.APP).use { c ->
                fun run(sql: String) = c.createStatement().execute(sql)
                val role = UUID.randomUUID()
                run("SELECT set_config('app.tenant_id', '$mover', false)")
                run("INSERT INTO tenant (id, name, created_at) VALUES ('$mover', 'Mudanza', now())")
                run("INSERT INTO role (id, tenant_id, name, description, system, permissions) VALUES ('$role', '$mover', 'Administrador', '', true, '{}')")
                run("INSERT INTO member (id, tenant_id, email, display_name, subject, status, created_at, activated_at) VALUES ('${settled.id}', '$mover', '${settled.email}', 'Dueña', '${settled.id}', 'ACTIVE', now(), now())")
                run("INSERT INTO member_role (tenant_id, member_id, role_id) VALUES ('$mover', '${settled.id}', '$role')")
            }
        }

        @JvmStatic @DynamicPropertySource
        fun dedicated(registry: DynamicPropertyRegistry) {
            settle()
            for (name in listOf(BANK_DB, MOVER_DB)) TestDatabase.tenantScript("create", name)
            fun database(name: String, tenant: UUID, port: Int, database: String) = "$name|$tenant|${TestDatabase.host}|$port|$database"
            registry.add("cx.databases.dedicated") { listOf(database("banco", bank, TestDatabase.port, BANK_DB), database("caida", broken, 1, "nada"), database("mudanza", mover, TestDatabase.port, MOVER_DB)).joinToString(";") }
            registry.add("cx.databases.retry-interval") { "500ms" }
            for (name in listOf("BANCO", "CAIDA", "MUDANZA")) for (kind in listOf("PASSWORD", "MIGRATOR_PASSWORD")) registry.add("CX_DB_${name}_$kind") { TestDatabase.PASSWORD }
        }
    }
}
