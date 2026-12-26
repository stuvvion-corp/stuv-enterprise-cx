package org.stuvvion.cx

import com.icegreen.greenmail.user.GreenMailUser
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.ingestion.application.BatchRepository
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 7: ingesta por la aplicación, API, SFTP y correo, y portal bancario. */
@Tag("integration")
class IngestionIT : HttpIT() {
    private val base = "/api/v1/ingestion"

    private fun raw(method: HttpMethod, path: String, content: ByteArray? = null, vararg headers: Pair<String, String>): Pair<Int, ByteArray> {
        val request = http.method(method).uri(path)
        headers.forEach { (k, v) -> request.header(k, v) }
        val result = (if (content == null) request.exchange() else request.header("Content-Type", "application/octet-stream").bodyValue(content).exchange()).expectBody(ByteArray::class.java).returnResult()
        return result.status.value() to (result.responseBody ?: ByteArray(0))
    }
    private fun Person.send(path: String, content: ByteArray, status: Int = 201): JsonNode = raw(HttpMethod.POST, path, content, "Authorization" to "Bearer ${FakeManagement.token(this)}").let { (code, body) ->
        assertEquals(status, code, body.decodeToString()); JSON.readTree(body)
    }
    private fun Person.download(path: String, status: Int = 200): String = raw(HttpMethod.GET, path, null, "Authorization" to "Bearer ${FakeManagement.token(this)}").let { (code, body) -> assertEquals(status, code, body.decodeToString()); body.decodeToString() }

    private fun column(field: String, vararg extra: Pair<String, Any?>) = mapOf("field" to field, "label" to field, "header" to field) + extra
    private val people = mapOf(
        "target" to "CUSTOMERS", "format" to "DELIMITED", "headerRow" to 1, "firstRow" to 2,
        "columns" to listOf(column("nombre", "required" to true), column("documento", "type" to "DOCUMENT", "sensitive" to true, "required" to true), column("telefono", "type" to "PHONE")),
    )
    private fun answers(vararg extra: Pair<String, Any?>) = mapOf(
        "target" to "RECORDS", "format" to "DELIMITED", "headerRow" to 1, "firstRow" to 2, "columns" to listOf(column("solicitud", "key" to true), column("estado", "allowed" to listOf("APROBADA", "NEGADA"))),
    ) + extra

    private inner class Space {
        val admin = workspace()
        val a = institution("AAA")
        val b = institution("BBB")
        fun institution(code: String) = admin.post("/api/v1/institutions", mapOf("code" to code, "name" to "Banco $code", "kind" to "BANK")).ok(201).text("id")
        fun template(institution: String?, plan: Map<String, Any?>, name: String = "Plantilla"): String {
            val id = admin.post("$base/templates", mapOf("institutionId" to institution, "name" to name, "plan" to plan)).ok(201).text("id")
            admin.post("$base/templates/$id/versions/1/publication").ok()
            return id
        }
        fun upload(text: String, institution: String? = a, name: String = "archivo-${serial.incrementAndGet()}.csv", who: Person = admin): String =
            who.send("$base/files?name=$name" + (institution?.let { "&institutionId=$it" } ?: ""), text.toByteArray())["batch"].text("id")
        fun settled(id: String, who: Person = admin): JsonNode = eventually("el lote $id") { who.get("$base/batches/$id").ok()["summary"].takeIf { it["batch"].text("status") !in setOf("RECEIVED", "VALIDATING", "APPLYING") } }
        fun status(id: String) = settled(id)["batch"].text("status")
        fun rows(id: String, who: Person = admin) = who.get("$base/batches/$id/rows").ok().toList()
        fun bank(institution: String, vararg permissions: String): Pair<Person, String> {
            val (person, id) = join(admin, role(admin, "Banco ${serial.incrementAndGet()}", "bank.portal", *permissions), "banco")
            val now = admin.get("/api/v1/institutions").ok().toList().first { it.text("id") == institution }.texts("memberIds")
            admin.put("/api/v1/institutions/$institution/members", mapOf("memberIds" to now + id)).ok()
            return person to id
        }
        fun batches(who: Person = admin) = who.get("$base/batches").ok().toList().map { it["batch"] }
    }
    private fun JsonNode.cell(field: String) = this["cells"].toList().first { it.text("field") == field }

