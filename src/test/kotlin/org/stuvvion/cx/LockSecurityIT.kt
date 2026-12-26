package org.stuvvion.cx

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.springframework.beans.factory.annotation.Autowired
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.application.LockGuard
import org.stuvvion.cx.security.application.SecurityWatch
import org.stuvvion.cx.security.domain.workingDays
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SecureIT
import org.stuvvion.cx.support.TestDatabase

/** Gestión de bloqueos, alertas e incidentes. */
@Tag("integration")
class LockSecurityIT : SecureIT() {
    @Autowired lateinit var locks: Locks
    @Autowired lateinit var guard: LockGuard
    @Autowired lateinit var watch: SecurityWatch
    @Autowired lateinit var tx: TenantTransaction

    private fun customer(admin: Person, name: String = "Rosa Vera") = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name)).ok(201)
    private fun Person.lock(vararg resources: Pair<String, String>) = post("/api/v1/locks", mapOf("resources" to resources.map { mapOf("type" to it.first, "id" to it.second) }, "reason" to "revisión legal", "minutes" to 10))
    private fun Person.rename(id: String, name: String, version: Long) = put("/api/v1/customers/$id", mapOf("name" to name, "version" to version))

    @Test fun `a reserved record rejects other people until it is released`() {
        val admin = workspace()
        val (ana, _) = join(admin, role(admin, "Fichas", "customers.read", "customers.manage"), "ana")
        val (reader, _) = join(admin, role(admin, "Lectura", "customers.read"), "luis")
        val id = customer(admin)["customer"].text("id")
        val lock = ana.lock("customer" to id).ok(201).single()
        assertEquals("RECORD", lock.text("kind")); assertEquals("customer", lock.text("service")); assertEquals("Rosa Vera", lock.text("label"))

        admin.rename(id, "Rosa V.", 1).let { assertEquals(409, it.status); assertTrue("revisión legal" in it.body.text("message")) }
        assertEquals(409, admin.lock("customer" to id).status)
        assertEquals(false, admin.get("/api/v1/locks/state?type=customer&id=$id").ok()["mine"].booleanValue())
        ana.rename(id, "Rosa Vera M.", 1).ok()
        assertEquals(403, reader.lock("customer" to id).status, "quien no puede editar no puede bloquear")
        assertEquals(404, ana.lock("customer" to UUID.randomUUID().toString()).status)
        assertEquals(400, ana.lock("factura" to id).status)

        assertEquals(409, ana.post("/api/v1/locks/${lock.text("id")}/release", mapOf("fence" to lock["fence"].longValue() - 1)).status, "un número viejo no vale")
        assertEquals(404, admin.post("/api/v1/locks/${lock.text("id")}/release", mapOf("fence" to lock["fence"].longValue())).status)
        assertEquals(1, ana.post("/api/v1/locks/${lock.text("id")}/renewal", mapOf("fence" to lock["fence"].longValue(), "minutes" to 30)).ok()["renewals"].intValue())
        ana.post("/api/v1/locks/${lock.text("id")}/release", mapOf("fence" to lock["fence"].longValue())).ok(204)
        admin.rename(id, "Rosa V.", 2).ok()
        assertEquals(listOf("ACQUIRED", "RENEWED", "RELEASED"), admin.get("/api/v1/locks/${lock.text("id")}").ok()["history"].toList().map { it.text("action") })
    }

    @Test fun `several resources are taken together or not at all, and never block each other`() {
        val admin = workspace()
        val (ana, _) = join(admin, adminRole(admin), "ana")
        val (a, b, c) = List(3) { customer(admin, "Cliente $it")["customer"].text("id") }
        ana.lock("customer" to b).ok(201)
        assertEquals(409, admin.lock("customer" to a, "customer" to b, "customer" to c).status)
        assertEquals(1, admin.get("/api/v1/locks").ok().size(), "lo que alcanzó a tomar se deshizo")
        assertEquals(2, ana.lock("customer" to c, "customer" to b).ok(201).size())

        // Pedidos cruzados a la vez: uno gana y el otro recibe respuesta, sin esperas mutuas.
        repeat(5) {
            val answers = listOf(admin to arrayOf("setting" to "platform.locale", "setting" to "platform.timezone"), ana to arrayOf("setting" to "platform.timezone", "setting" to "platform.locale"))
                .map { (who, what) -> java.util.concurrent.CompletableFuture.supplyAsync { who to who.lock(*what) } }.map { it.get() }
            assertEquals(listOf(201, 409), answers.map { it.second.status }.sorted())
            val (winner, reply) = answers.first { it.second.status == 201 }
            reply.body.toList().forEach { winner.post("/api/v1/locks/${it.text("id")}/release", mapOf("fence" to it["fence"].longValue())).ok(204) }
        }
    }

    @Test fun `an expired lock stops protecting at once and is closed by the sweep`() {
        val admin = workspace()
        val (ana, _) = join(admin, adminRole(admin), "ana")
        val id = customer(admin)["customer"].text("id")
        val lock = ana.lock("customer" to id).ok(201).single()
        age(lock.text("id"))
        admin.rename(id, "Rosa V.", 1).ok()
        assertEquals(409, ana.post("/api/v1/locks/${lock.text("id")}/renewal", mapOf("fence" to lock["fence"].longValue())).status)
        runBlocking { guard.sweep() }
        assertEquals("EXPIRED", admin.get("/api/v1/locks/${lock.text("id")}").ok()["lock"].text("status"))
        assertTrue(admin.lock("customer" to id).ok(201).single()["fence"].longValue() > lock["fence"].longValue())
        assertEquals(1, admin.get("/api/v1/locks/totals").ok()["expired"].intValue())
    }

    @Test fun `a supervisor can force a release and it leaves a trace`() {
        val admin = workspace()
        val (ana, _) = join(admin, role(admin, "Fichas", "customers.read", "customers.manage"), "ana")
        val id = customer(admin)["customer"].text("id")
        val lock = ana.lock("customer" to id).ok(201).single()
        assertEquals(403, ana.post("/api/v1/locks/${lock.text("id")}/forced-release", mapOf("reason" to "x")).status)
        assertEquals(400, admin.post("/api/v1/locks/${lock.text("id")}/forced-release", mapOf("reason" to " ")).status)
        assertEquals("FORCED", admin.post("/api/v1/locks/${lock.text("id")}/forced-release", mapOf("reason" to "Ana salió de vacaciones")).ok().text("status"))
        assertEquals(409, ana.post("/api/v1/locks/${lock.text("id")}/release", mapOf("fence" to lock["fence"].longValue())).status)
        assertTrue("lock.forced" in actions(admin))
        assertEquals(listOf("lock.forced"), admin.get("/api/v1/security/alerts").ok().toList().map { it.text("kind") })
        TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().use { it.execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)") }
            assertFailsWith<java.sql.SQLException> { c.createStatement().use { it.executeUpdate("UPDATE resource_lock SET status = 'HELD', ended_at = NULL WHERE id = '${lock.text("id")}'") } }
            assertFailsWith<java.sql.SQLException> { c.createStatement().use { it.executeUpdate("DELETE FROM lock_event") } }
        }
        assertEquals(404, workspace().get("/api/v1/locks/${lock.text("id")}").status)
    }

    @Test fun `a process runs in one server and a slow one cannot write after losing its turn`() = runBlocking<Unit> {
        val admin = workspace()
        val space = admin.organization
        val started = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
        val slow = async(kotlinx.coroutines.Dispatchers.Default) {
            runCatching { locks.exclusively(space, "prueba.lenta", "prueba", Duration.ofMinutes(5)) { lease -> started.complete(Unit); go.await(); tx.inTenant(space) { lease.check() }; "listo" } }
        }
        started.await()
        assertNull(locks.exclusively(space, "prueba.lenta", "prueba", Duration.ofMinutes(5)) { "no" })
        age(admin.get("/api/v1/locks?kind=DISTRIBUTED").ok().single().text("id"))
        assertEquals("sí", locks.exclusively(space, "prueba.lenta", "prueba", Duration.ofMinutes(5)) { "sí" })
        go.complete(Unit)
        assertFailsWith<ConflictException> { slow.await().getOrThrow() }
        assertEquals("lock.process_lost", admin.get("/api/v1/security/alerts").ok().single().text("kind"))
    }

    // ---- incidentes ----
    @Test fun `repeated denials become one alert and an incident with legal deadlines`() {
        val admin = workspace()
        val (curious, _) = join(admin, role(admin, "Agente", "customers.read"), "curioso")
        repeat(21) { assertEquals(403, curious.get("/api/v1/members").status) }
        runBlocking { watch.look(); watch.look() }
        val alert = admin.get("/api/v1/security/alerts").ok().single()
        assertEquals("access.probing", alert.text("kind")); assertEquals(2, alert["times"].intValue())

        val known = Instant.parse("2026-12-23T15:00:00Z").coerceAtMost(Instant.now())
        val plan = mapOf("title" to "Fuga de listado", "description" to "Se descargó un listado de clientes.", "severity" to "HIGH", "knownAt" to known.toString(), "personalData" to true, "riskToPeople" to true, "affected" to 120)
        admin.post("/api/v1/operations/holidays", mapOf("day" to "2026-12-25", "name" to "Navidad"))
        val opened = admin.post("/api/v1/security/incidents", mapOf("plan" to plan, "alertIds" to listOf(alert.text("id")))).ok(201)
        val id = opened["incident"].text("id")
        assertEquals(1, opened["incident"]["number"].intValue())
        assertEquals(0, admin.get("/api/v1/security/alerts").ok().size())
        fun version() = admin.get("/api/v1/security/incidents/$id").ok()["incident"]["version"].longValue()
        assertEquals(400, admin.post("/api/v1/security/incidents/$id/closing", mapOf("text" to "Contraseña compartida", "version" to version())).status, "primero se contiene")
        admin.post("/api/v1/security/incidents/$id/containment", mapOf("text" to "Se suspendió el acceso.", "version" to version())).ok()
        assertEquals(400, admin.post("/api/v1/security/incidents/$id/closing", mapOf("text" to "Contraseña compartida", "version" to version())).status, "falta avisar")
        admin.post("/api/v1/security/incidents/$id/notices", mapOf("authorityAt" to Instant.now().toString(), "peopleAt" to Instant.now().toString(), "version" to version())).ok()
        assertEquals("CLOSED", admin.post("/api/v1/security/incidents/$id/closing", mapOf("text" to "Contraseña compartida", "version" to version())).ok()["incident"].text("status"))
        assertEquals(409, admin.post("/api/v1/security/incidents/$id/entries", mapOf("text" to "algo")).status)
        assertEquals(403, curious.get("/api/v1/security/incidents").status)
    }

    @Test fun `legal terms count working days from the next one`() {
        val christmas = setOf(LocalDate.parse("2026-12-25"), LocalDate.parse("2027-01-01"))
        assertEquals(LocalDate.parse("2026-12-31"), workingDays(LocalDate.parse("2026-12-23"), 5, christmas))
        assertEquals(LocalDate.parse("2027-01-05"), workingDays(LocalDate.parse("2026-12-30"), 3, christmas))
    }

    private fun age(lockId: String) = TestDatabase.connect(TestDatabase.MIGRATOR).use { c ->
        c.createStatement().use { it.execute("SET app.tenant_id = '00000000-0000-0000-0000-000000000000'") }
        // El dueño del esquema también está sujeto a RLS: hay que decirle el espacio.
        val tenant = c.createStatement().use { s -> s.executeQuery("SELECT tenant_id FROM resource_lock WHERE id = '$lockId'").let { it.next(); it.getString(1) } }
        c.createStatement().use { it.execute("SET app.tenant_id = '$tenant'"); assertEquals(1, it.executeUpdate("UPDATE resource_lock SET acquired_at = acquired_at - interval '1 hour', expires_at = now() - interval '1 second' WHERE id = '$lockId'")) }
    }
}
