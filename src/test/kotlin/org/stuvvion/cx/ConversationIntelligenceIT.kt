package org.stuvvion.cx

import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.intelligence.application.Listener
import org.stuvvion.cx.support.FakeAi
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.telecom.application.RecordingSealer
import tools.jackson.databind.JsonNode

/** Fase 11, parte 2: ayuda a quien atiende, transcripción, temas y calidad, con una IA y un Whisper de mentira que hablan sus protocolos reales. */
@Tag("integration")
class ConversationIntelligenceIT : HttpIT() {
    @Autowired lateinit var sealer: RecordingSealer
    @Autowired lateinit var listener: Listener
    private val chats = "/api/v1/omnichannel"
    private val cc = "/api/v1/contact-center"
    private val help = "/api/v1/assistance"
    private val speech = "/api/v1/speech"
    private val quality = "/api/v1/quality"

    @BeforeTest fun reset() { FakeAi.asked.clear(); FakeAi.answer = "{}"; FakeAi.stop = "end_turn"; FakeAi.deaf = false }

    private inner class Center {
        val admin = workspace()
        val bank = admin.post("/api/v1/institutions", mapOf("code" to "AAA", "name" to "Banco AAA", "kind" to "BANK")).ok(201).text("id")
        val member = join(admin, role(admin, "Agente", "contact.agent", "customers.read", "institutions.all"))
        val agent = member.first
        val queue: String
        val channel: String
        val done: String
        init {
            admin.post("$cc/suggested").ok(204)
            queue = admin.post("$cc/queues", mapOf("name" to "Atención", "skills" to emptyList<String>(), "agentIds" to listOf(member.second))).ok(201).text("id")
            channel = admin.post("$chats/channels", mapOf("kind" to "WHATSAPP", "institutionId" to bank, "plan" to mapOf("name" to "WhatsApp", "provider" to "simulated", "queueId" to queue), "secret" to "clave-de-prueba-larga")).ok(201)["channel"].text("id")
            done = admin.get("$cc/dispositions").ok()[0].text("id")
        }
        fun setting(key: String, value: Any) = admin.put("/api/v1/settings/$key", mapOf("value" to value, "expectedVersion" to admin.get("/api/v1/settings").ok().toList().first { it.text("key") == key }["version"].intValue())).ok()

        /** Una conversación que [agent] ya atiende. */
        fun chat(text: String): String {
            val id = admin.post("$chats/channels/$channel/simulate", mapOf("from" to "09912${serial.incrementAndGet()}", "name" to "Ana Pérez", "text" to text)).ok().text("conversationId")
            agent.post("$chats/conversations/$id/claim").ok()
            return id
        }
        fun say(id: String, text: String) = agent.post("$chats/conversations/$id/messages", mapOf("text" to text)).ok()
        fun close(id: String) = agent.post("$chats/conversations/$id/close", mapOf("notes" to null)).let { assertTrue(it.status in 200..204, it.body.toString()) }

        /** Una llamada de [bank] ya cerrada y grabada. */
        fun call(customer: String? = null): String {
            val (interaction, call, recording) = List(3) { UUID.randomUUID() }
            val campaign = UUID.randomUUID()
            val file = "${admin.organization}/$recording.wav"
            Files.createDirectories(recordings.resolve(file).parent)
            ConversationIntelligenceDomainTest.stereo(recordings.resolve(file), 80)
            sql(
                """INSERT INTO contact_campaign (id, tenant_id, institution_id, code, status, name, direction, purpose, queue_id, strategy, priority, max_attempts, retry_minutes, days, opens_at, closes_at)
                   VALUES ('$campaign', :t, '$bank', 'C${serial.incrementAndGet()}', 'ACTIVE', 'Campaña $campaign', 'OUTBOUND', 'SALES', '$queue', 'PREVIEW', 5, 5, 60, '{1,2,3,4,5}', '08:00', '20:00')""",
                """INSERT INTO interaction (id, tenant_id, institution_id, customer_id, campaign_id, queue_id, direction, phone, status, agent_id, created_at, queued, started_at, ended_at, closed_at, disposition_id, disposition_version, result)
                   VALUES ('$interaction', :t, '$bank', ${customer?.let { "'$it'" }}, '$campaign', '$queue', 'OUTBOUND', '+593991234567', 'CLOSED', '${member.second}', now() - interval '9 min', false, now() - interval '9 min', now() - interval '2 min', now() - interval '1 min', '$done', 1, 'SUCCESS')""",
                """INSERT INTO telecom_call (id, tenant_id, interaction_id, direction, phone, own_number, node, channel, member_id, status, recorded, created_at, answered_at, ended_at, outcome)
                   VALUES ('$call', :t, '$interaction', 'OUTBOUND', '+593991234567', '+59321234567', 'voz-1', gen_random_uuid(), '${member.second}', 'ENDED', true, now() - interval '9 min', now() - interval '9 min', now() - interval '2 min', 'TALKED')""",
                "INSERT INTO telecom_recording (id, tenant_id, call_id, file, started_at, seconds) VALUES ('$recording', :t, '$call', '$file', now() - interval '9 min', 60)",
            )
            return "$interaction"
        }
        fun sql(vararg statements: String) = TestDatabase.connect(TestDatabase.APP).use { c ->
            c.autoCommit = false
            c.createStatement().use { s ->
                s.execute("SELECT set_config('app.tenant_id', '${admin.organization}', true)")
                for (text in statements) s.execute(text.replace(Regex("(?<!:):t\\b"), "'${admin.organization}'"))
            }
            c.commit()
        }
        fun value(query: String): String? = TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().use { s ->
                s.execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
                s.executeQuery(query).use { it.next(); it.getString(1) }
            }
        }
        fun listen() = runBlocking { listener.work(admin.organization) }
        fun proposals() = admin.get("$quality/proposals").ok().toList()
    }

    private fun JsonNode.version() = this["proposal"]["version"].longValue()
    private fun sent() = FakeAi.asked.last()

    @Test fun `a suggested reply hides personal data, sends nothing and leaves a trace`() {
        val c = Center()
        val id = c.chat("Soy Ana, mi cédula es 1710034065. ¿Qué requisitos tiene la tarjeta?")
        assertEquals(409, c.agent.post("$help/conversations/$id/reply").status)
        assertTrue(FakeAi.asked.isEmpty())
        c.setting("intelligence.ai", true)
        FakeAi.answer = """{"reply":"Con gusto le ayudo.","missing":"Los requisitos vigentes"}"""
        val suggestion = c.agent.post("$help/conversations/$id/reply", mapOf("wish" to "que llame al 0991234567")).ok()
        assertEquals("Con gusto le ayudo.", suggestion["content"].text("reply"))
        val material = sent()["messages"].toString()
        assertTrue("requisitos" in material && "[número]" in material, material)
        for (private in listOf("1710034065", "0991234567", "Soy Ana", c.admin.email, c.agent.email)) assertFalse(private in sent().toString(), private)
        assertEquals("claude-opus-5-6", sent().text("model"))
        assertEquals("json_schema", sent()["output_config"]["format"].text("type"))
        assertEquals("low", sent()["output_config"].text("effort"))
        assertEquals("default", sent().text("fallbacks"))
        // Nada salió hacia el cliente.
        assertEquals(1, c.agent.get("$chats/conversations/$id").ok()["messages"].size())

        assertEquals(204, c.agent.post("$help/uses/${suggestion.text("useId")}/outcome", mapOf("outcome" to "EDITED")).status)
        assertEquals(403, c.admin.post("$help/uses/${suggestion.text("useId")}/outcome", mapOf("outcome" to "USED")).status)
        val use = c.admin.get("$help/uses").ok()[0]
        assertEquals(listOf("REPLY", "DONE", "EDITED", c.agent.email, "respuesta-1"), listOf("purpose", "status", "outcome", "requestedBy", "promptVersion").map { use.text(it) })
        assertEquals(120, use["inputTokens"].intValue())
        assertEquals(403, c.agent.get("$help/uses").status)
        // Solo la pide quien atiende, y otro espacio no la ve.
        assertEquals(409, c.admin.post("$help/conversations/$id/reply").status)
        assertEquals(404, workspace().get("$help/conversations/$id/templates").status)
    }

    @Test fun `failures, refusals and the daily limit are told and counted`() {
        val c = Center()
        val id = c.chat("Hola, necesito ayuda")
        c.setting("intelligence.ai", true)
        FakeAi.answer = null
        assertEquals(409, c.agent.post("$help/conversations/$id/summary").status)
        FakeAi.answer = """{"summary":"x","request":"y","pending":[]}"""
        FakeAi.stop = "refusal"
        assertEquals(409, c.agent.post("$help/conversations/$id/summary").status)
        FakeAi.stop = "max_tokens"
        assertEquals(409, c.agent.post("$help/conversations/$id/summary").status)
        FakeAi.stop = "end_turn"
        assertEquals("y", c.agent.post("$help/conversations/$id/summary").ok()["content"].text("request"))
        assertEquals(listOf("DONE", "FAILED", "REFUSED", "FAILED"), c.admin.get("$help/uses").ok().toList().map { it.text("status") })
        c.setting("intelligence.aiDailyRequests", 4)
        val before = FakeAi.asked.size
        assertTrue("tope" in c.agent.post("$help/conversations/$id/summary").also { assertEquals(409, it.status) }.body.text("message"))
        assertEquals(before, FakeAi.asked.size)
        val standing = c.agent.get(help).ok()
        assertEquals(listOf(4, 4), listOf(standing["today"].intValue(), standing["dailyLimit"].intValue()))
        assertTrue(standing["transcriptionReady"].booleanValue() && !standing["transcriptionAllowed"].booleanValue())
    }

    @Test fun `without AI, templates are ranked and closed chats give topics and a quality proposal`() {
        val c = Center()
        fun template(name: String, body: String) = c.admin.post("$chats/templates", mapOf("name" to name, "kinds" to listOf("WHATSAPP"), "body" to body, "approved" to true, "externalName" to "p_${serial.incrementAndGet()}")).ok(201)
        template("Horario", "Atendemos de lunes a viernes"); template("Requisitos", "Los requisitos de la tarjeta son cédula y rol de pagos")
        val topic = c.admin.post("$speech/topics", mapOf("name" to "Reclamo", "speaker" to "CUSTOMER", "phrases" to listOf("quiero reclamar"))).ok(201)
        val plan = mapOf("name" to "Chat", "kind" to "CHAT", "criteria" to listOf(
            mapOf("key" to "saludo", "label" to "Saluda", "weight" to 60, "kind" to "SAID", "phrases" to listOf("buenos días")), mapOf("key" to "rapido", "label" to "Contesta pronto", "weight" to 40, "kind" to "MAX_FIRST_REPLY", "seconds" to 600),
        ))
        val card = c.admin.post("$quality/scorecards", plan).ok(201)
        val id = c.chat("Quiero reclamar por los requisitos, escríbame a ana@correo.com")
        assertEquals("Requisitos", c.agent.get("$help/conversations/$id/templates").ok()[0].text("name"))
        c.say(id, "Le ayudo enseguida")
        c.close(id)
        c.listen()

        val row = c.admin.get("$speech/dialogues?topicId=${topic.text("id")}").ok().toList().single()
        assertEquals("Quiero reclamar por los requisitos, escríbame a [correo]", row["topics"][0].text("quote"))
        val report = c.admin.get("$speech/report").ok()
        assertEquals(100.0, report["topics"][0]["share"].doubleValue())
        assertTrue(report["topics"][0]["previousShare"].isNull)
        val proposal = c.proposals().single()
        assertEquals(40, proposal["proposal"]["score"].intValue())
        assertTrue(FakeAi.asked.isEmpty())

        // Un tema nuevo se busca también en lo ya analizado; la propuesta no se repite.
        c.admin.post("$speech/topics", mapOf("name" to "Requisitos", "phrases" to listOf("requisitos"))).ok(201)
        c.listen()
        assertEquals(2, c.admin.get("$speech/dialogues").ok()[0]["topics"].size())
        assertEquals(1, c.proposals().size)

        val path = "$quality/proposals/${proposal["proposal"].text("id")}"
        assertEquals(400, c.admin.post("$path/confirmation", mapOf("score" to 101, "comment" to "x", "version" to proposal.version())).status)
        val confirmed = c.admin.post("$path/confirmation", mapOf("score" to 70, "comment" to "Fue amable", "version" to proposal.version())).ok()
        assertEquals(70, confirmed["proposal"]["finalScore"].intValue())
        assertEquals(409, c.admin.post("$path/discard", mapOf("reason" to "x", "version" to confirmed.version())).status)
        assertTrue("quality_proposal.confirmed" in actions(c.admin))
        assertEquals(409, c.admin.put("$quality/scorecards/${card.text("id")}", mapOf("plan" to plan, "version" to 9)).status)
        assertEquals(403, c.agent.get("$quality/proposals").status)

        // Al eliminar a la persona se van sus frases; la nota de quien atendió queda.
        val contact = c.admin.get("$chats/conversations/$id").ok()["view"]["conversation"].text("contactId")
        forget(c.admin, contact, "los requisitos, escríbame", "Fue amable", "Ana Pérez", type = "CONTACT")
        assertEquals(70, c.admin.get(path).ok()["proposal"]["finalScore"].intValue())
    }

    @Test fun `an encrypted recording is transcribed and what was said goes with the person`() {
        val c = Center()
        c.admin.post("$speech/topics", mapOf("name" to "Precio", "speaker" to "CUSTOMER", "phrases" to listOf("muy caro"))).ok(201)
        c.admin.post("$quality/scorecards", mapOf("name" to "Venta", "kind" to "CALL", "criteria" to listOf(mapOf("key" to "saludo", "label" to "Saluda", "weight" to 100, "kind" to "SAID", "phrases" to listOf("buenos días"))))).ok(201)
        c.setting("intelligence.transcription", true)
        c.setting("intelligence.ai", true)
        FakeAi.agent = FakeAi.segments(Triple(0.5, 3.0, "Buenos días, le llamo del banco"))
        FakeAi.customer = FakeAi.segments(Triple(4.0, 8.0, "Me parece muy caro para Loja"))
        val rosa = c.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Rosa Quispe", "institutionId" to c.bank)).ok(201)["customer"].text("id")
        val id = c.call(rosa)
        runBlocking { sealer.run() }
        assertEquals("CXV1", Files.readAllBytes(recordings.resolve(c.value("SELECT file FROM telecom_recording")!!)).decodeToString(0, 4))
        c.listen(); c.listen()
        FakeAi.answer = """{"summary":"Le pareció caro","request":"Precio","pending":["Enviar propuesta"]}"""
        c.admin.post("$help/calls/$id/summary").ok()

        val access = "/api/v1/privacy-requests/${privacyRequest(c.admin, "ACCESS", rosa)}"
        c.admin.post("$access/verification", mapOf("proof" to "Cédula", "version" to 1)).ok()
        assertTrue("Me parece muy caro para Loja" in c.admin.get("$access/export").ok()["data"]["Transcripciones"].toString())
        forget(c.admin, rosa, "Rosa Quispe", "caro para Loja", "le llamo del banco", "Le pareció caro", "991234567")
        c.listen()
        assertEquals("DELETED", c.value("SELECT status FROM transcript"))
        assertEquals(100, c.proposals().single()["proposal"]["score"].intValue())
    }

    @Test fun `a recorded call becomes text by speaker, topics and a review that a person confirms`() {
        val c = Center()
        c.admin.post("$speech/topics", mapOf("name" to "Precio", "speaker" to "CUSTOMER", "phrases" to listOf("muy caro"))).ok(201)
        c.admin.post("$quality/scorecards", mapOf("name" to "Venta", "kind" to "CALL", "criteria" to listOf(
            mapOf("key" to "saludo", "label" to "Saluda", "weight" to 50, "kind" to "SAID", "phrases" to listOf("buenos días"), "seconds" to 15), mapOf("key" to "empatia", "label" to "Empatía", "weight" to 50, "kind" to "QUESTION", "question" to "¿Reconoció la objeción?"),
        ))).ok(201)
        FakeAi.agent = FakeAi.segments(Triple(0.5, 3.0, "Buenos días, le llamo del banco"), Triple(20.0, 24.0, "Entiendo su preocupación"), noise = "Subtítulos por la comunidad")
        FakeAi.customer = FakeAi.segments(Triple(4.0, 8.0, "Me parece muy caro, mi número es 0991234567"))
        val id = c.call()
        c.listen()
        assertEquals("0", c.value("SELECT count(*) FROM transcript"))
        assertEquals(404, c.admin.get("$speech/calls/$id/transcript").status)
        c.setting("intelligence.transcription", true)
        // Dos réplicas a la vez no transcriben lo mismo ni proponen dos notas.
        runBlocking { List(3) { async(Dispatchers.IO) { listener.work(c.admin.organization) } }.awaitAll() }
        c.listen()

        val transcript = c.admin.get("$speech/calls/$id/transcript").ok()
        assertEquals(listOf("AGENT", "CUSTOMER", "AGENT"), transcript["turns"].toList().map { it.text("speaker") })
        assertEquals("Me parece muy caro, mi número es [número]", transcript["turns"][1].text("text"))
        assertEquals("1", c.value("SELECT sum(attempts) FROM transcript"))
        assertFalse("0991234567" in c.value("SELECT turns::text FROM transcript")!!)
        assertEquals(12, transcript["talk"]["longestSilence"].intValue())
        assertTrue("transcript.read" in actions(c.admin))

        val proposal = c.proposals().single()
        assertEquals(100, proposal["proposal"]["score"].intValue())
        val path = "$quality/proposals/${proposal["proposal"].text("id")}"
        assertEquals(409, c.admin.post("$path/answers", mapOf("version" to proposal.version())).status)
        c.setting("intelligence.ai", true)
        FakeAi.answer = """{"answers":[{"key":"empatia","answer":"NO","evidence":"Entiendo su preocupación"},{"key":"saludo","answer":"NO","evidence":"x"}]}"""
        val answered = c.admin.post("$path/answers", mapOf("version" to proposal.version())).ok()
        // La IA solo contesta sus preguntas: no cambia lo que midió una regla.
        assertEquals(50, answered["proposal"]["score"].intValue())
        assertEquals("medium", sent()["output_config"].text("effort"))
        assertEquals(409, c.admin.post("$path/confirmation", mapOf("score" to 60, "comment" to "Bien", "version" to proposal.version())).status)
        assertEquals("0", c.value("SELECT count(*) FROM quality_review"))
        c.admin.post("$path/confirmation", mapOf("score" to 60, "comment" to "Bien", "version" to answered.version())).ok()
        assertEquals("60", c.value("SELECT score FROM quality_review WHERE interaction_id = '$id'"))
        FakeAi.answer = """{"summary":"x","request":"Precio","pending":["Enviar propuesta"]}"""
        assertEquals("Precio", c.admin.post("$help/calls/$id/summary").ok()["content"].text("request"))

        // Sin permiso para escuchar no se leen las frases; sin acceso al banco no se ve nada.
        val (supervisor, _) = join(c.admin, role(c.admin, "Supervisa", "contact.supervise", "institutions.all"))
        assertEquals(403, supervisor.get("$speech/calls/$id/transcript").status)
        assertEquals("", supervisor.get("$speech/dialogues").ok()[0]["topics"][0].text("quote"))
        assertTrue(supervisor.get("$quality/proposals").ok()[0]["proposal"]["results"][0]["evidence"].isNull)
        val (outsider, _) = join(c.admin, role(c.admin, "Otro banco", "contact.supervise", "recordings.listen"))
        assertTrue(outsider.get("$speech/dialogues").ok().isEmpty && outsider.get("$quality/proposals").ok().isEmpty)
        assertEquals(404, outsider.get("$speech/calls/$id/transcript").status)
        assertEquals(404, outsider.get(path).status)

        // Al borrarse la grabación se va también lo que se dijo; la nota queda.
        c.sql("UPDATE telecom_recording SET deleted_at = now()")
        c.listen()
        assertEquals(404, c.admin.get("$speech/calls/$id/transcript").status)
        assertEquals("", c.admin.get("$speech/dialogues").ok()[0]["topics"][0].text("quote"))
        val kept = c.admin.get(path).ok()["proposal"]
        assertTrue(kept["results"].toList().all { it["evidence"].isNull } && kept["finalScore"].intValue() == 60)
    }

    @Test fun `a transcription that fails is retried and then given up`() {
        val c = Center()
        c.setting("intelligence.transcription", true)
        c.call()
        FakeAi.deaf = true
        repeat(3) { c.listen(); c.sql("UPDATE transcript SET retry_at = now() - interval '1 s' WHERE status = 'RUNNING'") }
        assertEquals("FAILED", c.value("SELECT status FROM transcript"))
        c.listen()
        assertEquals("3", c.value("SELECT attempts FROM transcript"))
        assertTrue(c.admin.get("$speech/dialogues").ok().isEmpty)
    }

    companion object {
        private val serial = AtomicInteger(10_000)
        private val recordings = Files.createTempDirectory("grabaciones")

        @JvmStatic @DynamicPropertySource
        fun intelligence(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.telephony.recordings-dir") { recordings.toString() }
            registry.add("cx.omnichannel.simulator") { "true" }
            registry.add("cx.ai.key") { "clave-de-mentira" }
            registry.add("cx.ai.url") { FakeAi.url }
            registry.add("cx.transcription.url") { FakeAi.url }
        }
    }
}
