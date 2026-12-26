package org.stuvvion.cx

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.FakeApi
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.FakeNode
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import org.stuvvion.cx.telecom.application.RecordingSealer
import tools.jackson.databind.JsonNode

/** Fase 5: telefonía propia, con un nodo de mentira que habla el protocolo real. */
@Tag("integration")
class TelephonyIT : HttpIT() {
    private val phones = "/api/v1/telephony"
    private val cc = "/api/v1/contact-center"

    /** Espacio con un carrier, dos troncales, un número, una ruta y [agents] personas en una cola. */
    private inner class Center(agents: Int = 1) {
        val admin = workspace()
        val people = role(admin, "Agente", "contact.agent", "customers.read").let { role -> List(agents) { join(admin, role) } }
        val agent = people[0].first
        val queue: String
        val dispositions: Map<String, String>
        val own = "+5932" + serial.incrementAndGet()
        val carrier = admin.post("$phones/carriers", mapOf("plan" to mapOf("name" to "Carrier A"))).ok(201).text("id")
        val first = trunk("Principal", "203.0.113.10")
        val second = trunk("Respaldo", "203.0.113.20")
        val number = admin.post("$phones/numbers", mapOf("plan" to mapOf("phone" to own, "trunkId" to first))).ok(201).text("id")
        val route = admin.post("$phones/routes", mapOf("plan" to mapOf("name" to "Salida", "trunkIds" to listOf(first, second), "numberId" to number))).ok(201).text("id")
        init {
            admin.post("$cc/suggested").ok(204)
            queue = admin.post("$cc/queues", mapOf("name" to "Ventas", "skills" to emptyList<String>(), "agentIds" to people.map { it.second })).ok(201).text("id")
            dispositions = admin.get("$cc/dispositions").ok().toList().associate { it["plan"].text("name") to it.text("id") }
        }

        fun trunk(name: String, host: String, vararg extra: Pair<String, Any?>) = admin.post("$phones/trunks", mapOf("plan" to mapOf("carrierId" to carrier, "name" to name, "host" to host) + extra)).ok(201)["trunk"].text("id")

        fun campaign(code: String, vararg extra: Pair<String, Any?>): String {
            val plan = mapOf(
                "name" to code, "direction" to "OUTBOUND", "purpose" to "SALES", "queueId" to queue, "days" to (1..7).toList(), "opensAt" to "00:00", "closesAt" to "23:59:59",
                "dispositionIds" to admin.get("$cc/dispositions").ok().toList().filter { it["plan"]["parentId"].isNull }.map { it.text("id") },
            ) + extra
            val id = admin.post("$cc/campaigns", mapOf("code" to code, "plan" to plan)).ok(201).text("id")
            admin.post("$cc/campaigns/$id/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
            return id
        }

        /** Campaña de salida con [customers] contactos. */
        fun outbound(customers: Int = 1, vararg extra: Pair<String, Any?>): String {
            repeat(customers) {
                val id = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Cliente $it", "phone" to "+59399${serial.incrementAndGet()}")).ok(201)["customer"].text("id")
                admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "VOICE", "purpose" to "SALES", "granted" to true, "evidence" to "Formulario")).ok()
            }
            val campaign = campaign("SAL", *extra)
            val segment = admin.post("/api/v1/segments", mapOf("name" to "Todos", "criteria" to emptyMap<String, Any>())).ok(201).text("id")
            assertEquals(customers, admin.post("$cc/campaigns/$campaign/contacts", mapOf("segmentId" to segment)).ok()["added"].intValue())
            return campaign
        }

        fun inbound(code: String = "ENT") = campaign(code, "direction" to "INBOUND", "purpose" to "SERVICE")
        fun answersOn(campaign: String) = admin.put("$phones/numbers/$number", mapOf("plan" to mapOf("phone" to own, "trunkId" to first, "campaignId" to campaign), "version" to 1)).ok()

        /** Abre la línea de la persona [index] y espera a que CX la vea. */
        fun connect(index: Int = 0): UUID {
            val (person, id) = people[index]
            return line(admin, person, id)
        }

