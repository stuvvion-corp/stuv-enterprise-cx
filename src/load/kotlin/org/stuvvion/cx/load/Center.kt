package org.stuvvion.cx.load

import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.reactor.awaitSingle
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.Person
import reactor.core.publisher.Mono
import reactor.netty.ByteBufMono
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class Reply(val status: Int, val body: JsonNode)

/** Una persona con su sesión. Cada una usa su propia conexión, como un navegador. */
class Session(private val url: String, private val measures: Measures, person: Person) {
    private val token = "Bearer " + FakeManagement.token(person, expires = Instant.now() + Duration.ofHours(6))

    /** Apunta en [measures], con el nombre [name], cuánto tardó y si falló. 0 = no hubo respuesta. */
    suspend fun call(name: String, method: String, path: String, body: Any? = null): Reply {
        val start = System.nanoTime()
        val reply = try {
            HTTP.headers { it.set("Authorization", token).set("Content-Type", "application/json") }.request(io.netty.handler.codec.http.HttpMethod.valueOf(method)).uri(url + path)
                .send(if (body == null) ByteBufMono.empty() else ByteBufMono.fromString(Mono.just(JSON.writeValueAsString(body))))
                .responseSingle { response, content -> content.asString().defaultIfEmpty("").map { Reply(response.status().code(), if (it.isBlank()) JSON.createObjectNode() else JSON.readTree(it)) } }.awaitSingle()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Reply(0, JSON.createObjectNode().put("message", e.javaClass.simpleName))
        }
        measures.time(name, (System.nanoTime() - start) / 1000)
        if (reply.status !in 200..299) measures.count("error $name ${reply.status}")
        return reply
    }

    suspend fun get(path: String) = done(call("setup", "GET", path), path)
    suspend fun post(path: String, body: Any? = null) = done(call("setup", "POST", path, body), path)
    private fun done(reply: Reply, path: String) = reply.body.also { check(reply.status in 200..299) { "$path: ${reply.status} ${reply.body}" } }

    companion object {
        val JSON: JsonMapper = JsonMapper.builder().build()
        private val HTTP = HttpClient.create(ConnectionProvider.builder("carga").maxConnections(20_000).pendingAcquireMaxCount(-1).build()).responseTimeout(Duration.ofSeconds(60))
    }
}

fun JsonNode.id(field: String = "id"): String = this[field].stringValue()

/** Un espacio con una cola, una campaña de salida, [agents] personas y [customers] clientes con permiso para que les llamen. */
class Center(private val lab: Lab, private val measures: Measures, val tenant: UUID, private val agents: Int, private val customers: Int) {
    private val owner = Person(tenant, "duena@carga.example", "OWNER")
    val admin = Session(lab.url, measures, owner)
    lateinit var members: List<Pair<UUID, Session>>
        private set
    lateinit var dispositions: Map<String, String>
        private set
    private lateinit var queue: String

    suspend fun prepare() {
        admin.post("/api/v1/tenant")
        val role = admin.post("/api/v1/roles", mapOf("name" to "Agente", "permissions" to listOf("contact.agent", "customers.read"))).id()
        // Personas y clientes van directos a la base, con el rol de la aplicación y sus mismas restricciones: por la API se tardaría más en preparar que en medir.
        lab.sql { c ->
            c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false), set_config('statement_timeout', '0', false)")
            for (statement in seed(role)) c.createStatement().execute(statement)
        }
        val people = lab.sql { c ->
            c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
            c.createStatement().executeQuery("SELECT id, subject, email FROM member WHERE email LIKE 'agente%' ORDER BY email").use { r ->
                generateSequence { if (r.next()) Triple(r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java), r.getString(3)) else null }.toList()
            }
        }
        members = people.map { (id, subject, email) -> id to Session(lab.url, measures, Person(tenant, email, id = subject)) }
        lab.sql("postgres") { it.createStatement().execute("ANALYZE") }
        admin.post("$CC/suggested")
        queue = admin.post("$CC/queues", mapOf("name" to "Ventas", "agentIds" to people.map { it.first })).id()
        dispositions = admin.get("$CC/dispositions").toList().associate { it["plan"].id("name") to it.id() }
    }

    private fun seed(role: String) = listOf(
        """INSERT INTO member (id, tenant_id, email, display_name, subject, status, created_at, activated_at)
           SELECT gen_random_uuid(), '$tenant', 'agente' || lpad(n::text, 5, '0') || '@carga.example', 'Agente ' || n, gen_random_uuid(), 'ACTIVE', now(), now() FROM generate_series(1, $agents) n""",
        "INSERT INTO member_role (tenant_id, member_id, role_id) SELECT tenant_id, id, '$role' FROM member WHERE email LIKE 'agente%'",
        """INSERT INTO customer (id, tenant_id, kind, name, created_at, created_by)
           SELECT gen_random_uuid(), '$tenant', 'PERSON', 'Cliente ' || lpad(n::text, 7, '0'), now(), 'carga' FROM generate_series(1, $customers) n""",
        """INSERT INTO customer_contact (id, tenant_id, customer_id, type, value, label, active)
           SELECT gen_random_uuid(), tenant_id, id, 'PHONE', '+59399' || right(name, 7), 'Principal', true FROM customer""",
        """INSERT INTO consent_event (tenant_id, customer_id, channel, purpose, granted, evidence, occurred_at, recorded_by)
           SELECT tenant_id, id, 'VOICE', 'SALES', true, 'Prueba de carga', now(), 'carga' FROM customer""",
    )

    /** Campaña de salida activa, con todos los clientes en su base. */
    suspend fun campaign(vararg extra: Pair<String, Any?>): String {
        val plan = mapOf(
            "name" to "Carga", "direction" to "OUTBOUND", "purpose" to "SALES", "queueId" to queue, "dispositionIds" to CLOSINGS.map(dispositions::getValue), "days" to (1..7).toList(),
            "opensAt" to "00:00", "closesAt" to "23:59:59", "script" to "Buenos días",
        ) + extra
        val id = admin.post("$CC/campaigns", mapOf("code" to "CARGA", "plan" to plan)).id()
        val everyone = admin.post("/api/v1/segments", mapOf("name" to "Todos", "criteria" to emptyMap<String, Any>())).id()
        val start = System.nanoTime()
        val loaded = admin.post("$CC/campaigns/$id/contacts", mapOf("segmentId" to everyone))
        println("Base de ${loaded["added"]} clientes cargada por la API en ${(System.nanoTime() - start) / 1_000_000} ms")
        lab.sql("postgres") { it.createStatement().execute("ANALYZE") }
        admin.post("$CC/campaigns/$id/status", mapOf("status" to "ACTIVE", "version" to 1))
        return id
    }

    /** Un carrier con una troncal, un número y una ruta. */
    suspend fun trunk(host: String) {
        val carrier = admin.post("$PHONES/carriers", mapOf("plan" to mapOf("name" to "Simulado"))).id()
        val trunk = admin.post("$PHONES/trunks", mapOf("plan" to mapOf("carrierId" to carrier, "name" to "Principal", "host" to host, "maxCalls" to 10_000)))["trunk"].id()
        val number = admin.post("$PHONES/numbers", mapOf("plan" to mapOf("phone" to "+59322000000", "trunkId" to trunk))).id()
        admin.post("$PHONES/routes", mapOf("plan" to mapOf("name" to "Salida", "trunkIds" to listOf(trunk), "numberId" to number)))
    }

    companion object {
        const val CC = "/api/v1/contact-center"
        const val PHONES = "/api/v1/telephony"
        val CLOSINGS = listOf("Venta", "No contesta")
    }
}
