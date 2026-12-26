package org.stuvvion.cx

import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.reactor.asFlux
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.web.reactive.socket.CloseStatus
import org.springframework.web.reactive.socket.WebSocketSession
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SecureIT
import org.stuvvion.cx.support.TestDatabase
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import tools.jackson.databind.JsonNode

/** El tiempo real contra un servidor de verdad: un WebSocket no se puede probar en memoria. */
@Tag("integration")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["cx.telephony.sweep-interval=1h", "cx.telephony.dialer-interval=1h", "cx.omnichannel.delivery-interval=100ms", "cx.omnichannel.sweep-interval=1h", "cx.ingestion.workers=0", "cx.omnichannel.simulator=true"],
)
class RealtimeIT : SecureIT() {
    @LocalServerPort var port = 0
    private val cc = "/api/v1/contact-center"
    private val opened = mutableListOf<Line>()

    private inner class Line {
        val received = LinkedBlockingQueue<JsonNode>()
        private val out = Sinks.many().unicast().onBackpressureBuffer<String>()
        private val closed = Sinks.one<CloseStatus>()
        private val connection = ReactorNettyWebSocketClient().execute(URI("ws://127.0.0.1:$port/api/v1/realtime")) { s: WebSocketSession ->
            s.closeStatus().subscribe { closed.tryEmitValue(it) }
            s.send(out.asFlux().map(s::textMessage)).and(s.receive().doOnNext { received.add(JSON.readTree(it.payloadAsText)) }.then())
        }.onErrorComplete().subscribe()

        init { opened += this }
        fun say(vararg fields: Pair<String, Any?>) { out.tryEmitNext(JSON.writeValueAsString(mapOf(*fields))).orThrow() }
        fun close() = connection.dispose()
        fun status(): Int? = closed.asMono().timeout(Duration.ofSeconds(15), Mono.empty()).block()?.code
        fun next(seconds: Long = 10): JsonNode? = received.poll(seconds, TimeUnit.SECONDS)
        /** Lo siguiente de [topic] que cumple [condition]; ignora lo demás. */
        fun view(topic: String, seconds: Long = 10, condition: (JsonNode) -> Boolean = { true }): JsonNode {
            val until = System.nanoTime() + seconds * 1_000_000_000
            while (System.nanoTime() < until) next(1)?.let { if (it.text("type") == "view" && it.text("topic") == topic && condition(it["body"])) return it["body"] }
            error("no llegó $topic")
        }
    }

    private fun line(who: Person, vararg topics: String, token: String = FakeManagement.token(who)) = Line().apply {
        say("type" to "auth", "token" to token)
        assertEquals("ready", next()?.text("type"))
        if (topics.isNotEmpty()) say("type" to "watch", "topics" to topics.toList())
    }

    @AfterEach fun hangUp() = opened.forEach { it.close() }