        /** La agente acepta lo que se le ofrece; devuelve la interacción y el canal del cliente. */
        fun start(): Pair<String, UUID> {
            val id = agent.offered()
            agent.post("$cc/desk/calls/$id/start").ok()
            return id to channel(first)
        }
        fun attempts() = admin.get("$phones/attempts").ok().toList()
    }

    private fun line(admin: Person, person: Person, memberId: String): UUID {
        eventually("el nodo conectado") { person.get("$phones/phone").ok()["available"].booleanValue().takeIf { it } }
        val channel = UUID.randomUUID()
        FakeNode.event("CHANNEL_PARK", channel, "variable_cx_role" to "line", "variable_cx_tenant" to "${admin.organization}", "variable_cx_member" to memberId)
        eventually("la línea") { person.get("$phones/phone").ok()["line"].takeIf { !it.isNull } }
        return channel
    }

    private fun Person.available() = put("$cc/desk/state", mapOf("state" to "AVAILABLE")).ok()
    private fun Person.sync() = post("$cc/desk/sync").ok()
    private fun Person.offered(): String = eventually("una llamada ofrecida") { sync()["work"].takeIf { !it.isNull } }["interaction"].text("id")
    private fun Person.until(state: String): JsonNode = eventually("el estado $state") { sync().takeIf { it.text("state") == state } }

    private fun channel(trunk: String) = UUID.fromString(FakeNode.order("originate", "gateway/$trunk.").substringAfter("origination_uuid=").substringBefore(','))
    private fun answer(channel: UUID) = FakeNode.event("CHANNEL_PARK", channel, "variable_cx_out" to "true")
    private fun hangup(channel: UUID, cause: String = "NORMAL_CLEARING", status: Int? = null) =
        FakeNode.event("CHANNEL_HANGUP_COMPLETE", channel, "Hangup-Cause" to cause, *listOfNotNull(status?.let { "variable_sip_term_status" to "$it" }).toTypedArray())
    private fun arrive(dialed: String, from: String = "0991112222", ip: String = "203.0.113.10") = UUID.randomUUID().also {
        FakeNode.event("CHANNEL_PARK", it, "variable_cx_role" to "customer", "Caller-Destination-Number" to dialed, "Caller-Caller-ID-Number" to from, "variable_sip_network_ip" to ip)
    }
    private fun nodeAsks(path: String, key: String? = NODE_KEY): Pair<Int, String> {
        val request = http.get().uri("/internal/telephony/$path")
        key?.let { request.header("X-Cx-Node-Key", it) }
        return request.exchange().expectBody(String::class.java).returnResult().let { it.status.value() to it.responseBody.orEmpty() }
    }

    // ---- configuración ----
    @Test fun `carrier configuration is versioned, audited and never gives the password back`() {
        val c = Center()
        val plan = mapOf("carrierId" to c.carrier, "name" to "Con clave", "host" to "sip.carrier.example", "username" to "cuenta", "registers" to true)
        val made = c.admin.post("$phones/trunks", mapOf("plan" to plan, "secret" to "s3creta<&>")).ok(201)
        val id = made["trunk"].text("id")
        assertTrue(made["hasSecret"].booleanValue())
        for (path in listOf("trunks", "versions/TRUNK/$id")) assertFalse("s3creta" in c.admin.get("$phones/$path").ok().toString())
        assertFalse("s3creta" in c.admin.get("/api/v1/audit-events?limit=200").ok().toString())
        assertContains(nodeAsks("gateways").second, """<gateway name="$id.1">""")
        assertContains(nodeAsks("gateways").second, "s3creta&lt;&amp;&gt;")

        c.admin.put("$phones/trunks/$id", mapOf("plan" to plan + ("maxCalls" to 3), "version" to 1)).ok()
        FakeNode.order("killgw $id.1")
        c.admin.put("$phones/trunks/$id", mapOf("plan" to plan, "version" to 1)).ok(409)
        assertContains(nodeAsks("gateways").second, "s3creta") // cambiar el plan no pierde la contraseña
        assertEquals(2, c.admin.get("$phones/versions/TRUNK/$id").ok().size())
        assertTrue(actions(c.admin).containsAll(listOf("telephony_carrier.created", "telephony_trunk.updated", "telephony_trunk.secret_changed", "telephony_number.created", "telephony_route.created")))

        c.admin.post("$phones/trunks", mapOf("plan" to plan + ("host" to "127.0.0.1"))).ok(400)
        c.admin.put("$phones/numbers/${c.number}", mapOf("plan" to mapOf("phone" to c.own, "trunkId" to c.first, "active" to false), "version" to 1)).ok(409) // una ruta lo usa
        c.admin.put("$phones/numbers/${c.number}", mapOf("plan" to mapOf("phone" to c.own, "trunkId" to c.first, "campaignId" to c.outbound()), "version" to 1)).ok(400)
        c.admin.put("$phones/trunks/$id", mapOf("plan" to plan + ("active" to false), "version" to 2)).ok()
        assertFalse(id in nodeAsks("gateways").second)
    }

    @Test fun `one workspace never sees or uses the telephony of another`() {
        val a = Center()
        val b = Center()
        for (path in listOf("carriers", "trunks", "numbers", "routes", "overview")) assertFalse(a.first in b.admin.get("$phones/$path").ok().toString() || a.carrier in b.admin.get("$phones/$path").ok().toString(), path)
        b.admin.get("$phones/versions/TRUNK/${a.first}").ok(404)
        b.admin.post("$phones/trunks/${a.first}/test", mapOf("phone" to "+593991234567")).ok(404)
        b.admin.post("$phones/numbers", mapOf("plan" to mapOf("phone" to a.own, "trunkId" to b.first))).ok(409)
        b.admin.post("$phones/routes", mapOf("plan" to mapOf("name" to "Ajena", "trunkIds" to listOf(a.first), "numberId" to b.number))).ok(400)
        TestDatabase.connect(TestDatabase.APP).use { db ->
            for (table in listOf("telecom_carrier", "telecom_trunk", "telecom_number", "telecom_route", "telecom_config_version", "telecom_call", "telecom_line", "telecom_device", "telecom_menu", "telecom_schedule", "telecom_audio")) {
                assertEquals(0, db.createStatement().executeQuery("SELECT count(*) FROM $table").use { it.next(); it.getInt(1) }, table)
            }
        }
        a.agent.get("$phones/trunks").ok(403)
        a.admin.let { role(it, "Lee telefonía", "telephony.read") }.let { join(a.admin, it, "lectura").first }.run {
            get("$phones/trunks").ok()
            post("$phones/carriers", mapOf("plan" to mapOf("name" to "X"))).ok(403)
            get("$phones/phone").ok(403)
        }
    }

    @Test fun `only the node opens lines, and only for people who may still work`() {
        val c = Center()
        assertEquals(listOf(403, 403), listOf(nodeAsks("gateways", null).first, nodeAsks("gateways", "otra").first))
        eventually("el nodo conectado") { c.agent.get("$phones/phone").ok()["available"].booleanValue().takeIf { it } }
        val ticket = c.agent.post("$phones/phone/ticket").ok()
        assertEquals("wss://voz.example/verto", ticket.text("url"))
        val user = ticket.text("login").substringBefore('@')
        nodeAsks("lines/$user").let { (status, xml) ->
            assertEquals(200, status)
            assertContains(xml, """<param name="password" value="${ticket.text("password")}"/>""")
            assertContains(xml, """<variable name="cx_member" value="${c.people[0].second}"/>""")
        }
        // Alargar la validez cambia la contraseña que se espera; pasado el minuto no vale.
        val parts = user.split('.')
        assertFalse(ticket.text("password") in nodeAsks("lines/${(parts.dropLast(1) + "${parts.last().toLong() + 3600}").joinToString(".")}").second)
        assertEquals(404, nodeAsks("lines/${(parts.dropLast(1) + "1000").joinToString(".")}").first)
        assertEquals(404, nodeAsks("lines/nadie").first)

        val device = c.agent.post("$phones/phone/device").ok(201)
        assertContains(nodeAsks("lines/${device.text("username")}").second, device.text("password"))
        val renewed = c.agent.post("$phones/phone/device").ok(201)
        assertEquals(404, nodeAsks("lines/${device.text("username")}").first)
        c.admin.post("/api/v1/members/${c.people[0].second}/suspension", mapOf("version" to member(c.admin, c.people[0].second)["version"].longValue())).ok()
        assertEquals(404, nodeAsks("lines/${renewed.text("username")}").first)
    }

    // ---- salida ----
    @Test fun `an outbound call is dialed, controlled and finished through the node`() {
        val c = Center()
        c.outbound(1, "recorded" to true)
        val line = c.connect()
        c.agent.available()
        val (id, customer) = c.start()
        assertContains(FakeNode.order("originate", "$customer"), "origination_caller_id_number=${c.own}")
        FakeNode.order("uuid_broadcast $line")
        FakeNode.event("CHANNEL_PROGRESS", customer, "Call-Direction" to "outbound")
        eventually("el timbre") { c.agent.sync()["voice"].takeIf { it.text("state") == "RINGING" } }
        c.agent.put("$cc/desk/calls/$id/hold", mapOf("held" to true)).ok(409) // todavía no contesta
        answer(customer)
        FakeNode.order("uuid_bridge $line $customer")
        val file = FakeNode.order("uuid_record $customer start").substringAfter("/recordings/")
        eventually("la conversación") { c.agent.sync()["voice"].takeIf { it["connected"].booleanValue() && it["recording"].booleanValue() } }

        assertTrue(c.agent.put("$cc/desk/calls/$id/hold", mapOf("held" to true)).ok()["voice"]["held"].booleanValue())
        FakeNode.order("uuid_transfer $customer 'm:^:answer:^set:RECORD_STEREO=true^endless_playback:tone_stream://%(400,3600,440,554);loops=-1")
        c.agent.put("$cc/desk/calls/$id/hold", mapOf("held" to false)).ok()
        c.agent.post("$cc/desk/calls/$id/digits", mapOf("digits" to "12#")).ok()
        FakeNode.order("uuid_send_dtmf $customer 12#")
        c.agent.post("$cc/desk/calls/$id/digits", mapOf("digits" to "1 aleg\n\napi")).ok(400)
        assertFalse(c.agent.put("$cc/desk/calls/$id/recording", mapOf("paused" to true)).ok()["voice"]["recording"].booleanValue())
        FakeNode.order("uuid_record $customer mask")

        // Cuelga el cliente.
        hangup(customer)
        assertEquals("TALKED", c.agent.until("WRAP_UP")["voice"].text("outcome"))
        recording(c, id, customer, file)
        val attempt = c.attempts().single()
        assertEquals("Principal", attempt.text("trunkName"))
        assertFalse(attempt["attempt"]["answeredAt"].isNull)

        // Al eliminar a la persona se borra también su voz del disco.
        c.agent.post("$cc/desk/calls/$id/close", mapOf("dispositionId" to c.dispositions.getValue("No contesta"))).ok()
        val person = c.admin.get("$cc/interactions/$id").ok()["view"]["interaction"]
        assertTrue(Files.exists(recordings.resolve(file)))
        forget(c.admin, person.text("customerId"), person.text("phone").removePrefix("+593"))
        assertFalse(Files.exists(recordings.resolve(file)))
        assertFalse(c.admin.get("$cc/interactions/$id").ok()["recordings"].single()["available"].booleanValue())
    }

    private fun recording(c: Center, id: String, channel: UUID, file: String) {
        Files.createDirectories(recordings.resolve(file).parent)
        Files.write(recordings.resolve(file), byteArrayOf(1, 2, 3))
        FakeNode.event("RECORD_STOP", channel, "Record-File-Path" to "/recordings/$file", "variable_record_seconds" to "12")
        val made = eventually("la grabación") { c.admin.get("$cc/interactions/$id").ok()["recordings"].toList().singleOrNull()?.takeIf { it["available"].booleanValue() } }
        assertEquals(12, made["seconds"].intValue())
        val path = "$cc/interactions/$id/recordings/${made.text("id")}"
        fun listen(who: Person) = http.get().uri(path).header("Authorization", "Bearer ${FakeManagement.token(who)}").exchange().expectBody(ByteArray::class.java).returnResult()
        assertEquals(listOf<Byte>(1, 2, 3), listen(c.admin).responseBody?.toList())
        assertEquals(403, listen(c.agent).status.value())
        // Al terminar queda cifrada en el disco y se oye igual.
        runBlocking { context.getBean(RecordingSealer::class.java).let { it.run(); it.run() } }
        assertEquals("CXV1", Files.readAllBytes(recordings.resolve(file)).decodeToString(0, 4))
        assertEquals(listOf<Byte>(1, 2, 3), listen(c.admin).responseBody?.toList())
        assertContains(actions(c.admin), "recording.listened")
    }

    @Test fun `a broken carrier moves the call to the next one, a busy customer does not`() {
        val c = Center()
        c.outbound(2)
        c.connect()
        c.agent.available()
        val (id, one) = c.start()
        hangup(one, "NORMAL_TEMPORARY_FAILURE", 503)
        val two = channel(c.second)
        assertNotEquals(one, two)
        assertEquals("ON_CALL", c.agent.sync().text("state")) // para quien llama es la misma llamada
        hangup(two, "USER_BUSY", 486)
        assertEquals("BUSY", c.agent.until("WRAP_UP")["voice"].text("outcome"))
        assertEquals(listOf("BUSY", "NO_LINES"), c.attempts().map { it.text("outcome") })
        assertEquals(1, c.admin.get("$phones/attempts?failures=true").ok().size())

        // La principal deja de responder: la siguiente llamada ni la intenta.
        FakeNode.gateways["${c.first}.1"] = false
        eventually("la troncal caída") { c.admin.get("$phones/overview").ok()["trunks"].toList().first { it.text("trunkId") == c.first }["health"].takeIf { it.size() == 1 && !it[0]["up"].booleanValue() } }
        FakeNode.orders.clear()
        c.agent.post("$cc/desk/calls/$id/close", mapOf("dispositionId" to c.dispositions.getValue("No contesta"))).ok()
        val next = c.agent.offered()
        c.agent.post("$cc/desk/calls/$next/start").ok()
        val customer = channel(c.second)
        assertTrue(FakeNode.orders.none { c.first in it })
        c.agent.post("$cc/desk/calls/$next/end").ok()
        FakeNode.order("uuid_kill $customer")
    }

    @Test fun `without a line or a route the call goes on with an external phone`() {
        val c = Center()
        c.outbound()
        c.agent.available()
        val id = c.agent.offered()
        val desk = c.agent.post("$cc/desk/calls/$id/start").ok()
        assertEquals("ON_CALL", desk.text("state"))
        assertTrue(desk["voice"].isNull && desk["work"]["interaction"]["node"].isNull)
        assertTrue(c.attempts().isEmpty())
    }

    // ---- entrada ----
    @Test fun `an incoming call waits, is attended and can be passed to another campaign`() {
        val c = Center()
        c.answersOn(c.inbound())
        val other = c.inbound("OTR")
        val line = c.connect()
        val customer = arrive(c.own.drop(1))
        FakeNode.order("uuid_transfer $customer 'm:^:answer:^set:RECORD_STEREO=true^endless_playback:tone_stream://%(400,3600,440,554);loops=-1")
        c.agent.available()
        val id = c.agent.offered()
        assertEquals("+593991112222", c.agent.sync()["work"]["interaction"].text("phone"))
        assertEquals("ON_CALL", c.agent.post("$cc/desk/calls/$id/start").ok().text("state"))
        FakeNode.order("uuid_bridge $line $customer")

        assertEquals("WRAP_UP", c.agent.post("$cc/desk/calls/$id/transfer", mapOf("campaignId" to other)).ok().text("state"))
        c.agent.post("$cc/desk/calls/$id/close", mapOf("dispositionId" to c.dispositions.getValue("No contesta"))).ok()
        val again = c.agent.offered()
        assertNotEquals(id, again)
        hangup(customer, "ORIGINATOR_CANCEL") // se cansó de esperar
        c.agent.until("AVAILABLE")
        assertEquals("ABANDONED", c.admin.get("$cc/interactions/$again").ok()["view"]["interaction"].text("status"))
    }

    @Test fun `calls from strangers or to unknown numbers are refused`() {
        val c = Center()
        c.answersOn(c.inbound())
        for (channel in listOf(arrive(c.own, ip = "198.51.100.9"), arrive("+593200000000"), arrive("x"))) FakeNode.order("uuid_kill $channel NORMAL_TEMPORARY_FAILURE")
        FakeNode.order("uuid_transfer ${arrive(c.own, from = "anonymous", ip = "203.0.113.20")}") // el respaldo del mismo carrier
    }

    // ---- menús y horarios ----

    private fun upload(who: Person, name: String, content: ByteArray = wav()): Pair<Int, JsonNode?> =
        http.post().uri { it.path("$phones/audios").queryParam("name", name).build() }.header("Authorization", "Bearer ${FakeManagement.token(who)}").contentType(MediaType.APPLICATION_OCTET_STREAM).bodyValue(content)
            .exchange().expectBody(JsonNode::class.java).returnResult().let { it.status.value() to it.responseBody }
    private fun audio(c: Center, name: String) = upload(c.admin, name).let { (status, body) -> assertEquals(201, status, "$body"); body!!.text("id") }
    private fun menu(c: Center, name: String, audio: String, vararg extra: Pair<String, Any?>) = c.admin.post("$phones/menus", mapOf("plan" to mapOf("name" to name, "audioId" to audio) + extra)).ok(201).text("id")
    private fun number(c: Center, version: Int, vararg plan: Pair<String, Any?>) = c.admin.put("$phones/numbers/${c.number}", mapOf("plan" to mapOf("phone" to c.own, "trunkId" to c.first) + plan, "version" to version))
    private fun chose(channel: UUID, step: Int, key: String?) = FakeNode.event("CHANNEL_PARK", channel, "variable_cx_role" to "customer", "variable_cx_step" to "$step", *listOfNotNull(key?.let { "variable_cx_key" to it }).toTypedArray())
    private fun to(kind: String, id: String? = null) = mapOf("kind" to kind, "id" to id)
    private fun ended(c: Center, channel: UUID, outcome: String) {
        hangup(channel)
        val attempt = eventually("el fin de $channel") { c.attempts().find { it["attempt"].text("channel") == "$channel" }?.takeIf { !it["outcome"].isNull } }
        assertEquals(outcome, attempt.text("outcome"))
        assertFalse(attempt["test"].booleanValue())
    }

    @Test fun `the caller goes through the menus to the queue, a message or the end`() {
        val c = Center()
        val sales = c.inbound()
        val (hello, more, address) = listOf("Bienvenida", "Más opciones", "Dirección").map { audio(c, it) }
        val second = menu(c, "Segundo", more, "options" to mapOf("9" to to("MESSAGE", address)))
        val main = menu(c, "Principal", hello, "options" to mapOf("1" to to("CAMPAIGN", sales), "2" to to("MENU", second)), "attempts" to 2)
        number(c, 1, "menuId" to main).ok()

        val customer = arrive(c.own)
        val path = FakeNode.order("uuid_transfer $customer").substringAfter("none ").substringBefore("/$hello")
        assertContains(path, Regex("^/recordings/[0-9a-f-]{36}/audio$"))
        FakeNode.order("uuid_transfer $customer 'm:^:answer:^set:cx_step=1^set:cx_key=^sleep:300^play_and_get_digits:1 1 2 5000 none $path/$hello.wav silence_stream://250 cx_key [12]^park:' inline")
        assertTrue(Files.isRegularFile(recordings.resolve("$path/$hello.wav".removePrefix("/recordings/"))))
        assertTrue(c.admin.get("$cc/interactions").ok().isEmpty) // todavía no ocupa ninguna cola
        chose(customer, 1, "2")
        FakeNode.order("$customer", "cx_step=2", "$more.wav", "[9]")
        chose(customer, 1, "1") // un aviso atrasado del primer menú
        chose(customer, 2, "9")
        FakeNode.order("$customer", "playback:$path/$address.wav^hangup:NORMAL_CLEARING")
        ended(c, customer, "INFORMED")

        val buyer = arrive(c.own)
        FakeNode.order("$buyer", "cx_step=1")
        chose(buyer, 1, "1")
        FakeNode.order("$buyer", "endless_playback")
        val line = c.connect()
        c.agent.available()
        val id = c.agent.offered()
        c.agent.post("$cc/desk/calls/$id/start").ok()
        FakeNode.order("uuid_bridge $line $buyer")
        hangup(buyer)
        assertEquals("TALKED", c.agent.until("WRAP_UP")["voice"].text("outcome"))

        val silent = arrive(c.own)
        FakeNode.order("$silent", "cx_step=1")
        chose(silent, 1, null)
        FakeNode.order("uuid_kill $silent NORMAL_CLEARING")
        ended(c, silent, "LEFT_MENU")

        // Lo que está en uso no se apaga, ni se lleva a nadie a donde no hay nada.
        val plan = mapOf("name" to "Segundo", "audioId" to more, "active" to false)
        c.admin.put("$phones/menus/$second", mapOf("plan" to plan, "version" to 1)).ok(409)
        for (bad in listOf(mapOf("1" to to("MENU", hello)), mapOf("1" to to("CAMPAIGN", c.outbound())), mapOf("12" to to("HANGUP")), mapOf("1" to to("MENU")))) {
            c.admin.post("$phones/menus", mapOf("plan" to mapOf("name" to "Malo", "audioId" to hello, "options" to bad))).ok(400)
        }
        number(c, 2, "menuId" to main, "campaignId" to sales).ok(400)
        assertTrue(actions(c.admin).containsAll(listOf("telephony_menu.created", "telephony_audio.created")))
    }

    @Test fun `out of hours the caller hears the notice, or is refused if there is none`() {
        val c = Center()
        val campaign = c.inbound()
        val notice = audio(c, "Cerrado")
        val always = (1..7).map { mapOf("day" to it, "from" to "00:00", "to" to "23:59") }
        val days = java.time.LocalDate.now(java.time.ZoneId.of("America/Guayaquil")).let { listOf(it, it.plusDays(1)) }
        val plan = mapOf("name" to "Oficina", "openings" to always, "closedDates" to days.map { "$it" })
        val schedule = c.admin.post("$phones/schedules", mapOf("plan" to plan)).ok(201).text("id")

        number(c, 1, "campaignId" to campaign, "scheduleId" to schedule).ok()
        FakeNode.order("uuid_kill ${arrive(c.own)} NORMAL_TEMPORARY_FAILURE")
        number(c, 2, "campaignId" to campaign, "scheduleId" to schedule, "closedAudioId" to notice).ok()
        val late = arrive(c.own)
        FakeNode.order("$late", "$notice.wav^hangup")
        ended(c, late, "OUT_OF_HOURS")

        c.admin.put("$phones/schedules/$schedule", mapOf("plan" to plan + ("closedDates" to emptyList<String>()), "version" to 1)).ok()
        FakeNode.order("${arrive(c.own)}", "endless_playback")
        c.admin.post("$cc/campaigns/$campaign/status", mapOf("status" to "PAUSED", "version" to 2)).ok()
        FakeNode.order("${arrive(c.own)}", "$notice.wav") // abierto, pero la campaña no atiende
        c.admin.put("$phones/schedules/$schedule", mapOf("plan" to plan + ("active" to false), "version" to 2)).ok(409)
    }

    @Test fun `audios are checked, private to the workspace and restored if the folder is lost`() {
        val c = Center()
        val id = audio(c, "Bienvenida")
        assertEquals(409, upload(c.admin, "bienvenida").first)
        assertEquals(400, upload(c.admin, "Texto", "esto no es un audio, aunque tenga más de cuarenta y cuatro letras".toByteArray()).first)
        assertEquals(400, upload(c.admin, "Largo", wav(200)).first)
        assertEquals(400, upload(c.admin, "Enorme", ByteArray(18_500_000)).first)
        assertEquals(403, upload(c.agent, "Ajeno").first)
        fun listen(who: Person) = http.get().uri("$phones/audios/$id/content").header("Authorization", "Bearer ${FakeManagement.token(who)}").exchange().expectBody(ByteArray::class.java).returnResult()
        assertTrue(wav().contentEquals(listen(c.admin).responseBody))
        val other = Center()
        assertEquals(404, listen(other.admin).status.value())
        other.admin.post("$phones/menus", mapOf("plan" to mapOf("name" to "Ajeno", "audioId" to id))).ok(400)

        number(c, 1, "menuId" to menu(c, "Aviso", id, "otherwise" to to("CAMPAIGN", c.inbound()))).ok()
        Files.walk(recordings).use { files -> files.filter { it.fileName.toString() == "$id.wav" }.toList() }.forEach(Files::delete)
        val customer = arrive(c.own)
        FakeNode.order("$customer", "^playback:", "$id.wav^park:") // sin opciones, es un aviso
        assertEquals(1, Files.walk(recordings).use { files -> files.filter { it.fileName.toString() == "$id.wav" }.count() })
        chose(customer, 1, null)
        FakeNode.order("$customer", "endless_playback")
    }

    // ---- marcador ----
    @Test fun `the dialer calls by itself and gives the call to whoever is free`() {
        val c = Center()
        c.outbound(2, "strategy" to "POWER", "linesPerAgent" to 2)
        val line = c.connect()
        c.agent.available()
        c.agent.sync()
        val channels = eventually("dos llamadas") { FakeNode.orders.filter { "gateway/${c.first}." in it }.takeIf { it.size == 2 } }.map { UUID.fromString(it.substringAfter("origination_uuid=").substringBefore(',')) }
        answer(channels[0])
        FakeNode.order("uuid_bridge $line ${channels[0]}")
        assertEquals("ON_CALL", c.agent.sync().text("state"))
        // La segunda persona contesta y no hay nadie: se cuelga a los dos segundos y cuenta como abandonada.
        answer(channels[1])
        FakeNode.order("uuid_kill ${channels[1]}")
        hangup(channels[1])
        eventually("el abandono") { c.admin.get("$cc/interactions").ok().toList().map { it["interaction"].text("status") }.takeIf { "ABANDONED" in it } }
    }

    private fun dialed(c: Center, count: Int) = eventually("$count llamadas") { FakeNode.orders.filter { "gateway/${c.first}." in it }.takeIf { it.size == count } }
        .map { UUID.fromString(it.substringAfter("origination_uuid=").substringBefore(',')) }
    private fun bridgedLine(customer: UUID) = FakeNode.order("uuid_bridge", "$customer").split(' ')[1]

    @Test fun `calls answered at the same moment go to different people`() {
        val c = Center(agents = 5)
        c.outbound(5, "strategy" to "POWER", "linesPerAgent" to 1)
        val lines = c.people.indices.map { "${c.connect(it)}" }
        c.people.forEach { (person, _) -> person.available() }
        val channels = dialed(c, 5)
        channels.parallelStream().forEach { answer(it) }
        assertEquals(lines.toSet(), channels.map(::bridgedLine).toSet())
        assertTrue(channels.none { channel -> FakeNode.orders.any { it.startsWith("uuid_kill $channel") } })
    }

    @Test fun `the dialer only gives the calls of an institution to who may attend it`() {
        val c = Center(agents = 3)
        val bank = c.admin.post("/api/v1/institutions", mapOf("code" to "BCO", "name" to "Banco", "kind" to "BANK")).ok(201).text("id")
        c.admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(c.people[2].second))).ok()
        repeat(3) {
            val id = c.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Del banco $it", "phone" to "+59399${serial.incrementAndGet()}", "institutionId" to bank)).ok(201)["customer"].text("id")
            c.admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "VOICE", "purpose" to "SALES", "granted" to true, "evidence" to "Formulario")).ok()
        }
        val lines = c.people.indices.map { "${c.connect(it)}" }
        val plan = mapOf(
            "name" to "Banco", "direction" to "OUTBOUND", "purpose" to "SALES", "queueId" to c.queue, "days" to (1..7).toList(), "opensAt" to "00:00", "closesAt" to "23:59:59", "strategy" to "POWER", "linesPerAgent" to 1,
            "dispositionIds" to listOf(c.dispositions.getValue("No contesta")),
        )
        val campaign = c.admin.post("$cc/campaigns", mapOf("code" to "BCO", "institutionId" to bank, "plan" to plan)).ok(201).text("id")
        val segment = c.admin.post("/api/v1/segments", mapOf("name" to "Todos", "criteria" to emptyMap<String, Any>())).ok(201).text("id")
        assertEquals(3, c.admin.post("$cc/campaigns/$campaign/contacts", mapOf("segmentId" to segment)).ok()["added"].intValue())
        c.people.forEach { (person, _) -> person.available() }
        c.admin.post("$cc/campaigns/$campaign/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
        val channel = dialed(c, 1).single() // tres personas libres, pero solo una puede
        answer(channel)
        assertEquals(lines[2], bridgedLine(channel))
    }

    // ---- supervisión ----
    @Test fun `only an authorized supervisor listens to a live call, and it is recorded in the audit`() {
        val c = Center()
        c.outbound()
        c.connect()
        c.agent.available()
        val (id, customer) = c.start()
        answer(customer)
        eventually("la conversación") { c.agent.sync()["voice"].takeIf { it["connected"].booleanValue() } }
        val (boss, bossId) = join(c.admin, role(c.admin, "Supervisión", "contact.supervise", "calls.monitor"), "supervisora")
        val path = "$cc/interactions/$id/monitor"
        boss.post(path, mapOf("mode" to "LISTEN")).ok(409) // sin teléfono
        val line = line(c.admin, boss, bossId)
        boss.post(path, mapOf("mode" to "WHISPER")).ok(204)
        FakeNode.order("uuid_transfer $line 'set:eavesdrop_whisper_aleg=true,eavesdrop:$customer")
        boss.delete("$cc/monitor").ok(204)
        FakeNode.order("uuid_transfer $line park: inline")
        c.agent.post(path, mapOf("mode" to "LISTEN")).ok(403)
        assertContains(actions(c.admin), "interaction.monitored")
    }

    // ---- fallos del nodo ----
    @Test fun `when the agent loses the phone the customer is not left alone`() {
        val c = Center()
        c.outbound()
        val line = c.connect()
        c.agent.available()
        val (_, customer) = c.start()
        answer(customer)
        FakeNode.order("uuid_bridge $line $customer")
        hangup(line, "NETWORK_OUT_OF_ORDER")
        FakeNode.order("uuid_kill $customer")
        FakeNode.drop()
        eventually("la reconexión") { FakeNode.orders.clear(); Thread.sleep(300); c.admin.get("$phones/overview").ok()["nodes"][0]["up"].booleanValue().takeIf { it } }
        hangup(customer)
        c.agent.until("WRAP_UP")
    }

    // ---- con un compañero ----
    private fun Person.help(): JsonNode = sync()["help"]
    private fun Center.attending(): Triple<UUID, UUID, String> {
        answersOn(inbound())
        val line = connect()
        val customer = arrive(own)
        agent.available()
        val id = agent.offered()
        agent.post("$cc/desk/calls/$id/start").ok()
        FakeNode.order("uuid_bridge $line $customer")
        return Triple(line, customer, id)
    }

    @Test fun `a colleague is consulted, joins the call and keeps the customer`() {
        val c = Center(agents = 2)
        val (line, customer, id) = c.attending()
        val (other, otherId) = c.people[1]
        c.agent.post("$cc/desk/calls/$id/consultation", mapOf("memberId" to otherId)).ok(409) // sin teléfono
        val helper = c.connect(1)
        other.available()
        assertTrue(c.agent.get("$cc/desk/colleagues").ok().single()["reachable"].booleanValue())
        val desk = c.agent.post("$cc/desk/calls/$id/consultation", mapOf("memberId" to otherId)).ok()
        assertEquals(otherId, desk["help"].text("colleagueId"))
        assertTrue(desk["help"]["owner"].booleanValue() && desk["voice"]["held"].booleanValue())
        FakeNode.order("sched_api +1 none uuid_bridge $line $helper")
        assertEquals(id, other.help().text("interactionId"))
        assertEquals("HELPING", other.sync().text("state"))
        other.put("$cc/desk/state", mapOf("state" to "OFFLINE")).ok(409)
        c.agent.put("$cc/desk/calls/$id/hold", mapOf("held" to false)).ok(409)

        assertTrue(c.agent.post("$cc/desk/calls/$id/conference").ok()["voice"]["joined"].booleanValue())
        FakeNode.order("sched_api +1 none uuid_transfer $helper 'three_way:$customer")
        assertTrue(other.help()["joined"].booleanValue())
        assertTrue(other.delete("$cc/desk/colleague").ok()["help"].isNull) // se va quien ayudaba
        FakeNode.order("uuid_transfer $helper park: inline")
        assertEquals("AVAILABLE", other.sync().text("state"))
        assertEquals("ON_CALL", c.agent.sync().text("state"))

        // Otra consulta, y esta vez se queda con el cliente.
        c.agent.post("$cc/desk/calls/$id/consultation", mapOf("memberId" to otherId)).ok()
        assertEquals("WRAP_UP", c.agent.post("$cc/desk/calls/$id/transfer", mapOf("memberId" to otherId)).ok().text("state"))
        FakeNode.order("uuid_bridge $helper $customer")
        val passed = other.sync()
        assertEquals("ON_CALL", passed.text("state"))
        assertNotEquals(id, passed["work"]["interaction"].text("id"))
        hangup(customer)
        assertEquals("TALKED", other.until("WRAP_UP")["voice"].text("outcome"))
        assertTrue(actions(c.admin).containsAll(listOf("interaction.consulted", "interaction.conference", "interaction.transferred")))
    }

    @Test fun `a call is offered to one person and goes to the queue if the customer keeps waiting`() {
        val c = Center(agents = 2)
        val (_, customer, id) = c.attending()
        val (other, otherId) = c.people[1]
        val helper = c.connect(1)
        other.available()
        c.agent.post("$cc/desk/calls/$id/transfer", mapOf("memberId" to c.people[0].second)).ok(400)
        c.agent.post("$cc/desk/calls/$id/transfer", emptyMap<String, Any>()).ok(400)
        c.agent.post("$cc/desk/calls/$id/transfer", mapOf("memberId" to otherId)).ok()
        val offered = other.sync()
        assertEquals("RINGING", offered.text("state"))
        other.post("$cc/desk/calls/${offered["work"]["interaction"].text("id")}/start").ok()
        FakeNode.order("uuid_bridge $helper $customer")
    }

    @Test fun `when someone loses the phone the other goes on, and two people can call each other`() {
        val c = Center(agents = 2)
        val (line, customer, id) = c.attending()
        val (other, otherId) = c.people[1]
        val helper = c.connect(1)
        other.available()
        c.agent.post("$cc/desk/calls/$id/consultation", mapOf("memberId" to otherId)).ok()
        FakeNode.orders.clear()
        hangup(helper)
        FakeNode.order("uuid_bridge $line $customer") // el cliente vuelve
        eventually("el fin de la consulta") { true.takeIf { c.agent.help().isNull && other.sync().text("state") == "AVAILABLE" } }
        c.agent.post("$cc/desk/calls/$id/end").ok()
        hangup(customer)
        c.agent.post("$cc/desk/calls/$id/close", mapOf("dispositionId" to c.dispositions.getValue("No contesta"))).ok()

        c.connect(1)
        val desk = c.agent.post("$cc/desk/colleague", mapOf("memberId" to otherId)).ok()
        assertEquals("HELPING", desk.text("state"))
        assertTrue(desk["help"]["interactionId"].isNull)
        c.agent.delete("$cc/desk/colleague").ok()
        assertEquals("AVAILABLE", other.sync().text("state"))
        c.agent.delete("$cc/desk/colleague").ok(409)
    }

    // ---- buzón, contestadores, avisos y cifrado ----
    @Test fun `out of hours the caller leaves a message that someone listens to and attends`() {
        val c = Center()
        val greeting = audio(c, "Deja tu mensaje")
        number(c, 1, "campaignId" to c.inbound(), "voicemail" to true).ok(400)
        c.admin.post("$cc/campaigns/${c.admin.get("$cc/campaigns").ok()[0]["campaign"].text("id")}/status", mapOf("status" to "PAUSED", "version" to 2)).ok()
        number(c, 1, "campaignId" to c.admin.get("$cc/campaigns").ok()[0]["campaign"].text("id"), "closedAudioId" to greeting, "voicemail" to true).ok()
        val caller = arrive(c.own)
        val file = FakeNode.order("$caller", "$greeting.wav", "^record:").substringAfter("record:/recordings/").substringBefore(' ')
        Files.write(recordings.resolve(file), byteArrayOf(4, 5)) // la carpeta ya existe: la central no la crea
        assertTrue(c.admin.get("$phones/voicemails").ok().isEmpty)
        FakeNode.event("RECORD_STOP", caller, "Record-File-Path" to "/recordings/$file", "variable_record_seconds" to "9")
        val left = eventually("el mensaje") { c.admin.get("$phones/voicemails?pending=true").ok().toList().singleOrNull() }
        assertEquals(listOf("+593991112222", "9"), listOf(left.text("phone"), left["seconds"].toString()))
        ended(c, caller, "VOICEMAIL")
        assertContains(c.admin.get("/api/v1/notices").ok().toString(), "buzón de voz")
        val path = "$phones/voicemails/${left.text("id")}"
        fun listen() = http.get().uri("$path/content").header("Authorization", "Bearer ${FakeManagement.token(c.admin)}").exchange().expectBody(ByteArray::class.java).returnResult()
        assertEquals(listOf<Byte>(4, 5), listen().responseBody?.toList())
        // Al terminar queda cifrado en el disco y se oye igual.
        runBlocking { context.getBean(RecordingSealer::class.java).let { it.run(); it.run() } }
        assertEquals("CXV1", Files.readAllBytes(recordings.resolve(file)).decodeToString(0, 4))
        assertEquals(listOf<Byte>(4, 5), listen().responseBody?.toList())
        assertEquals("Devolver mañana", c.admin.post("$path/attention", mapOf("note" to "Devolver mañana")).ok().text("note"))
        c.admin.post("$path/attention", mapOf("note" to null)).ok(409)
        assertTrue(c.admin.get("$phones/voicemails?pending=true").ok().isEmpty)
        c.agent.get("$phones/voicemails").ok(403)
        Center().admin.post("$path/attention", mapOf("note" to null)).ok(404)
        // Quien llamó pide que se eliminen sus datos: solo se sabe que es suyo por el teléfono.
        val person = c.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Rosa Vera", "phone" to "0991112222")).ok(201)["customer"].text("id")
        forget(c.admin, person, "991112222", "Devolver mañana")
        assertFalse(Files.exists(recordings.resolve(file)))
        assertEquals(404, listen().status.value())
    }

    @Test fun `an answering machine is hung up if nobody attends, and only pointed out if someone does`() {
        val c = Center()
        c.outbound(3, "strategy" to "POWER", "linesPerAgent" to 2, "detectMachines" to true, "hourlyLimit" to 2)
        c.connect()
        c.agent.available()
        c.agent.sync()
        val (first, second) = dialed(c, 2)
        FakeNode.order("originate", "$first", "execute_on_answer=avmd_start")
        answer(first)
        c.agent.until("ON_CALL")
        fun beep(channel: UUID) = FakeNode.event("CUSTOM", channel, "Event-Subclass" to "avmd::beep")
        beep(first)
        eventually("el aviso") { c.agent.sync()["voice"].takeIf { it["machine"].booleanValue() } }
        assertTrue(FakeNode.orders.none { it.startsWith("uuid_kill $first") })
        answer(second)
        beep(second)
        FakeNode.order("uuid_kill $second")
        hangup(second)
        hangup(first)
        assertEquals("MACHINE", c.agent.until("WRAP_UP")["voice"].text("outcome"))
        val id = c.agent.sync()["work"]["interaction"].text("id")
        c.agent.post("$cc/desk/calls/$id/close", mapOf("dispositionId" to c.dispositions.getValue("No contesta"))).ok()
        Thread.sleep(1_000)
        assertEquals(2, FakeNode.orders.count { "gateway/${c.first}." in it }) // el tope por hora
        assertEquals(setOf("CLOSED", "CANCELLED"), c.admin.get("$cc/interactions").ok().toList().map { it["interaction"].text("status") }.toSet())
    }

    @Test fun `people are told when a trunk stops answering and when it is back`() {
        val c = Center()
        fun notices() = c.admin.get("/api/v1/notices").ok().toString()
        FakeNode.gateways["${c.second}.1"] = false
        eventually("el aviso") { true.takeIf { "«Respaldo» dejó de responder" in notices() } }
        assertFalse("Sin salida" in notices())
        FakeNode.gateways["${c.first}.1"] = false
        eventually("el aviso") { true.takeIf { "Sin salida por ahora: Salida." in notices() } }
        FakeNode.gateways["${c.first}.1"] = true
        eventually("la vuelta") { true.takeIf { "«Principal» volvió a responder" in notices() } }
    }

    @Test fun `an encrypted trunk only takes and makes encrypted calls`() {
        val c = Center()
        fun plan(vararg extra: Pair<String, Any?>) = mapOf("plan" to mapOf("carrierId" to c.carrier, "name" to "Principal", "host" to "203.0.113.10") + extra, "version" to 1)
        c.admin.put("$phones/trunks/${c.first}", plan("secureAudio" to true)).ok(400)
        c.admin.put("$phones/trunks/${c.first}", plan("transport" to "TLS", "port" to 5061, "secureAudio" to true)).ok()
        assertContains(nodeAsks("gateways").second, """value="203.0.113.10:5061;transport=tls"""")
        c.answersOn(c.inbound())
        FakeNode.order("uuid_kill ${arrive(c.own)} NORMAL_TEMPORARY_FAILURE")
        val safe = UUID.randomUUID()
        FakeNode.event(
            "CHANNEL_PARK", safe, "variable_cx_role" to "customer", "Caller-Destination-Number" to c.own, "Caller-Caller-ID-Number" to "0991112222", "variable_sip_network_ip" to "203.0.113.10",
            "variable_sip_via_protocol" to "tls", "variable_rtp_has_crypto" to "AES_CM_128_HMAC_SHA1_80",
        )
        FakeNode.order("$safe", "endless_playback")
        c.admin.post("$phones/trunks/${c.first}/test", mapOf("phone" to "+593991234567")).ok(201)
        assertContains(FakeNode.order("originate", "gateway/${c.first}.2"), "rtp_secure_media=mandatory")
    }

    @Test fun `the browser phone gets a TURN access that expires`() {
        val c = Center()
        eventually("el nodo conectado") { c.agent.get("$phones/phone").ok()["available"].booleanValue().takeIf { it } }
        val turn = c.agent.post("$phones/phone/ticket").ok()["turn"]
        assertEquals("turn:turn.example:3478?transport=udp", turn["urls"][0].stringValue())
        val mac = javax.crypto.Mac.getInstance("HmacSHA1").apply { init(javax.crypto.spec.SecretKeySpec("secreto-turn".toByteArray(), "HmacSHA1")) }
        assertEquals(Base64.getEncoder().encodeToString(mac.doFinal(turn.text("username").toByteArray())), turn.text("credential"))
        assertFalse(c.people[0].second in turn.text("username"))
    }

    @Test fun `menu choices are counted and a menu can speak from a text`() {
        val c = Center()
        val spoken = c.admin.post("$phones/audios/speech", mapOf("name" to "Bienvenida", "text" to "Hola. Marque uno.")).ok(201)
        assertEquals(1, spoken["seconds"].intValue())
        val main = menu(c, "Principal", spoken.text("id"), "options" to mapOf("1" to to("VOICEMAIL", audio(c, "Mensaje"))))
        number(c, 1, "menuId" to main).ok()
        val (a, b, d) = List(3) { arrive(c.own).also { FakeNode.order("$it", "cx_step=1") } }
        chose(a, 1, "1")
        FakeNode.order("$a", "^record:")
        chose(b, 1, null)
        FakeNode.order("uuid_kill $b")
        ended(c, a, "VOICEMAIL")
        ended(c, b, "LEFT_MENU")
        ended(c, d, "LEFT_MENU")
        val report = c.admin.get("$phones/menus/report").ok().single()
        assertEquals(listOf("Principal", "2", "1", "1", "1"), listOf(report.text("name"), report["entries"].toString(), report["keys"]["1"].toString(), report["none"].toString(), report["hungUp"].toString()))
    }

    @Test fun `a trunk is tested on its own, without hiding the failure behind another`() {
        val c = Center()
        eventually("el nodo conectado") { c.agent.get("$phones/phone").ok()["available"].booleanValue().takeIf { it } }
        assertTrue(c.admin.post("$phones/trunks/${c.first}/test", mapOf("phone" to "0991234567")).ok(201)["test"].booleanValue())
        hangup(channel(c.first), "NORMAL_TEMPORARY_FAILURE", 503)
        val attempt = eventually("el fallo") { c.attempts().single().takeIf { !it["outcome"].isNull } }
        assertEquals(listOf("NO_LINES", "503"), listOf(attempt.text("outcome"), attempt["attempt"]["sipStatus"].toString()))
    }

    companion object {
        private const val NODE_KEY = "clave-del-nodo"
        private val serial = AtomicInteger(2_100_000 + (System.nanoTime() % 500_000).toInt())
        private val speech: FakeApi = FakeApi { call ->
            if (call.headers["x-goog-api-key"] == "clave-de-voz" && "Hola. Marque uno." in call.body) FakeApi.Answer(200, """{"audioContent":"${Base64.getEncoder().encodeToString(wav())}"}""") else FakeApi.Answer(400, "{}")
        }
        private val recordings = Files.createTempDirectory("grabaciones")

        private fun wav(seconds: Int = 1): ByteArray = ByteBuffer.allocate(44 + 16_000 * seconds).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + 16_000 * seconds).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16).put("data".toByteArray()).putInt(16_000 * seconds).array()

        @JvmStatic @DynamicPropertySource
        fun telephony(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.nodes") { "voz-1|127.0.0.1|${FakeNode.port}|wss://voz.example/verto|voz.example:5080" }
            registry.add("cx.telephony.esl-password") { FakeNode.PASSWORD }
            registry.add("cx.telephony.node-key") { NODE_KEY }
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.telephony.recordings-dir") { recordings.toString() }
            registry.add("cx.telephony.dialer-interval") { "300ms" }
            registry.add("cx.telephony.turn-urls") { "turn:turn.example:3478?transport=udp" }
            registry.add("cx.telephony.turn-secret") { "secreto-turn" }
            registry.add("cx.speech.google-url") { speech.url }
            registry.add("cx.speech.google-key") { "clave-de-voz" }
        }
    }
}