    @Test fun `a file becomes customers after a person reviews it`() {
        val s = Space()
        s.template(s.a, people)
        val id = s.upload("nombre;documento;telefono\nAna Paz;0102030400;0991234567\nLuis;0102030401;0991234568\nAna otra vez;0102030400;\n")
        val batch = s.settled(id)["batch"]
        assertEquals("REVIEW", batch.text("status"))
        assertEquals(listOf(3, 2, 1), listOf("total", "valid", "rejected").map { batch["counts"][it].intValue() })
        assertEquals("CLEAN", batch.text("scan"))
        val bad = s.rows(id).first { it.text("status") == "REJECTED" }
        assertEquals("0102030401", bad.cell("documento").text("original"))
        assertTrue(bad["issues"].size() == 1)

        val fixed = s.admin.put("$base/batches/$id/rows/3", mapOf("values" to mapOf("documento" to "1710034065"), "version" to 1)).ok()
        assertEquals("VALID", fixed.text("status"))
        assertEquals("0102030401" to "1710034065", fixed.cell("documento").let { it.text("original") to it.text("value") })
        s.admin.put("$base/batches/$id/rows/3", mapOf("values" to mapOf("documento" to "1710034065"), "version" to 1)).ok(409)
        s.admin.post("$base/batches/$id/approval").ok()
        val done = s.settled(id)["batch"]
        assertEquals("COMPLETED", done.text("status"))
        assertEquals(2 to 1, done["counts"]["applied"].intValue() to done["counts"]["existing"].intValue())
        assertEquals(2, s.admin.get("/api/v1/customers").ok().size())
        s.admin.put("$base/batches/$id/rows/3", mapOf("values" to mapOf("documento" to "1710034065"), "version" to 2)).ok(409)

        // El original no cambió.
        assertContains(s.admin.download("$base/batches/$id/file"), "Luis;0102030401")
        val report = s.admin.download("$base/batches/$id/report")
        assertContains(report, "\"3\";\"Aceptado\";\"Luis\";\"1710034065\"")
        assertContains(report, "Ya existía")
        assertTrue(actions(s.admin).containsAll(listOf("import_batch.received", "import_batch.row_corrected", "import_batch.approved", "import_batch.completed", "import_batch.downloaded", "import_template.published")))

        // Sin permiso para datos completos: enmascarados y sin original.
        val (viewer, viewerId) = join(s.admin, role(s.admin, "Lector", "ingestion.read"))
        viewer.get("$base/batches/$id").ok(404)
        s.admin.put("/api/v1/institutions/${s.a}/members", mapOf("memberIds" to listOf(viewerId))).ok()
        assertEquals("••••••0400", s.rows(id, viewer)[0].cell("documento").text("value"))
        viewer.download("$base/batches/$id/file", 403)
        assertFalse("0102030400" in viewer.download("$base/batches/$id/report"))
        viewer.post("$base/batches/$id/discard", mapOf("reason" to "x")).ok(403)

        // Quien pide que lo eliminen desaparece también de los registros del lote; el resto del archivo sigue igual.
        val luis = s.admin.get("/api/v1/customers?search=Luis").ok().toList().firstOrNull()?.text("id") ?: s.admin.get("/api/v1/customers?search=1710034065").ok().toList().single().text("id")
        forget(s.admin, luis, "Luis", "0102030401", "1710034065", "991234568")
        assertEquals("Ana Paz", s.rows(id)[0].cell("nombre").text("value"))
        assertTrue(s.rows(id).first { it["number"].intValue() == 3 }.cell("nombre")["value"].isNull)
    }

