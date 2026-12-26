package org.stuvvion.cx

import java.nio.file.Files
import java.sql.SQLException
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.cx.privacy.application.PrivacySweeper
import org.stuvvion.cx.shared.adapter.AesSecretBox
import org.stuvvion.cx.shared.adapter.KeyRotation
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.SecureIT
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Derechos de las personas sobre sus datos y plazos de conservación. Los recorridos de cada módulo comprueban además que lo suyo se elimina ([forget]). */
@Tag("integration")
class PrivacyIT : SecureIT() {
    @Autowired lateinit var sweeper: PrivacySweeper
    @Autowired lateinit var db: DatabaseClient
    @Autowired lateinit var tx: TenantTransaction
    @Autowired lateinit var search: TenantSearch
    private val base = "/api/v1/privacy-requests"
    private val today get() = LocalDate.now(ZoneId.of("America/Guayaquil"))

    private fun customer(admin: Person, name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + extra).ok(201)["customer"].text("id")
    private fun me(admin: Person) = admin.get("/api/v1/members").ok().toList().first { it.text("email") == admin.email }.text("id")
    private fun JsonNode.version() = this["version"].longValue()
    private fun Person.act(id: String, step: String, version: Int, vararg extra: Pair<String, Any?>) = post("$base/$id/$step", mapOf("version" to version) + extra)

    /** Conversación cerrada con un archivo. Devuelve su identificador. */
    private fun conversation(admin: Person, customer: String?, text: String): String {
        admin.post("/api/v1/contact-center/suggested")
        val dispositions = admin.get("/api/v1/contact-center/dispositions").ok().toList()
        val roots = dispositions.filter { it["plan"]["parentId"].isNull }.map { it.text("id") }
        val reason = dispositions.first { it["plan"].text("name") == "Venta" }.text("id")
        val queue = admin.post("/api/v1/contact-center/queues", mapOf("name" to "Cola ${UUID.randomUUID()}", "skills" to emptyList<String>(), "agentIds" to listOf(me(admin)))).ok(201).text("id")
        val plan = mapOf("name" to "WhatsApp ${UUID.randomUUID()}", "provider" to "simulated", "queueId" to queue, "dispositionIds" to roots)
        val channel = admin.post("/api/v1/omnichannel/channels", mapOf("kind" to "WHATSAPP", "plan" to plan, "secret" to "clave-de-prueba-larga")).ok(201)["channel"].text("id")
        val id = admin.post("/api/v1/omnichannel/channels/$channel/simulate", mapOf("from" to "0998887766", "name" to "Rosita", "text" to text)).ok().text("conversationId")
        val path = "/api/v1/omnichannel/conversations/$id"
        admin.post("$path/claim").ok()
        val file = http.post().uri { it.path("$path/attachments").queryParam("name", "cedula-rosita.pdf").build() }.header("Authorization", "Bearer ${FakeManagement.token(admin)}")
            .header("Content-Type", "application/pdf").bodyValue("%PDF-datos".toByteArray()).exchange().expectBody(String::class.java).returnResult().let { assertEquals(201, it.status.value(), it.responseBody); JSON.readTree(it.responseBody).text("id") }
        admin.post("$path/messages", mapOf("text" to "Hola Rosita", "attachmentIds" to listOf(file))).ok()
        if (customer != null) admin.post("$path/customer", mapOf("customerId" to customer)).ok()
        admin.post("$path/close", mapOf("dispositionId" to reason, "notes" to "Rosita quedó conforme")).ok(204)
        return id
    }
    private fun files() = Files.walk(attachments).use { it.filter(Files::isRegularFile).count() }

    @Test fun `every table that points at a person says how it is exported and erased`() {
        // Lo que cuelga de una tabla registrada y no tiene datos de la persona, con su razón.
        val exempt = setOf(
            "finding", // hallazgos sobre campañas, colas y estados: solo totales
            "inbox_event", // qué aviso ya se procesó
            "telecom_menu_choice", // qué opción marcó en el menú
            "outbound_click", // qué enlace se abrió, de un mensaje que ya no dice a quién fue
            "automation_mark", // cuándo actuó una regla
            "telecom_attempt", // por qué troncal salió la llamada y cómo terminó
            "revenue_line", "revenue_operation", "revenue_queue", "revenue_adjustment", "reconciliation_item", // cuentas con el banco: importes y su motivo, por referencia de la operación
        )
        val missing = TestDatabase.connect(TestDatabase.MIGRATOR).use { c ->
            c.createStatement().executeQuery(
                """SELECT DISTINCT f.conrelid::regclass::text AS child, f.confrelid::regclass::text AS parent FROM pg_constraint f JOIN privacy_table p ON p.name = f.confrelid::regclass::text
                   WHERE f.contype = 'f' AND NOT EXISTS (SELECT 1 FROM privacy_table q WHERE q.name = f.conrelid::regclass::text) ORDER BY 1""",
            ).let { r -> generateSequence { if (r.next()) r.getString(1) to r.getString(2) else null }.toList() }
        }.filter { it.first !in exempt }
        assertEquals(emptyList(), missing, "Regístrala en privacy_table (V33) o explica aquí por qué no tiene datos de la persona.")
    }