    private inner class Center(agents: Int = 1) {
        val admin = workspace()
        val people = role(admin, "Agente", "contact.agent", "customers.read").let { role -> List(agents) { join(admin, role) } }
        val agent = people[0].first
        val roots: List<String>
        val queue: String
        init {
            admin.post("$cc/suggested").ok(204)
            queue = admin.post("$cc/queues", mapOf("name" to "Atención", "skills" to emptyList<String>(), "agentIds" to people.map { it.second })).ok(201).text("id")
            roots = admin.get("$cc/dispositions").ok().toList().filter { it["plan"]["parentId"].isNull }.map { it.text("id") }
        }
        fun inbound(): String {
            val plan = mapOf(
                "name" to "Atención", "direction" to "INBOUND", "purpose" to "SERVICE", "queueId" to queue, "dispositionIds" to roots, "days" to (1..7).toList(), "opensAt" to "00:00", "closesAt" to "23:59:59", "script" to "Hola",
            )
            val id = admin.post("$cc/campaigns", mapOf("code" to "ATE", "plan" to plan)).ok(201).text("id")
            admin.post("$cc/campaigns/$id/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
            return id
        }
        fun call(campaign: String) = admin.post("$cc/campaigns/$campaign/waiting", mapOf("phone" to "0991234567")).ok(201)
        fun channel() = admin.post(
            "/api/v1/omnichannel/channels",
            mapOf("kind" to "WHATSAPP", "plan" to mapOf("name" to "WhatsApp", "provider" to "simulated", "queueId" to queue), "secret" to "clave-de-prueba-larga-0123456789"),
        ).ok(201)["channel"].text("id")
        fun arrives(channel: String, text: String) = admin.post("/api/v1/omnichannel/channels/$channel/simulate", mapOf("from" to "0991234567", "name" to "Ana", "text" to text)).ok().text("conversationId")
    }

    private fun Person.state(state: String) = put("$cc/desk/state", mapOf("state" to state)).ok()

    @Test fun `a waiting call reaches the desk without asking for it`() {
        val c = Center()
        val campaign = c.inbound()
        val line = line(c.agent, "DESK")
        assertEquals("OFFLINE", line.view("DESK").text("state"))
        c.agent.state("AVAILABLE")
        line.view("DESK") { it.text("state") == "AVAILABLE" }
        Thread.sleep(400) // que esté esperando un aviso, no leyendo
        val before = Instant.now()
        c.call(campaign)
        val offered = line.view("DESK") { it.text("state") == "RINGING" }
        // Sin aviso habría tardado hasta 5 s.
        assertTrue(Duration.between(before, Instant.now()) < Duration.ofSeconds(3))
        val id = offered["work"]["interaction"].text("id")
        c.agent.post("$cc/desk/calls/$id/start").ok()
        line.view("DESK") { it.text("state") == "ON_CALL" }
    }

    @Test fun `supervision sees changes and only who may supervise`() {
        val c = Center()
        val watching = line(c.admin, "SUPERVISION")
        assertEquals(0, watching.view("SUPERVISION")["agents"].size())
        c.agent.state("AVAILABLE")
        watching.view("SUPERVISION") { it["agents"].size() == 1 }
        val refused = line(c.agent, "SUPERVISION").next()!!
        assertEquals(listOf("error", "SUPERVISION", "forbidden"), listOf("type", "topic", "code").map { refused.text(it) })
        assertEquals(403, refused["status"].intValue())
    }

    @Test fun `messages reach the inbox, the open conversation and nobody else`() {
        val c = Center(2)
        val other = Center()
        val channel = c.channel()
        c.agent.state("AVAILABLE")
        val stranger = line(other.agent, "INBOX").also { it.view("INBOX") }
        val line = line(c.agent, "INBOX")
        line.view("INBOX")
        val colleague = line(c.people[1].first, "INBOX").also { it.view("INBOX") }
        val id = c.arrives(channel, "Hola")
        line.view("INBOX") { b -> b["mine"].any { it["conversation"].text("id") == id } }
        line.say("type" to "watch", "topics" to listOf("INBOX", "CONVERSATION:$id"))
        line.view("CONVERSATION:$id")
        c.arrives(channel, "¿Hay alguien?")
        line.view("CONVERSATION:$id") { b -> b["messages"].last()["message"].text("body") == "¿Hay alguien?" }
        // Contestar cambia el estado del envío cuando el proveedor lo acepta: también llega.
        c.agent.post("/api/v1/omnichannel/conversations/$id/messages", mapOf("text" to "Buenas")).ok()
        line.view("CONVERSATION:$id") { b -> b["messages"].last()["message"].let { it.text("body") == "Buenas" && it.text("status") in setOf("SENT", "DELIVERED") } }
        // Si pasa a otra persona, la ve quien la recibe y la deja de ver quien la tenía.
        c.admin.post("/api/v1/omnichannel/conversations/$id/transfer", mapOf("memberId" to c.people[1].second, "reason" to "Turno")).also { assertTrue(it.status in 200..204, it.body.toString()) }
        colleague.view("INBOX") { it["mine"].size() == 1 }
        line.view("INBOX") { it["mine"].size() == 0 }
        assertNull(stranger.next(1))
        val outsider = line(other.agent, "CONVERSATION:$id").next()!!
        assertEquals(listOf("error", "not_found"), listOf("type", "code").map { outsider.text(it) })
    }

    @Test fun `a change made by another replica also arrives`() {
        val c = Center()
        val line = line(c.agent, "DESK")
        line.view("DESK")
        val member = c.people[0].second
        // La otra réplica escribe en la base y avisa con NOTIFY.
        TestDatabase.connect(TestDatabase.APP).use { db ->
            db.createStatement().execute("SELECT set_config('app.tenant_id', '${c.admin.organization}', false)")
            val tenant = db.createStatement().executeQuery("SELECT tenant_id FROM contact_agent WHERE member_id = '$member'").let { it.next(); it.getString(1) }
            db.createStatement().executeUpdate("UPDATE contact_agent SET state = 'AVAILABLE', since = now() WHERE member_id = '$member'")
            assertNull(line.next(2))
            db.createStatement().execute("SELECT pg_notify('cx_realtime', E'otra\\n$tenant DESK $member -')")
        }
        assertEquals("AVAILABLE", line.view("DESK", 3).text("state"))
    }

    @Test fun `a notice reaches its person at once and nobody else`() {
        val admin = workspace()
        val (ana, anaId) = join(admin, role(admin, "Operación", "tasks.work"), "ana")
        val queue = admin.post("/api/v1/operations/queues", mapOf("name" to "Trámites", "memberIds" to listOf(anaId))).ok(201).text("id")
        val hers = line(ana, "NOTICES")
        assertEquals(0, hers.view("NOTICES")["unread"].intValue())
        val his = line(admin, "NOTICES").also { it.view("NOTICES") }
        admin.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "Llamar a Rosa", "assigneeId" to anaId)).ok(201)
        val board = hers.view("NOTICES") { it["unread"].intValue() == 1 }
        assertTrue("Llamar a Rosa" in board["notices"][0].text("text"))
        // Leerlo en otro equipo lo quita también aquí.
        ana.post("/api/v1/notices/read", mapOf("upTo" to board["notices"][0]["seq"].longValue())).ok(204)
        hers.view("NOTICES") { it["unread"].intValue() == 0 }
        assertNull(his.next(1))
    }

    @Test fun `a ping gets an answer, so the application knows the network is alive`() {
        val line = line(workspace())
        line.say("type" to "ping")
        assertEquals("pong", line.next()?.text("type"))
    }

    @Test fun `a connection without a valid token does not last`() {
        val c = Center()
        val invalid = Line().apply { say("type" to "auth", "token" to "no") }
        assertEquals(4401, invalid.status())
        val early = Line().apply { say("type" to "watch", "topics" to listOf("DESK")) }
        assertEquals(4401, early.status())
        assertEquals(0, early.received.size)
        // Renovar vale para la misma persona, no para otra.
        val line = line(c.agent)
        line.say("type" to "auth", "token" to FakeManagement.token(c.agent, expires = Instant.now().plusSeconds(900)))
        assertEquals("ready", line.next()?.text("type"))
        line.say("type" to "auth", "token" to FakeManagement.token(c.admin))
        assertEquals(4401, line.status())
        // Quien nunca se identifica. Varias a la vez: la carrera que perdía el código solo aparecía a veces.
        assertEquals(List(40) { 4401 }, List(40) { Line() }.map { it.status() })
    }

    @Test fun `the second step and the access rules also hold here`() {
        val c = Center()
        c.admin.activateSecondStep()
        line(c.admin, "SUPERVISION").view("SUPERVISION")
        val stolen = line(c.admin.copy(session = UUID.randomUUID()), "SUPERVISION").next()!!
        assertEquals(listOf("error", "mfa_required"), listOf("type", "code").map { stolen.text(it) })

        val line = line(c.agent, "DESK").also { it.view("DESK") }
        c.admin.post("/api/v1/security/access-rules", mapOf("name" to "Solo oficina", "plan" to mapOf("permissions" to listOf("contact.agent"), "networks" to listOf("203.0.113.0/24")))).ok(201)
        line.say("type" to "refresh", "topic" to "DESK")
        val outside = line.next()!!
        assertEquals(listOf("error", "forbidden"), listOf("type", "code").map { outside.text(it) }, "también en una conexión ya abierta")
        assertTrue("redes autorizadas" in outside.text("message"))
    }
}
