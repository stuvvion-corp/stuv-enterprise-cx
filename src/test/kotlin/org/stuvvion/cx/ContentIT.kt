package org.stuvvion.cx

import java.io.DataInputStream
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.eventually

/** Documentos de los registros, antivirus y base de conocimiento. */
@Tag("integration")
class ContentIT : HttpIT() {
    private fun Person.attach(subject: String, id: String, name: String, bytes: ByteArray, type: String = "application/pdf", extra: String = ""): Reply {
        val result = http.post().uri("/api/v1/documents?subject=$subject&subjectId=$id&name=$name$extra").header("Authorization", "Bearer ${FakeManagement.token(this)}").header("Content-Type", type).bodyValue(bytes)
            .exchange().expectBody(String::class.java).returnResult()
        return Reply(result.status.value(), result.responseBody?.takeIf { it.isNotBlank() }?.let(JSON::readTree) ?: JSON.createObjectNode())
    }
    private fun Person.documents(subject: String, id: String) = get("/api/v1/documents?subject=$subject&subjectId=$id").ok().toList().map { it.text("name") }
    private fun Person.content(id: String) = http.get().uri("/api/v1/documents/$id/content").header("Authorization", "Bearer ${FakeManagement.token(this)}").exchange().expectBody().returnResult()
    private fun pdf(text: String) = "%PDF-1.7 $text".toByteArray()
    private fun customer(admin: Person, name: String, institution: String? = null) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name, "institutionId" to institution)).ok(201)["customer"].text("id")

    @Test fun `each record decides who sees its documents and the customer gathers them all`() {
        val admin = workspace()
        val bank = admin.post("/api/v1/institutions", mapOf("code" to "BAA", "name" to "Banco", "kind" to "BANK")).ok(201).text("id")
        val ana = customer(admin, "Ana", bank)
        val id = admin.attach("CUSTOMER", ana, "cedula.pdf", pdf("uno"), extra = "&note=Frente").ok(201).text("id")
        admin.attach("CUSTOMER", ana, "otra.pdf", pdf("uno")).ok(409) // el mismo archivo
        admin.attach("CUSTOMER", ana, "falso.pdf", "MZ".toByteArray()).ok(400)
        admin.attach("CUSTOMER", ana, "virus.pdf", pdf("EICAR")).ok(400)

        val case = admin.post("/api/v1/cases", mapOf("customerId" to ana, "kind" to "CLAIM", "title" to "No llegó")).ok(201)["view"]["case"].text("id")
        admin.attach("CASE", case, "foto.pdf", pdf("dos")).ok(201)
        assertEquals(listOf("foto.pdf"), admin.documents("CASE", case))
        assertEquals(setOf("cedula.pdf", "foto.pdf"), admin.get("/api/v1/documents/customers/$ana").ok().toList().map { it.text("name") }.toSet())

        // Sin acceso a la institución no existe; con el cliente pero sin casos, solo se ve lo del cliente.
        val (outsider, _) = join(admin, role(admin, "Lector", "customers.read"))
        outsider.get("/api/v1/documents?subject=CUSTOMER&subjectId=$ana").ok(404)
        assertEquals(404, outsider.content(id).status.value())
        val (reader, _) = join(admin, role(admin, "Lector total", "customers.read", "institutions.all"))
        assertEquals(listOf("cedula.pdf"), reader.get("/api/v1/documents/customers/$ana").ok().toList().map { it.text("name") })
        reader.get("/api/v1/documents?subject=CASE&subjectId=$case").ok(403)
        reader.attach("CUSTOMER", ana, "x.pdf", pdf("tres")).ok(403)
        workspace().get("/api/v1/documents?subject=CUSTOMER&subjectId=$ana").ok(404) // otra empresa

        val sent = reader.content(id)
        assertContentEquals(pdf("uno"), sent.responseBody)
        assertTrue(sent.responseHeaders.getFirst("Content-Disposition")!!.startsWith("attachment"))
        eventually("el historial") { admin.get("/api/v1/customers/$ana/timeline").ok().toList().find { it.text("type") == "DocumentAttached" } }
        admin.delete("/api/v1/documents/$id?reason=Equivocado").ok(204)
        assertEquals(emptyList(), admin.documents("CUSTOMER", ana))
        assertEquals(404, admin.content(id).status.value())
        assertTrue(actions(admin).containsAll(listOf("document.attached", "document.downloaded", "document.removed")))
    }

    @Test fun `a file counts as the evidence a queue demands`() {
        val admin = workspace()
        val (ana, anaId) = join(admin, role(admin, "Operador", "tasks.work"))
        val queue = admin.post("/api/v1/operations/queues", mapOf("name" to "Entregas", "memberIds" to listOf(anaId), "evidenceRequired" to true)).ok(201).text("id")
        val task = admin.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "Entregar", "assigneeId" to anaId)).ok(201)["view"]["item"].text("id")
        ana.attach("TASK", task, "nota.pdf", pdf("a")).ok(201)
        ana.post("/api/v1/tasks/$task/completion", mapOf("text" to "Hecho")).ok(409)
        ana.attach("TASK", task, "guia.pdf", pdf("b"), extra = "&evidence=true").ok(201)
        ana.post("/api/v1/tasks/$task/completion", mapOf("text" to "Hecho")).ok()
        ana.attach("TASK", task, "tarde.pdf", pdf("c")).ok(409)
        assertEquals(setOf("nota.pdf", "guia.pdf"), ana.documents("TASK", task).toSet())
    }

    @Test fun `articles are drafted, published by someone else, found without accents and rated`() {
        val admin = workspace()
        val base = "/api/v1/knowledge"
        val (writer, _) = join(admin, role(admin, "Redactor", "knowledge.manage"))
        val (agent, _) = join(admin, role(admin, "Agente", "contact.agent"))
        fun article(title: String, body: String) = mapOf("title" to title, "category" to "Tarjetas", "body" to body, "tags" to listOf("Bloqueo"))
        val draft = writer.post("$base/drafts", mapOf("content" to article("Facturación de tarjetas", "## Pasos\nPara **bloquear** la tarjeta, llama al banco."))).ok(201)["article"]
        val id = draft.text("id")
        assertEquals(0, agent.get("$base/articles").ok().size())
        agent.get("$base/articles/$id").ok(404)
        agent.get("$base/drafts").ok(403)
        writer.post("$base/drafts/$id/publication", mapOf("version" to 1)).ok(403)

        join(admin, role(admin, "Aprobador", "configuration.approve"))
        admin.put("/api/v1/settings/configuration.approvalRequired", mapOf("value" to true, "expectedVersion" to 0)).ok()
        assertEquals(1, admin.post("$base/drafts/$id/publication", mapOf("version" to 1)).ok()["article"]["published"].intValue())
        for (search in listOf("facturacion", "BLOQUEAR tarjeta", "bloqueo")) assertEquals(id, agent.get("$base/articles?search=$search").ok().toList().single().text("id"), search)
        assertEquals(0, agent.get("$base/articles?search=hipoteca").ok().size())
        assertContains(agent.get("$base/articles?search=bloquear").ok()[0].text("excerpt"), "bloquear la tarjeta")
        agent.post("$base/articles/$id/feedback", mapOf("helpful" to false, "comment" to "Falta el número")).ok(204)
        assertFalse(agent.get("$base/articles/$id").ok()["helpful"].booleanValue())
        assertEquals("Falta el número", writer.get("$base/drafts/$id/feedback").ok()[0].text("comment"))

        // Lo que se edita no cambia lo que ve quien atiende hasta publicarlo.
        admin.put("$base/drafts/$id", mapOf("content" to article("Bloqueos", "Texto nuevo"), "version" to 2)).ok()
        assertEquals("Facturación de tarjetas", agent.get("$base/articles/$id").ok()["version"]["content"].text("title"))
        admin.post("$base/drafts/$id/publication", mapOf("version" to 3)).ok(403) // escribió este borrador
        admin.put("$base/drafts/$id", mapOf("content" to article("x", "y"), "version" to 1)).ok(409)
        writer.put("$base/drafts/$id", mapOf("content" to article("Bloqueos", "Texto nuevo"), "version" to 3)).ok()
        admin.post("$base/drafts/$id/publication", mapOf("version" to 4)).ok()
        assertEquals("Bloqueos", agent.get("$base/articles/$id").ok()["version"]["content"].text("title"))
        assertEquals(listOf(2, 1), writer.get("$base/drafts/$id/versions").ok().toList().map { it["number"].intValue() })

        admin.attach("ARTICLE", id, "formulario.pdf", pdf("f")).ok(201)
        assertEquals(listOf("formulario.pdf"), agent.documents("ARTICLE", id))
        admin.post("$base/drafts/$id/archive", mapOf("archived" to true, "version" to 5)).ok()
        assertEquals(0, agent.get("$base/articles").ok().size())
        agent.get("/api/v1/documents?subject=ARTICLE&subjectId=$id").ok(404)
    }

    companion object {
        private val folder = Files.createTempDirectory("documentos")
        /** clamd de mentira: todo lo que diga EICAR es un virus. */
        private val clamd = ServerSocket(0).also { server ->
            thread(isDaemon = true) {
                while (true) server.accept().use { s ->
                    val input = DataInputStream(s.getInputStream())
                    while (input.read() != 0) Unit
                    val content = StringBuilder()
                    while (true) { val n = input.readInt(); if (n == 0) break; content.append(String(input.readNBytes(n), Charsets.ISO_8859_1)) }
                    s.getOutputStream().write((if ("EICAR" in content) "stream: Eicar FOUND" else "stream: OK").toByteArray())
                }
            }
        }

        @JvmStatic @DynamicPropertySource
        fun content(registry: DynamicPropertyRegistry) {
            registry.add("cx.omnichannel.attachments-dir") { folder.toString() }
            registry.add("cx.ingestion.clamav") { "127.0.0.1:${clamd.localPort}" }
        }
    }
}