    @Test fun `a person is erased from everything she touched and the business keeps its figures`() {
        val admin = workspace()
        admin.post("/api/v1/pipeline-stages/suggested").ok(201)
        val lead = admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Rosita Quispe", "email" to "rosita@correo.ec", "phone" to "0998887766", "interest" to "Quiere viajar", "consentChannels" to listOf("EMAIL"))).ok(201)["lead"]
        val qualified = admin.post("/api/v1/leads/${lead.text("id")}/status", mapOf("status" to "QUALIFIED", "version" to lead.version())).ok()["lead"]
        val id = admin.post("/api/v1/leads/${lead.text("id")}/conversion", mapOf("opportunityName" to "Tarjeta de Rosita", "amount" to "900", "version" to qualified.version())).ok()["lead"].text("customerId")
        assertEquals(409, admin.post(base, mapOf("kind" to "ACCESS", "subjectType" to "LEAD", "subjectId" to lead.text("id"), "requester" to "x", "replyTo" to "x", "receivedOn" to "$today")).status, "se pide desde la ficha")
        // Una segunda ficha de la misma persona, unida después.
        val other = customer(admin, "Rosa Quispe", "documentType" to "CEDULA", "documentNumber" to "1710034065", "phone" to "0998887766")
        val match = admin.get("/api/v1/customer-matches").ok().toList().single()
        admin.post("/api/v1/customer-matches/${match.text("id")}/merge", mapOf("survivorId" to id)).ok()
        admin.post("/api/v1/customers/$id/products", mapOf("kind" to "ACCOUNT", "name" to "Ahorros", "reference" to "2200998877")).let { if (it.status >= 400) error(it.body.toString()) }
        admin.post("/api/v1/customers/$id/interactions", mapOf("type" to "CALL", "text" to "Contó que se muda")).ok(204)
        admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "VOICE", "purpose" to "SALES", "granted" to true, "evidence" to "Audio de Rosita")).ok()
        val activity = admin.post("/api/v1/activities", mapOf("customerId" to id, "type" to "CALL", "subject" to "Llamar a Rosita", "dueOn" to "$today")).ok(201)["activity"].text("id")
        admin.post("/api/v1/activities/$activity/completion", mapOf("outcome" to "Aceptó Rosita")).ok()
        val opportunity = admin.get("/api/v1/opportunities?customerId=$id").ok().toList().single()["opportunity"]
        admin.post("/api/v1/opportunities/${opportunity.text("id")}/win", mapOf("product" to "Tarjeta oro", "amount" to "900.00", "externalReference" to "F-77", "version" to 1)).ok()
        val queue = admin.post("/api/v1/operations/queues", mapOf("name" to "Entregas", "memberIds" to listOf(me(admin)))).ok(201).text("id")
        val task = admin.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "Visitar a Rosita", "customerId" to id)).ok(201)["view"]["item"].text("id")
        admin.post("/api/v1/tasks/$task/take").ok()
        admin.post("/api/v1/tasks/$task/completion", mapOf("text" to "La recibió Rosita")).ok()
        val stored = files()
        conversation(admin, id, "Soy Rosita, vivo en Loja")
        assertEquals(stored + 1, files())
        val neighbour = customer(admin, "Vecino Pérez", "phone" to "0991110000")

        // Primero pide saber qué hay de ella.
        val access = privacyRequest(admin, "ACCESS", other)
        assertEquals(409, admin.get("$base/$access/export").status, "antes hay que comprobar quién lo pide")
        admin.act(access, "verification", 1, "proof" to "Videollamada con cédula").ok()
        val data = admin.get("$base/$access/export").ok()["data"]
        assertEquals(setOf("Rosita Quispe", "Rosa Quispe"), data["Ficha"].toList().map { it.text("nombre") }.toSet())
        assertContains(data["Mensajes"].toList().map { it.text("texto") }, "Soy Rosita, vivo en Loja")
        assertContains(data["Datos de contacto"].toList().map { it.text("valor") }, "rosita@correo.ec")
        assertFalse("Vecino" in data.toString())
        admin.act(access, "fulfilment", 2, "text" to "Se le envió el archivo").ok()
        assertContains(actions(admin), "privacy_request.exported")

        val needles = arrayOf("Rosita", "Rosa Quispe", "998887766", "1710034065", "2200998877", "vivo en Loja", "se muda", "Quiere viajar")
        forget(admin, other, *needles)
        assertEquals(stored, files(), "el archivo también se borró del disco")
        assertEquals("Persona eliminada", admin.get("/api/v1/customers/$id").ok()["customer"].text("name"))
        assertEquals("900.00", admin.get("/api/v1/growth/summary").ok().text("revenue"))
        assertEquals("F-77", admin.get("/api/v1/sales?customerId=$id").ok().toList().single()["sale"].text("externalReference"))
        assertContains(actions(admin), "customer.created")
        assertEquals("+593991110000", admin.get("/api/v1/customers/$neighbour").ok()["contacts"].single().text("value"))
        // Vuelve a escribir: es alguien nuevo.
        customer(admin, "Rosita Quispe", "documentType" to "CEDULA", "documentNumber" to "1710034065")
    }

    @Test fun `documents, sent messages, reviews and what was told to other systems are erased too`() {
        val admin = workspace()
        val id = customer(admin, "Rosita Quispe", "phone" to "0998887766")
        val conversation = conversation(admin, id, "Hola")
        val stored = files()
        http.post().uri { it.path("/api/v1/documents").queryParam("subject", "CUSTOMER").queryParam("subjectId", id).queryParam("name", "cedula-rosita.pdf").queryParam("note", "La trajo Rosita").build() }
            .header("Authorization", "Bearer ${FakeManagement.token(admin)}").header("Content-Type", "application/pdf").bodyValue("%PDF-cedula".toByteArray()).exchange().expectStatus().isCreated
        assertEquals(stored + 1, files())
        val queue = admin.post("/api/v1/operations/queues", mapOf("name" to "Entregas", "memberIds" to listOf(me(admin)))).ok(201).text("id")
        val task = admin.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "Visita", "customerId" to id)).ok(201)["view"]["item"].text("id")
        admin.post("/api/v1/tasks/$task/take").ok()
        admin.post("/api/v1/tasks/$task/completion", mapOf("text" to "Listo")).ok()
        val card = UUID.randomUUID(); val integration = UUID.randomUUID(); val space = admin.organization
        owned(
            "INSERT INTO outbound_message (id, tenant_id, channel_id, customer_id, address, name, purpose, source, body, status, next_attempt_at, created_at) SELECT gen_random_uuid(), tenant_id, channel_id, '$id', '+593998887766', 'Rosita', 'SERVICE', 'NOTICE', 'Rosita, tu tarjeta llegó', 'PENDING', now() + interval '1 day', now() FROM conversation WHERE id = '$conversation'",
            "INSERT INTO address_block VALUES ('$space', 'EMAIL', 'otra@correo.ec', 'OPTOUT', now())",
            "INSERT INTO work_scorecard (id, tenant_id, name, criteria, active) VALUES ('$card', '$space', 'Pauta', '[]', true)",
            "INSERT INTO work_review SELECT tenant_id, id, '$card', '${me(admin)}', 90, '[]', 'Trató bien a Rosita', 'ana', now() FROM work_item WHERE id = '$task'",
            "INSERT INTO integration (id, tenant_id, name, url, events, secret, active, created_by) VALUES ('$integration', '$space', 'ERP', 'https://erp.andino.ec', '{}', '\\x${AesSecretBox(SERVER_KEY).seal("clave", integration).toHexString()}', false, 'ana')",
            "INSERT INTO integration_delivery (id, tenant_id, integration_id, type, body, status, next_attempt_at, created_at) VALUES (gen_random_uuid(), '$space', '$integration', 'customer.created', '{\"entityId\":\"$id\",\"data\":{\"name\":\"Rosita\"}}', 'PENDING', now() + interval '1 day', now())",
        )
        forget(admin, id, "Rosita", "998887766", "cedula")
        assertEquals(stored - 1, files(), "tampoco quedan el documento ni el adjunto en el disco")
        assertTrue(TestDatabase.findText(space, listOf("otra@correo.ec")).isNotEmpty(), "lo de otras personas no se toca")
    }

    @Test fun `someone who only wrote to a channel can also be erased`() {
        val admin = workspace()
        val id = conversation(admin, null, "Vivo en Cuenca")
        val contact = admin.get("/api/v1/omnichannel/conversations/$id").ok()["view"]["conversation"].text("contactId")
        forget(admin, contact, "998887766", "Rosita", "Vivo en Cuenca", type = "CONTACT")
        val lead = admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Pedro Zambrano", "phone" to "0991231231")).ok(201)["lead"].text("id")
        forget(admin, lead, "Zambrano", "991231231", type = "LEAD")
    }

    @Test fun `an erasure needs proof of identity and another person`() {
        val admin = workspace()
        val (ana, _) = join(admin, role(admin, "Protección de datos", "privacy.manage", "customers.read"), "ana")
        val (reader, _) = join(admin, role(admin, "Lectura", "customers.read"), "luis")
        val id = customer(admin, "Rosa Vera")
        assertEquals(403, reader.post(base, emptyMap<String, Any>()).status.let { if (it == 400) 403 else it })
        assertEquals(403, reader.get(base).status)
        val request = privacyRequest(ana, "ERASURE", id)
        val seen = ana.get("$base/$request").ok()
        assertEquals("${today.plusDays(15)}", seen["request"].text("dueOn"))
        assertContains(seen["inventory"].toList().map { it.text("label") }, "Ficha")

        assertEquals(409, ana.act(request, "approval", 1).status)
        ana.act(request, "verification", 1, "proof" to "Correo registrado").ok()
        assertEquals(409, ana.act(request, "fulfilment", 2, "text" to "Listo").status, "sin aprobar")
        assertEquals(403, ana.act(request, "approval", 2).status, "la registró esa misma persona")
        admin.act(request, "approval", 2).ok()
        assertEquals(409, ana.act(request, "fulfilment", 2, "text" to "Listo").status, "versión vieja")

        // Una persona que la está atendiendo la reservó.
        val lock = admin.post("/api/v1/locks", mapOf("resources" to listOf(mapOf("type" to "customer", "id" to id)), "reason" to "cobro", "minutes" to 5)).ok(201).single()
        assertEquals(409, ana.act(request, "fulfilment", 3, "text" to "Listo").status)
        admin.post("/api/v1/locks/${lock.text("id")}/release", mapOf("fence" to lock["fence"].longValue())).ok(204)
        eventually("la eliminación") { ana.act(request, "fulfilment", 3, "text" to "Listo").takeIf { it.status == 200 } }
        assertEquals(409, admin.act(request, "rejection", 4, "text" to "x").status)
        assertEquals(4, ana.get("$base/$request").ok()["entries"].size())

        val stranger = workspace()
        assertEquals(404, stranger.get("$base/$request").status)
        assertEquals(404, stranger.post(base, mapOf("kind" to "ERASURE", "subjectType" to "CUSTOMER", "subjectId" to id, "requester" to "x", "replyTo" to "x", "receivedOn" to "$today")).status)
    }

    @Test fun `who objects is no longer contacted to sell`() {
        val admin = workspace()
        val id = customer(admin, "Rosa Vera", "phone" to "0991234567")
        admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "VOICE", "purpose" to "SALES", "granted" to true, "evidence" to "Formulario")).ok()
        admin.post("/api/v1/customers/$id/consents", mapOf("channel" to "VOICE", "purpose" to "SERVICE", "granted" to true, "evidence" to "Formulario")).ok()
        val request = privacyRequest(admin, "OPPOSITION", id)
        admin.act(request, "verification", 1, "proof" to "Llamó desde su número").ok()
        admin.act(request, "fulfilment", 2, "text" to "No te llamaremos para vender").ok()
        val granted = admin.get("/api/v1/customers/$id").ok()["consents"].toList().filter { it["granted"].booleanValue() }.map { it.text("purpose") }
        assertEquals(listOf("SERVICE"), granted)
    }

    @Test fun `what outlives its retention period is removed and the rest stays`() {
        val admin = workspace()
        for (bad in listOf("audit=30", "conversations=5", "nada=90", "calls", "calls=99999")) assertEquals(400, admin.put("/api/v1/settings/privacy.retentionDays", mapOf("value" to listOf(bad), "expectedVersion" to 0)).status, bad)
        val stored = files()
        val old = conversation(admin, null, "Mensaje antiguo")
        val fresh = conversation(admin, null, "Mensaje reciente")
        val lead = admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Pedro Zambrano", "phone" to "0991231231")).ok(201)["lead"]
        admin.post("/api/v1/leads/${lead.text("id")}/status", mapOf("status" to "DISCARDED", "reason" to "No contesta", "version" to 1)).ok()
        owned("ALTER TABLE conversation DISABLE TRIGGER USER", "UPDATE conversation SET closed_at = closed_at - interval '100 days' WHERE id = '$old'", "ALTER TABLE conversation ENABLE TRIGGER USER", "UPDATE lead SET created_at = created_at - interval '100 days' WHERE id = '${lead.text("id")}'")
        runBlocking { sweeper.run() }
        assertTrue(TestDatabase.findText(admin.organization, listOf("Mensaje antiguo")).isNotEmpty(), "sin plazo configurado no se elimina nada")

        admin.set("privacy.retentionDays", listOf("conversations=90", "leads=60"))
        runBlocking { sweeper.run(); sweeper.run() }
        assertEquals(emptyMap(), TestDatabase.findText(admin.organization, listOf("Mensaje antiguo", "Zambrano")))
        assertEquals(stored + 1, files())
        assertContains(admin.get("/api/v1/omnichannel/conversations/$fresh").ok()["messages"].toList().map { it["message"].text("body") }, "Mensaje reciente")
        assertEquals("CLOSED", admin.get("/api/v1/omnichannel/conversations/$old").ok()["view"]["conversation"].text("status"))
    }

    @Test fun `files are kept encrypted and every secret moves to a new server key`() {
        val admin = workspace()
        val before = Files.walk(attachments).use { it.filter(Files::isRegularFile).toList() }.toSet()
        val id = conversation(admin, null, "Hola")
        val stored = Files.walk(attachments).use { it.filter(Files::isRegularFile).toList() }.single { it !in before }
        assertEquals("CXV1", Files.readAllBytes(stored).decodeToString(0, 4))
        fun file() = admin.get("/api/v1/omnichannel/conversations/$id").ok()["messages"].toList().flatMap { it["attachments"].toList() }.single().text("id").let { file ->
            http.get().uri("/api/v1/omnichannel/conversations/$id/attachments/$file").header("Authorization", "Bearer ${FakeManagement.token(admin)}").exchange().expectBody(String::class.java).returnResult().responseBody
        }
        assertEquals("%PDF-datos", file())

        val columns = TestDatabase.superuser().use { c ->
            c.createStatement().executeQuery("SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' AND data_type = 'bytea'").let { r -> generateSequence { if (r.next()) r.getString(1) to r.getString(2) else null }.toSet() }
        }
        // Lo demás no se cifra con la clave del servidor: huellas, audios de la empresa y originales, que usan la clave del espacio.
        val others = setOf("channel_contact" to "token_hash", "telecom_audio" to "content", "import_file_chunk" to "data", "api_key" to "hash", "landing_image" to "content")
        assertEquals(columns - others, KeyRotation.covered, "Una columna cifrada nueva se agrega a KeyRotation.")

        val newKey = "bnVldmEtY2xhdmUtbnVldmEtY2xhdmUtbnVldmEtMzI="
        val rotating = AesSecretBox(newKey, listOf(SERVER_KEY))
        try {
            assertTrue(runBlocking { KeyRotation(db, search, tx, rotating).rotate() }.let { it.renewed >= 2 && it.unreadable == 0 })
            assertEquals(KeyRotation.Outcome(0, 0), runBlocking { KeyRotation(db, search, tx, AesSecretBox(newKey)).rotate() }, "la anterior ya no hace falta")
        } finally {
            // Las demás pruebas de este proceso siguen con la clave de siempre.
            runBlocking { KeyRotation(db, search, tx, AesSecretBox(SERVER_KEY, listOf(newKey))).rotate() }
        }
        assertEquals("%PDF-datos", file())
    }

    @Test fun `the application role can neither erase on its own nor rewrite history`() {
        val admin = workspace()
        val id = customer(admin, "Rosa Vera")
        val request = privacyRequest(admin, "ERASURE", id)
        for (statement in listOf(
            "SELECT erase_person('$request')", // sin aprobar
            "INSERT INTO retention_table VALUES ('audit', 'customer', 99, 'true', 'DELETE', 1, NULL)", "UPDATE privacy_table SET match = 'true'", "DELETE FROM privacy_request",
            "SET app.erasing = 'on'; DELETE FROM audit_event", "SET app.erasing = 'on'; UPDATE customer_timeline SET text = 'x'",
        )) assertFailsWith<SQLException>(statement) {
            TestDatabase.connect(TestDatabase.APP).use { c -> c.createStatement().execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)"); c.createStatement().execute(statement) }
        }
        assertEquals("Rosa Vera", admin.get("/api/v1/customers/$id").ok()["customer"].text("name"))
    }

    private fun owned(vararg statements: String) = TestDatabase.superuser().use { c -> statements.forEach { c.createStatement().execute(it) } }
}