    @Test fun `each bank sees only its own files`() {
        val s = Space()
        s.template(s.a, answers())
        s.template(s.b, answers())
        val (ana, _) = s.bank(s.a, "bank.upload", "bank.correct")
        val (beto, _) = s.bank(s.b, "bank.upload")
        val stranger = Space().admin
        val mine = s.upload("solicitud;estado\n0001;APROBADA\n0002;RARA\n", s.a, who = ana)
        val own = s.upload("a;b\n1;2\n", null)
        assertEquals("REVIEW", s.status(mine))
        assertEquals(listOf(mine), s.batches(ana).map { it.text("id") })
        assertEquals(emptyList(), s.batches(beto))
        assertEquals(2, s.batches().size)
        for (who in listOf(beto, stranger)) {
            for (path in listOf("", "/rows", "/history", "/file", "/report")) who.get("$base/batches/$mine$path").ok(404)
            if (who == beto) who.post("$base/batches/$mine/notes", mapOf("text" to "hola")).ok(404)
        }
        ana.get("$base/batches/$own").ok(404)
        ana.send("$base/files?name=x.csv&institutionId=${s.b}", "x".toByteArray(), 400)
        ana.send("$base/files?name=x.csv", "x".toByteArray(), 400)
        assertEquals("1", ana.get("$base/totals").ok()["REVIEW"].toString())

        // El banco corrige y comenta lo suyo, pero no aprueba ni libera.
        beto.put("$base/batches/$mine/rows/3", mapOf("values" to mapOf("estado" to "NEGADA"), "version" to 1)).ok(403)
        ana.put("$base/batches/$mine/rows/3", mapOf("values" to mapOf("estado" to "NEGADA"), "version" to 1)).ok()
        ana.post("$base/batches/$mine/notes", mapOf("text" to "La 0002 se negó ayer")).ok(201)
        for (action in listOf("approval", "discard", "release")) ana.post("$base/batches/$mine/$action", mapOf("reason" to "x")).ok(403)
        ana.get("$base/channels").ok(403)
        ana.get("/api/v1/customers").ok(403)
        s.admin.post("$base/batches/$mine/approval").ok()
        assertEquals("COMPLETED", s.status(mine))
        assertEquals(1, ana.get("$base/records?search=0002").ok().size())
        assertEquals(0, beto.get("$base/records?search=0002").ok().size())
        assertEquals(0, ana.get("$base/records?search=%25").ok().size())
        assertEquals(listOf(s.a), ana.get("/api/v1/portal").ok()["institutions"].toList().map { it.text("id") })
    }

    @Test fun `a new template version never alters what was already read`() {
        val s = Space()
        val template = s.template(s.a, answers())
        val old = s.upload("solicitud;estado\n1;APROBADA\n")
        assertEquals("REVIEW", s.status(old))
        val (author, authorId) = join(s.admin, role(s.admin, "Autor", "ingestion.templates", "ingestion.approve", "ingestion.read"))
        s.admin.put("/api/v1/institutions/${s.a}/members", mapOf("memberIds" to listOf(authorId))).ok()
        val stricter = answers("columns" to listOf(column("solicitud", "key" to true, "minLength" to 4), column("estado")))
        assertEquals(2, author.post("$base/templates/$template/versions", mapOf("plan" to stricter)).ok(201)["number"].intValue())
        author.post("$base/templates/$template/versions/2/publication").ok(403)
        assertEquals("REVIEW", s.status(s.upload("solicitud;estado\n2;APROBADA\n").also { assertEquals(1, s.settled(it)["batch"]["templateVersion"].intValue()) }))
        val test = author.send("$base/templates/$template/versions/2/test?name=x.csv", "solicitud;estado\n1;X\n".toByteArray(), 200)
        assertEquals(1, test["rejected"].intValue())
        s.admin.post("$base/templates/$template/versions/2/publication").ok()
        assertEquals(1, s.settled(s.upload("solicitud;estado\n3;APROBADA\n"))["batch"]["counts"]["rejected"].intValue())
        assertEquals(1, s.settled(old)["batch"]["templateVersion"].intValue())
        assertEquals("VALID", s.rows(old).single().text("status"))
        assertEquals(3, s.admin.post("$base/templates/$template/versions/1/restoration").ok()["publishedVersion"].intValue())
        assertEquals(listOf("PUBLISHED", "RETIRED", "RETIRED"), s.admin.get("$base/templates/$template/versions").ok().toList().map { it.text("status") })
        TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().use { it.execute("SELECT set_config('app.tenant_id', '${s.admin.organization}', false)") }
            for (sql in listOf("UPDATE import_template_version SET plan = '{}'", "DELETE FROM import_file", "UPDATE import_file_chunk SET position = 9", "UPDATE import_row SET raw = '{}'", "DELETE FROM import_log")) assertFails(sql) { c.createStatement().use { it.execute(sql) } }
        }
    }

    @Test fun `suspicious files wait in quarantine`() {
        val s = Space()
        s.template(s.a, answers())
        val text = "solicitud;estado\n1;APROBADA\n"
        val first = s.upload(text)
        s.status(first)
        val again = s.upload(text, name = "otro-nombre.csv")
        assertEquals("QUARANTINED" to "DUPLICATE", s.settled(again)["batch"].let { it.text("status") to it.text("quarantine") })
        s.admin.post("$base/batches/$again/approval").ok(409)
        s.admin.post("$base/batches/$again/release", mapOf("reason" to "Lo pidió el banco")).ok()
        assertEquals("REVIEW", s.status(again))
        // El mismo archivo de otra institución no es un duplicado, y nadie se entera de que existe.
        assertEquals("NEEDS_TEMPLATE", s.status(s.upload(text, s.b)))

        val infected = s.upload("solicitud;estado\nEICAR-PRUEBA;APROBADA\n")
        assertEquals("INFECTED", s.settled(infected)["batch"].text("quarantine"))
        s.admin.post("$base/batches/$infected/release", mapOf("reason" to "x")).ok(409)
        s.admin.download("$base/batches/$infected/file", 409)
        assertEquals("SUSPICIOUS", s.settled(s.upload("echo", name = "a.exe"))["batch"].text("quarantine"))
        s.admin.send("$base/files?name=grande.csv&institutionId=${s.a}", ByteArray(2_200_000) { 65 }, 400)
    }

    @Test fun `a ZIP is opened and each file follows its own way`() {
        val s = Space()
        s.template(s.a, answers())
        val bytes = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { z -> for ((n, t) in listOf("1.csv" to "solicitud;estado\n1;NEGADA\n", "2.txt" to "otra cosa\n")) { z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } } }.toByteArray()
        val id = s.admin.send("$base/files?name=lote.zip&institutionId=${s.a}", bytes)["batch"].text("id")
        assertEquals("EXTRACTED", s.status(id))
        val children = s.admin.get("$base/batches/$id").ok()["children"].toList()
        assertEquals(listOf("1.csv", "2.txt"), children.map { it.text("fileName") }.sorted())
        assertEquals("REVIEW", s.status(children.first { it.text("fileName") == "1.csv" }["batch"].text("id")))
        val unknown = children.first { it.text("fileName") == "2.txt" }["batch"].text("id")
        assertEquals("NEEDS_TEMPLATE", s.status(unknown))
        s.admin.post("$base/batches/$unknown/discard", mapOf("reason" to "No sirve")).ok()
        val again = s.admin.post("$base/batches/$unknown/reprocess", emptyMap<String, Any>()).ok(201)["summary"]["batch"].text("id")
        assertEquals("NEEDS_TEMPLATE", s.status(again))
    }

    @Test fun `a bank system delivers by API with its own key`() {
        val s = Space()
        s.template(s.a, answers("autoApprove" to true))
        fun channel(institution: String) = s.admin.post("$base/channels", mapOf("institutionId" to institution, "kind" to "API", "plan" to mapOf("name" to "Sistema"))).ok(201)
        val a = channel(s.a)
        val key = a.text("apiKey")
        val other = channel(s.b).text("apiKey")
        val (code, body) = raw(HttpMethod.POST, "/intake/v1/files?name=respuesta.csv", "solicitud;estado\n0009;APROBADA\n".toByteArray(), "X-Api-Key" to key)
        assertEquals(202, code, body.decodeToString())
        val id = JSON.readTree(body).text("id")
        assertEquals("COMPLETED", s.status(id))
        assertEquals(s.a, s.settled(id)["batch"].text("institutionId"))
        assertEquals(200, raw(HttpMethod.GET, "/intake/v1/files/$id", null, "X-Api-Key" to key).first)
        assertEquals(404, raw(HttpMethod.GET, "/intake/v1/files/$id", null, "X-Api-Key" to other).first)
        assertEquals(401, raw(HttpMethod.POST, "/intake/v1/files?name=a.csv", "x".toByteArray()).first)
        assertFalse(key in s.admin.get("$base/channels").ok().toString())
        // Con un solo rechazo ya no se aprueba solo.
        val doubtful = JSON.readTree(raw(HttpMethod.POST, "/intake/v1/files?name=r.csv", "solicitud;estado\n1;OTRA\n2;NEGADA\n".toByteArray(), "X-Api-Key" to key).second).text("id")
        assertEquals("REVIEW", s.status(doubtful))
        val fresh = s.admin.post("$base/channels/${a["channel"].text("id")}/key", mapOf("version" to 1)).ok().text("apiKey")
        assertEquals(401, raw(HttpMethod.GET, "/intake/v1/files/$id", null, "X-Api-Key" to key).first)
        assertEquals(200, raw(HttpMethod.GET, "/intake/v1/files/$id", null, "X-Api-Key" to fresh).first)
    }

    private fun <T> sftp(user: String, keys: KeyPair, use: (ClientSession, SftpClient) -> T): T = SshClient.setUpDefaultClient().use { client ->
        client.setServerKeyVerifier { _, _, _ -> true }
        client.start()
        client.connect(user, "127.0.0.1", SFTP).verify(Duration.ofSeconds(10)).session.use { session ->
            session.addPublicKeyIdentity(keys)
            session.auth().verify(Duration.ofSeconds(10))
            use(session, SftpClientFactory.instance().createSftpClient(session))
        }
    }

    @Test fun `SFTP accounts are isolated and only complete files enter`() {
        val s = Space()
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val (mine, theirs) = keys.generateKeyPair() to keys.generateKeyPair()
        fun account(institution: String, key: KeyPair) = s.admin.post("$base/channels", mapOf("institutionId" to institution, "kind" to "SFTP", "plan" to mapOf("name" to "SFTP", "publicKeys" to listOf(PublicKeyEntry.toString(key.public))))).ok(201)["channel"].text("handle")
        val user = account(s.a, mine)
        account(s.b, theirs)
        assertFails { sftp(user, theirs) { _, _ -> } }
        assertFails { sftp("sftp-nadie", mine) { _, _ -> } }
        sftp(user, mine) { session, client ->
            client.write("directo.csv").use { it.write("a;b\n1;2\n".toByteArray()) }
            client.write("lento.csv.part").use { it.write("a;b\n3;4\n".toByteArray()) }
            assertEquals(1, s.batches().size)
            client.rename("lento.csv.part", "lento.csv")
            assertEquals(2, s.batches().size)
            assertEquals(emptyList(), client.readDir("/").map { it.filename }.filter { it !in setOf(".", "..") }, "lo entregado no se queda en la carpeta")
            assertEquals("/", client.canonicalPath("../../.."))
            assertFails { client.mkdir("carpeta") }
            assertFails { client.symLink("/etc/passwd", "enlace") }
            session.createExecChannel("echo hola").use { command ->
                val out = ByteArrayOutputStream().also { command.out = it }
                command.open().verify(Duration.ofSeconds(5))
                command.waitFor(setOf(ClientChannelEvent.EXIT_STATUS, ClientChannelEvent.CLOSED), Duration.ofSeconds(1))
                assertEquals("" to null, out.toString() to command.exitStatus?.takeIf { it == 0 }, "no hay consola")
            }
            assertFails { client.write("vacio.csv").use { } }
        }
        // Conexión cortada a medias.
        assertFails { sftp(user, mine) { session, client ->
            val handle = client.open("cortado.csv", SftpClient.OpenMode.Create, SftpClient.OpenMode.Write)
            client.write(handle, 0, "a;b\n5;".toByteArray())
            session.close(true)
            client.close(handle)
        } }
        Thread.sleep(500)
        assertEquals(listOf(s.a, s.a), s.batches().map { it.text("institutionId") })
        assertTrue(s.batches().all { it.text("channel") == "SFTP" })
    }

    @Test fun `CX collects the files of a bank server it recognises`() {
        val s = Space()
        s.template(s.a, answers("autoApprove" to true))
        val remote = Files.createDirectories(folder.resolve("banco-${serial.incrementAndGet()}/salida"))
        fun leaves(name: String, text: String, age: Long = 300) = Files.setLastModifiedTime(Files.writeString(remote.resolve(name), text), java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(age)))
        val bank = org.apache.sshd.server.SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            keyPairProvider = org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider()
            setPasswordAuthenticator { user, password, _ -> user == "stuvvion" && password == "clave-banco" }
            fileSystemFactory = org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory(remote.parent)
            subsystemFactories = listOf(org.apache.sshd.sftp.server.SftpSubsystemFactory())
            start()
        }
        try {
            leaves("respuesta-1.csv", "solicitud;estado\n0009;APROBADA\n")
            leaves("otra-cosa.txt", "x")
            leaves("respuesta-2.csv", "solicitud;estado\n0010;APROBADA\n", age = 0) // puede estar escribiéndose
            fun plan(vararg extra: Pair<String, Any?>) = mapOf("name" to "Banco", "host" to "127.0.0.1", "port" to bank.port, "username" to "stuvvion", "folder" to "/salida", "pattern" to "respuesta-*.csv") + extra
            fun body(plan: Map<String, Any?>, vararg extra: Pair<String, Any?>) = mapOf("institutionId" to s.a, "kind" to "SFTP_PULL", "plan" to plan) + extra
            s.admin.post("$base/channels", body(plan())).ok(400) // falta la contraseña
            s.admin.post("$base/channels", body(plan(), "secret" to "-----BEGIN RSA PRIVATE KEY-----\nx\n-----END RSA PRIVATE KEY-----")).ok(400)
            val id = s.admin.post("$base/channels", body(plan(), "secret" to "clave-banco")).ok(201)["channel"].text("id")
            fun channel() = s.admin.get("$base/channels").ok().toList().first { it.text("id") == id }
            fun error(text: String) = eventually("el aviso «$text»") { channel()["lastError"].takeIf { !it.isNull && text in it.stringValue() } }.stringValue()
            val print = Regex("SHA256:[A-Za-z0-9+/]{43}").find(error("Confirma con el banco"))!!.value
            assertEquals(emptyList(), s.batches()) // sin comprobar el servidor no se entra
            s.admin.put("$base/channels/$id", mapOf("plan" to plan("hostKey" to print, "port" to bank.port + 1), "active" to true, "version" to 1)).ok(400) // otro puerto pide otra vez la contraseña
            s.admin.put("$base/channels/$id", mapOf("plan" to plan("hostKey" to "SHA256:" + "A".repeat(43)), "active" to true, "version" to 1)).ok()
            error("La huella del servidor cambió")
            s.admin.put("$base/channels/$id", mapOf("plan" to plan("hostKey" to print), "active" to true, "version" to 2)).ok()
            val batch = eventually("el archivo del banco") { s.batches().singleOrNull() }
            assertEquals("COMPLETED", s.status(batch.text("id")))
            assertEquals("SFTP_PULL" to "127.0.0.1", batch.text("channel") to batch.text("sender"))
            // Lo mismo no se trae dos veces; lo nuevo, sí.
            leaves("respuesta-2.csv", "solicitud;estado\n0010;APROBADA\n")
            eventually("el segundo archivo") { s.batches().takeIf { it.size == 2 } }
            Thread.sleep(1000)
            assertEquals(2, s.batches().size)
            assertTrue(channel()["lastError"].isNull)
            assertTrue(Files.exists(remote.resolve("respuesta-1.csv")))
        } finally {
            bank.stop(true)
        }
    }

    @Test fun `customers of an imported file become a segment and a campaign base`() {
        val s = Space()
        val plan = mapOf("target" to "CUSTOMERS", "format" to "DELIMITED", "headerRow" to 1, "firstRow" to 2, "columns" to listOf(column("nombre", "required" to true), column("telefono", "type" to "PHONE")), "autoApprove" to false)
        s.template(null, plan)
        s.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Ajeno", "phone" to "0991111111")).ok(201)
        val batch = s.upload("nombre;telefono\nAna;0991234567\nLuis;0987654321\n", null)
        assertEquals("REVIEW", s.status(batch))
        s.admin.post("$base/batches/$batch/approval").ok()
        assertEquals("COMPLETED", s.status(batch))
        val segment = s.admin.post("/api/v1/segments", mapOf("name" to "Del archivo", "criteria" to mapOf("batchId" to batch))).ok(201)
        assertEquals(2, segment["customers"].intValue())
        val cc = "/api/v1/contact-center"
        val queue = s.admin.post("$cc/queues", mapOf("name" to "Q", "skills" to emptyList<String>(), "agentIds" to emptyList<String>())).ok(201).text("id")
        val campaign = s.admin.post("$cc/campaigns", mapOf("code" to "ARCH", "plan" to mapOf("name" to "Archivo", "direction" to "OUTBOUND", "purpose" to "SERVICE", "queueId" to queue))).ok(201).text("id")
        assertEquals(2, s.admin.post("$cc/campaigns/$campaign/contacts", mapOf("batchId" to batch)).ok()["added"].intValue())
        s.admin.post("$cc/campaigns/$campaign/contacts", mapOf("batchId" to batch, "segmentId" to segment.text("id"))).ok(400)
    }

    @Test fun `a delivery key has a limit per minute`() {
        val key = "cxk_" + "z".repeat(40)
        val codes = List(125) { raw(HttpMethod.GET, "/intake/v1/files/${UUID.randomUUID()}", null, "X-Api-Key" to key).first }
        assertEquals(setOf(401, 429), codes.toSet())
        assertEquals(401, raw(HttpMethod.GET, "/intake/v1/files/${UUID.randomUUID()}", null, "X-Api-Key" to key + "y").first)
    }

    private fun mail(user: GreenMailUser, from: String, proof: String?, name: String, content: String) = user.deliver(
        MimeMessage(Session.getInstance(Properties())).apply {
            setFrom(InternetAddress(from))
            setSubject("Archivo")
            setContent(MimeMultipart(MimeBodyPart().apply { setText("Adjunto") }, MimeBodyPart().apply { setContent(content, "text/plain"); fileName = name; disposition = "attachment" }))
            saveChanges()
            proof?.let { setHeader("Authentication-Results", it) }
        },
    )

    @Test fun `mail is only a way to arrive, never a proof`() {
        val s = Space()
        s.template(s.a, answers("autoApprove" to true))
        val box = mailbox.setUser("archivos@cx.ec", "archivos@cx.ec", "secreto-buzon")
        val good = "mx.cx.ec; dkim=pass header.d=banco.com; dmarc=pass header.from=banco.com"
        mail(box, "envios@banco.com", good, "bueno.csv", "solicitud;estado\n1;NEGADA\n")
        mail(box, "envios@banco.com", null, "sin-prueba.csv", "solicitud;estado\n2;NEGADA\n")
        mail(box, "alguien@malo.com", good, "ajeno.csv", "solicitud;estado\n3;NEGADA\n")
        val plan = mapOf("name" to "Buzón", "host" to "127.0.0.1", "port" to mailbox.imap.port, "username" to "archivos@cx.ec", "senders" to listOf("@banco.com"), "authServer" to "mx.cx.ec")
        val channel = s.admin.post("$base/channels", mapOf("institutionId" to s.a, "kind" to "EMAIL", "plan" to plan, "secret" to "secreto-buzon")).ok(201)
        assertFalse("secreto-buzon" in channel.toString() + s.admin.get("$base/channels").ok() + s.admin.get("/api/v1/audit-events").ok())
        eventually("los tres adjuntos") { s.batches().takeIf { it.size == 3 } }
        val byFile = s.admin.get("$base/batches").ok().toList().associate { it.text("fileName") to it["batch"].text("id") }
        assertEquals("REVIEW", s.status(byFile.getValue("bueno.csv")), "llegó bien, pero lo aprueba una persona")
        for (doubtful in listOf("sin-prueba.csv", "ajeno.csv")) assertEquals("UNTRUSTED_SENDER", s.settled(byFile.getValue(doubtful))["batch"].text("quarantine"))
        Thread.sleep(1_000)
        assertEquals(3, s.batches().size, "un mensaje leído no se vuelve a entregar")
        // Cambiar de servidor exige escribir la contraseña otra vez.
        s.admin.put("$base/channels/${channel["channel"].text("id")}", mapOf("plan" to plan + ("host" to "otro.ec"), "active" to true, "version" to 1)).ok(400)
        s.admin.put("$base/channels/${channel["channel"].text("id")}", mapOf("plan" to plan, "active" to true, "version" to 1, "secret" to "mala")).ok()
        eventually("el aviso del buzón") { s.admin.get("$base/channels").ok().toList().single()["lastError"].takeIf { !it.isNull } }
    }

    @Test fun `a bank manages only its own people and never grants more than the portal`() {
        val s = Space()
        val (boss, bossId) = s.bank(s.a, "bank.users", "bank.upload")
        val (other, otherId) = s.bank(s.b, "bank.users")
        val staff = role(s.admin, "Interno", "ingestion.read")
        val correct = role(s.admin, "Corrector", "bank.portal", "bank.correct")
        val upload = role(s.admin, "Cargador", "bank.portal", "bank.upload")
        assertFalse(boss.get("/api/v1/portal/roles").ok().toList().map { it.text("id") }.any { it == staff || it == correct })
        fun invite(role: String, institution: String) = boss.post("/api/v1/portal/users", mapOf("email" to "p${serial.incrementAndGet()}@banco.com", "displayName" to "Pía", "roleIds" to listOf(role), "institutionIds" to listOf(institution)))
        invite(staff, s.a).ok(403)
        invite(correct, s.a).ok(403)
        invite(upload, s.b).ok(400)
        val pia = invite(upload, s.a).ok(201)["person"]
        assertEquals(setOf(bossId, pia.text("id")), boss.get("/api/v1/portal/users").ok().toList().map { it["person"].text("id") }.toSet())
        assertEquals(listOf(otherId), other.get("/api/v1/portal/users").ok().toList().map { it["person"].text("id") })
        other.post("/api/v1/portal/users/${pia.text("id")}/suspension", mapOf("version" to 1)).ok(404)
        boss.post("/api/v1/portal/users/${pia.text("id")}/suspension", mapOf("version" to 1)).ok()
        boss.post("/api/v1/portal/users/${pia.text("id")}/reactivation", mapOf("version" to 2)).ok()
        // Una persona interna autorizada en el banco no aparece ni se puede tocar desde el portal.
        val (_, internal) = join(s.admin, staff)
        s.admin.put("/api/v1/institutions/${s.a}/members", mapOf("memberIds" to listOf(bossId, internal))).ok()
        assertEquals(listOf(bossId), boss.get("/api/v1/portal/users").ok().toList().map { it["person"].text("id") })
        boss.post("/api/v1/portal/users/$internal/suspension", mapOf("version" to 2)).ok(404)
        boss.get("/api/v1/members").ok(403)
        val growth = s.admin.post("/api/v1/campaigns", mapOf("code" to "TARJ", "name" to "Tarjetas", "channel" to "VOICE", "institutionId" to s.a)).ok(201)
        assertEquals(0, boss.get("/api/v1/portal").ok()["campaigns"].size(), "un borrador no se enseña")
        s.admin.post("/api/v1/campaigns/${growth.text("id")}/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
        assertEquals(1, boss.get("/api/v1/portal").ok()["campaigns"].size())
        assertEquals(0, other.get("/api/v1/portal").ok()["campaigns"].size())
    }

    @Test fun `a process that lost its batch cannot write`() {
        val s = Space()
        val batches = context.getBean(BatchRepository::class.java)
        val tx = context.getBean(TenantTransaction::class.java)
        val tenant = s.admin.organization
        val id = UUID.fromString(s.upload("a;b\n1;2\n"))
        s.status(id.toString())
        runBlocking {
            tx.inTenant(tenant) { batches.save(tenant, batches.find(tenant, id)!!.copy(status = org.stuvvion.cx.ingestion.domain.BatchStatus.REVIEW)) }
            TestDatabase.connect(TestDatabase.MIGRATOR).use { c -> c.createStatement().use { it.execute("SELECT set_config('app.tenant_id', '$tenant', false)"); it.execute("UPDATE import_batch SET status = 'RECEIVED', lease_until = now() + interval '1 hour' WHERE id = '$id'") } }
            val later = Instant.now().plusSeconds(7200)
            val first = tx.inTenant(tenant) { batches.claim(tenant, later, later.plusSeconds(60)) }!!
            assertNull(tx.inTenant(tenant) { batches.claim(tenant, later, later.plusSeconds(60)) }, "nadie más lo toma mientras dura la reserva")
            val second = assertNotNull(tx.inTenant(tenant) { batches.claim(tenant, later.plusSeconds(61), later.plusSeconds(120)) })
            assertFalse(tx.inTenant(tenant) { batches.renew(tenant, id, first.token, later.plusSeconds(200)) })
            assertTrue(tx.inTenant(tenant) { batches.renew(tenant, id, second.token, later.plusSeconds(200)) })
        }
    }

    companion object {
        private val serial = AtomicInteger(1000)
        private val SFTP = ServerSocket(0).use { it.localPort }
        private val folder = Files.createTempDirectory("ingesta-it")
        private val mailbox = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP)).apply { start() }
        /** clamd de mentira: habla el protocolo real y encuentra «EICAR-PRUEBA». */
        private val clamd = ServerSocket(0).also { server ->
            thread(isDaemon = true) {
                while (true) server.accept().use { socket ->
                    val input = java.io.DataInputStream(socket.getInputStream())
                    assertEquals("zINSTREAM\u0000", input.readNBytes(10).decodeToString())
                    val content = ByteArrayOutputStream()
                    while (true) { val n = input.readInt(); if (n == 0) break; content.write(input.readNBytes(n)) }
                    socket.getOutputStream().write((if ("EICAR-PRUEBA" in content.toString()) "stream: Prueba.Virus FOUND\u0000" else "stream: OK\u0000").toByteArray())
                }
            }
        }

        @JvmStatic @DynamicPropertySource
        fun ingestion(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.ingestion.workers") { "2" }
            registry.add("cx.ingestion.poll-interval") { "100ms" }
            registry.add("cx.ingestion.mail-interval") { "300ms" }
            registry.add("cx.ingestion.pull-interval") { "300ms" }
            registry.add("cx.ingestion.allow-internal-sftp") { "true" }
            registry.add("cx.ingestion.max-file-mb") { "2" }
            registry.add("cx.ingestion.spool-dir") { folder.toString() }
            registry.add("cx.ingestion.sftp-port") { SFTP }
            registry.add("cx.ingestion.sftp-host-key") { folder.resolve("host-key").toString() }
            registry.add("cx.ingestion.clamav") { "127.0.0.1:${clamd.localPort}" }
            registry.add("cx.ingestion.insecure-mail") { "true" }
        }
    }
}
