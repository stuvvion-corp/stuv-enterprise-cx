package org.stuvvion.cx

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.time.Instant
import java.util.Base64
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.mail.application.MailRelay
import org.stuvvion.cx.omnichannel.application.Collector
import org.stuvvion.cx.shared.domain.fingerprint
import org.stuvvion.cx.support.FakeApi
import org.stuvvion.cx.support.FakeCompanyProvider
import org.stuvvion.cx.support.FakeSmtp
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SERVER_KEY
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Cada espacio conecta su propio correo: contra un Microsoft de mentira y servidores SMTP e IMAP reales en memoria. */
@Tag("integration")
class OwnMailIT : HttpIT() {
    private val base = "/api/v1/mail"
    private fun address(name: String = "ventas") = "$name-${UUID.randomUUID().toString().take(8)}@andino.ec"
    private fun plan(address: String, reads: Boolean = false) = mapOf("address" to address, "name" to "Andino", "smtp" to mapOf("host" to "127.0.0.1", "port" to mail.smtp.port), "imap" to if (reads) mapOf("host" to "127.0.0.1", "port" to mail.imap.port) else null)
    private fun connect(who: Person, address: String, password: String = "clave", main: Boolean = false, institution: String? = null) =
        who.post("$base/accounts", mapOf("plan" to plan(address), "password" to password, "main" to main, "institutionId" to institution))
    private fun accounts(who: Person) = who.get(base).ok()["accounts"].toList()
    private fun invited(admin: Person): String = address("nueva").also { invite(admin, it, role(admin, "Rol ${UUID.randomUUID()}", "members.read")) }
    private fun sentFrom(from: String, to: String) = eventually("un correo de $from a $to") { mail.receivedMessages.firstOrNull { m -> m.from.any { from in it.toString() } && m.allRecipients.any { it.toString() == to } } }
    private fun sql(who: Person, text: String) = TestDatabase.connect(TestDatabase.APP).use { x -> x.createStatement().execute("SELECT set_config('app.tenant_id', '${who.organization}', false)"); x.createStatement().executeUpdate(text) }

    // ---- Microsoft ----
    private fun start(who: Person, vararg options: Pair<String, Any?>) = who.post("$base/microsoft", mapOf(*options))
    /** Vuelve del navegador. Devuelve lo que dice la página. */
    private fun back(url: String): Pair<Int, String> = http.get().uri(URI(url.substringAfter("https://cx.andino.ec"))).exchange().expectBody(String::class.java).returnResult().let { it.status.value() to it.responseBody!! }
    private fun codeIn(page: String) = Regex("class=\"code\">(\\d{6})<").find(page)!!.groupValues[1]
    private fun link(who: Person, address: String, vararg options: Pair<String, Any?>): JsonNode {
        val started = start(who, *options).ok(201)
        val (status, page) = back(microsoft.approve(started.text("url"), address))
        assertEquals(200, status, page)
        assertContains(page, address)
        return who.post("$base/microsoft/${started.text("id")}/completion", mapOf("code" to codeIn(page))).ok()
    }

    @Test fun `invitations leave through the shared mail until a space connects its own`() {
        val admin = workspace()
        val overview = admin.get(base).ok()
        assertTrue(overview["shared"].booleanValue() && overview["microsoft"].booleanValue() && overview["ready"].booleanValue())
        val first = invited(admin)
        eventually("la invitación por el correo común") { FakeSmtp.received.firstOrNull { it.to == first } }

        val own = address()
        mail.setUser(own, "clave")
        assertContains(connect(admin, own, "otra", main = true).ok(400).text("message"), "contraseña")
        assertEquals(emptyList(), accounts(admin))
        val id = connect(admin, own, main = true).ok(201).text("id")
        assertFalse("clave" in accounts(admin).toString().replace("clave de", ""))
        connect(admin, own).ok(409)
        val second = invited(admin)
        assertContains(sentFrom(own, second).content.toString(), "te invitó")
        assertTrue(FakeSmtp.received.none { it.to == second }, "no gasta la cuota común")

        assertTrue(admin.post("$base/accounts/$id/test").ok()["problem"].isNull)
        sentFrom(own, admin.email)

        // Otra pasa a ser la principal: nunca hay dos.
        val other = address("avisos")
        mail.setUser(other, "clave")
        connect(admin, other, main = true).ok(201)
        assertEquals(listOf(other), accounts(admin).filter { it["main"].booleanValue() }.map { it.text("address") })
        sentFrom(other, invited(admin))

        // La clave guardada no se envía a otro servidor sin escribirla de nuevo.
        val before = accounts(admin).single { it.text("id") == id }
        val moved = plan(own) + ("smtp" to mapOf("host" to "localhost", "port" to mail.smtp.port))
        assertContains(admin.put("$base/accounts/$id", mapOf("plan" to moved, "main" to false, "version" to before["version"])).ok(400).text("message"), "contraseña")

        accounts(admin).forEach { admin.delete("$base/accounts/${it.text("id")}").also { r -> assertEquals(204, r.status) } }
        val last = invited(admin)
        eventually("otra vez por el correo común") { FakeSmtp.received.firstOrNull { it.to == last } }
        assertTrue(actions(admin).containsAll(listOf("mail.connected", "mail.disconnected")))
    }

    @Test fun `microsoft 365 is connected only by who started it and with the code of the page`() {
        val admin = workspace()
        val own = address()
        val started = start(admin, "kind" to "MICROSOFT", "reads" to false, "main" to true).ok(201)
        val asked = FakeCompanyProvider.query(URI(started.text("url")).rawQuery)
        assertContains(started.text("url"), "/organizations/oauth2/v2.0/authorize")
        assertEquals("https://cx.andino.ec/public/mail/callback", asked["redirect_uri"])
        assertContains(asked["scope"]!!, "Mail.Send")
        assertFalse("Mail.Read" in asked["scope"]!!, "no se pide leer si no hace falta")

        val completion = "$base/microsoft/${started.text("id")}/completion"
        admin.post(completion, mapOf("code" to "000000")).ok(409)
        assertEquals(400, back("https://cx.andino.ec/public/mail/callback?state=inventado&code=x").first)
        val returned = microsoft.approve(started.text("url"), own)
        val (_, page) = back(returned)
        assertEquals(400, back(returned).first, "la vuelta sirve una vez")
        val code = codeIn(page)
        val wrong = if (code == "123456") "654321" else "123456"
        admin.post(completion, mapOf("code" to wrong)).ok(400)
        val (stranger) = join(admin, adminRole(admin))
        stranger.post(completion, mapOf("code" to code)).ok(404)
        val account = admin.post(completion, mapOf("code" to code)).ok()
        assertEquals(listOf("MICROSOFT", own, "Ventas Andino"), listOf(account.text("kind"), account.text("address"), account.text("name")))
        admin.post(completion, mapOf("code" to code)).ok(404)

        val someone = invited(admin)
        val sent = eventually("la invitación por Microsoft") { microsoft.sent.firstOrNull { it.allRecipients.any { r -> r.toString() == someone } } }
        assertEquals(own, (sent.from.single() as InternetAddress).address)
        assertTrue(FakeSmtp.received.none { it.to == someone })
        // Cinco intentos y se acabó.
        val again = start(admin, "accountId" to account.text("id")).ok(201)
        val right = codeIn(back(microsoft.approve(again.text("url"), own)).second)
        repeat(5) { admin.post("$base/microsoft/${again.text("id")}/completion", mapOf("code" to if (right == "123456") "654321" else "123456")).ok(400) }
        admin.post("$base/microsoft/${again.text("id")}/completion", mapOf("code" to right)).ok(404)
    }

    @Test fun `a revoked connection says so, warns once, does not fall back and works again when reconnected`() {
        val admin = workspace()
        val own = address()
        val id = link(admin, own, "kind" to "MICROSOFT", "reads" to true, "main" to true).text("id")
        microsoft.revoke(own)
        assertContains(admin.post("$base/accounts/$id/test").ok().text("problem"), "Vuelve a conectarlo")
        val broken = eventually("la cuenta marcada") { accounts(admin).single().takeIf { it["expired"].booleanValue() } }
        assertContains(broken.text("problem"), "Vuelve a conectarlo")
        fun notices() = admin.get("/api/v1/notices").ok()["notices"].toList().filter { own in it.text("text") }
        eventually("el aviso") { notices().takeIf { it.isNotEmpty() } }
        val someone = invited(admin)
        admin.post("$base/accounts/$id/test").ok()
        Thread.sleep(600)
        assertEquals(1, notices().size)
        assertTrue(FakeSmtp.received.none { it.to == someone }, "un fallo no gasta la cuota común")

        assertContains(start(admin, "accountId" to id).ok(201).let { s -> back(microsoft.approve(s.text("url"), address("otra"))).second.let { p -> admin.post("$base/microsoft/${s.text("id")}/completion", mapOf("code" to codeIn(p))) } }.ok(409).text("message"), "no es la cuenta")
        val fixed = link(admin, own, "accountId" to id)
        assertEquals(id, fixed.text("id"))
        assertFalse(fixed["expired"].booleanValue())
        assertTrue(admin.post("$base/accounts/$id/test").ok()["problem"].isNull)
    }

    @Test fun `an unused key is renewed before it expires`() {
        val admin = workspace()
        val own = address()
        link(admin, own, "kind" to "MICROSOFT", "reads" to true)
        fun key() = microsoft.current(own)
        val before = key()
        runBlocking { context.getBean(MailRelay::class.java).keepAlive() }
        assertEquals(before, key(), "todavía es reciente")
        sql(admin, "UPDATE mail_account SET renewed_at = now() - interval '8 days'")
        runBlocking { context.getBean(MailRelay::class.java).keepAlive() }
        assertNotEquals(before, key())
        eventually("la clave guardada") { sql(admin, "UPDATE mail_account SET name = name WHERE renewed_at > now() - interval '1 day'").takeIf { it == 1 } }
    }

    // ---- canales ----
    @Test fun `a channel answers and reads through a connected microsoft account`() {
        val c = Center()
        val own = address()
        assertContains(c.channel(own).ok(400).text("message"), "no está conectada")
        link(c.admin, own, "kind" to "MICROSOFT", "reads" to true)
        c.channel(own).ok(201)
        microsoft.arrives(own, "maria@example.com", "Mi pedido", "Correo de antes", Instant.now().minusSeconds(3600))
        collect(c)
        assertEquals(emptyList(), c.mine())

        microsoft.arrives(own, "maria@example.com", "Mi pedido", "¿Dónde está mi pedido?")
        collect(c)
        val id = c.mine().single()
        assertEquals("¿Dónde está mi pedido?", c.messages(id).single()["message"].text("body"))
        // En el mismo segundo y ya leído el anterior: ni se pierde ni se repite.
        microsoft.arrives(own, "maria@example.com", "Mi pedido", "Es el 123")
        collect(c); collect(c)
        assertEquals(2, c.messages(id).size)

        c.say(id, "Llega mañana")
        eventually("la respuesta enviada") { c.messages(id).map { it["message"] }.lastOrNull { it.text("direction") == "OUT" }?.takeIf { it.text("status") == "SENT" } }
        val sent = microsoft.sent.last { it.allRecipients.any { r -> r.toString() == "maria@example.com" } }
        assertEquals("Re: Mi pedido", sent.subject)
        assertContains(sent.getHeader("X-Cx-Message").single(), sent.messageID)
    }

    @Test fun `a personal outlook account sends and reads with its token instead of a password`() {
        val c = Center()
        val own = address("personal")
        val user = mail.setUser(own, "todavia-no")
        val account = link(c.admin, own, "kind" to "OUTLOOK", "reads" to true)
        assertEquals("OUTLOOK", account.text("kind"))
        // El servidor en memoria compara el token con la contraseña de la cuenta.
        microsoft.fixedAccess[own] = "token-de-$own"
        user.password = "token-de-$own"
        assertTrue(c.admin.post("$base/accounts/${account.text("id")}/test").ok()["problem"].isNull)
        sentFrom(own, c.admin.email)
        c.channel(own).ok(201)
        collect(c)
        user.deliver(MimeMessage(Session.getInstance(Properties())).apply { setFrom(InternetAddress("pedro@example.com")); setRecipients(jakarta.mail.Message.RecipientType.TO, own); subject = "Hola"; setText("¿Abren hoy?"); saveChanges() })
        collect(c)
        assertEquals("¿Abren hoy?", c.messages(c.mine().single()).single()["message"].text("body"))
    }

    @Test fun `the account of an institution is only for its channels and its people`() {
        val c = Center()
        fun bank(code: String) = c.admin.post("/api/v1/institutions", mapOf("code" to code, "name" to code, "kind" to "BANK")).ok(201).text("id")
        val (one, two) = bank("UNO") to bank("DOS")
        val own = address()
        mail.setUser(own, "clave")
        connect(c.admin, own, main = true, institution = one).ok(400)
        val id = connect(c.admin, own, institution = one).ok(201).text("id")
        c.channel(own, one).ok(201)
        c.channel(own, two).ok(400)
        c.channel(own).ok(400)

        val (manager, managerId) = join(c.admin, role(c.admin, "Canales", "channels.manage"))
        c.admin.put("/api/v1/institutions/$two/members", mapOf("memberIds" to listOf(managerId))).ok()
        assertEquals(emptyList(), accounts(manager))
        assertFalse(manager.get(base).ok()["everywhere"].booleanValue())
        manager.post("$base/accounts/$id/test").ok(404)
        connect(manager, address()).ok(403)
        c.agent.get(base).ok(403)
        workspace().post("$base/accounts/$id/test").ok(404)
    }

    @Test fun `a microsoft address is not connected with a password`() {
        val admin = workspace()
        val bad = plan(address()) + ("smtp" to mapOf("host" to "smtp.office365.com", "port" to 587))
        assertContains(admin.post("$base/accounts", mapOf("plan" to bad, "password" to "x")).ok(400).text("message"), "botón de Microsoft")
    }

    private inner class Center {
        val admin = workspace()
        private val joined = join(admin, role(admin, "Agente", "contact.agent", "customers.read"))
        val agent = joined.first
        private val queue = admin.post("/api/v1/contact-center/queues", mapOf("name" to "Atención", "skills" to emptyList<String>(), "agentIds" to listOf(joined.second))).ok(201).text("id").also { agent.put("/api/v1/contact-center/desk/state", mapOf("state" to "AVAILABLE")).ok() }
        fun channel(address: String, institution: String? = null) = admin.post("/api/v1/omnichannel/channels", mapOf(
            "kind" to "EMAIL", "institutionId" to institution, "plan" to mapOf("name" to "Correo ${UUID.randomUUID()}", "provider" to "connected-mail", "queueId" to queue, "settings" to mapOf("address" to address)), "secrets" to emptyMap<String, String>(),
        ))
        fun mine() = agent.post("/api/v1/omnichannel/inbox").ok()["mine"].toList().map { it["conversation"].text("id") }
        fun messages(id: String) = agent.get("/api/v1/omnichannel/conversations/$id").ok()["messages"].toList()
        fun say(id: String, text: String) = agent.post("/api/v1/omnichannel/conversations/$id/messages", mapOf("text" to text, "attachmentIds" to emptyList<String>())).ok()
    }

    /** Una lectura ahora, sin esperar a que toque. */
    private fun collect(c: Center) {
        sql(c.admin, "UPDATE channel_poll SET next_at = now() - interval '1 minute'")
        runBlocking { context.getBean(Collector::class.java).collect() }
    }

    /** Lo que CX usa de Microsoft: entrar, renovar, enviar por Graph y leer la bandeja. */
    private class FakeMicrosoft {
        private class Grant(val address: String, val challenge: String, val scope: String)
        private class Mailbox(val messages: MutableList<Triple<String, Instant, ByteArray>> = java.util.concurrent.CopyOnWriteArrayList())
        private val grants = ConcurrentHashMap<String, Grant>()
        private val refresh = ConcurrentHashMap<String, String>()
        private val access = ConcurrentHashMap<String, String>()
        private val boxes = ConcurrentHashMap<String, Mailbox>()
        private val serial = AtomicInteger()
        val fixedAccess = ConcurrentHashMap<String, String>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<MimeMessage>()

        private val server = FakeApi { call ->
            when {
                call.path.endsWith("/token") -> token(FakeCompanyProvider.query(call.body))
                else -> access[call.headers["authorization"]?.removePrefix("Bearer ")]?.let { graph(it, call) } ?: FakeApi.Answer(401, """{"error":{"code":"InvalidAuthenticationToken","message":"x"}}""")
            }
        }
        val url get() = server.url

        private fun token(form: Map<String, String>): FakeApi.Answer {
            if (form["client_id"] != "app-cx" || form["client_secret"] != "clave-app") return FakeApi.Answer(401, """{"error":"invalid_client"}""")
            val address = if (form["grant_type"] == "authorization_code") grants.remove(form["code"])?.takeIf { fingerprint(form["code_verifier"]!!) == it.challenge && it.scope == form["scope"] }?.address else form["refresh_token"]?.let { t -> refresh.entries.find { it.value == t }?.key }
            address ?: return FakeApi.Answer(400, """{"error":"invalid_grant","error_description":"AADSTS700082: caducada"}""")
            val n = serial.incrementAndGet()
            refresh[address] = "renovar-$n"
            val token = fixedAccess[address] ?: "acceso-$n"
            access[token] = address
            val claims = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"email":"$address","name":"Ventas Andino"}""".toByteArray())
            return FakeApi.Answer(200, """{"token_type":"Bearer","access_token":"$token","expires_in":3600,"refresh_token":"renovar-$n","id_token":"x.$claims.x"}""")
        }

        private fun graph(address: String, call: FakeApi.Call): FakeApi.Answer {
            val box = boxes.getOrPut(address, ::Mailbox)
            val query = FakeCompanyProvider.query(call.path.substringAfter('?', "a=b"))
            return when {
                call.path.startsWith("/v1.0/me?") -> FakeApi.Answer(200, """{"mail":"${address.uppercase()}","displayName":"Ventas Andino","userPrincipalName":"$address"}""")
                call.path == "/v1.0/me/sendMail" && call.headers["content-type"]!!.startsWith("text/plain") -> { sent += MimeMessage(Session.getInstance(Properties()), Base64.getDecoder().decode(call.body).inputStream()); FakeApi.Answer(202, "") }
                call.path.startsWith("/v1.0/me/mailFolders/inbox/messages") -> {
                    val since = Instant.parse(query["\$filter"]!!.substringAfter("ge "))
                    val found = box.messages.filter { it.second >= since }.sortedBy { it.second }.take(query["\$top"]!!.toInt())
                    FakeApi.Answer(200, """{"value":[${found.joinToString(",") { """{"id":"${it.first}","receivedDateTime":"${it.second}"}""" }}]}""")
                }
                call.path.endsWith("/\$value") -> FakeApi.Answer(200, box.messages.first { it.first == call.path.substringAfter("/messages/").substringBefore('/') }.third, "text/plain")
                else -> FakeApi.Answer(404, """{"error":{"code":"NotFound","message":"${call.path}"}}""")
            }
        }

        /** Hace lo que haría la persona en la página de Microsoft. Devuelve la dirección de CX a la que vuelve. */
        fun approve(address: String, account: String): String {
            val asked = FakeCompanyProvider.query(URI(address).rawQuery)
            val code = UUID.randomUUID().toString()
            grants[code] = Grant(account, asked["code_challenge"]!!, asked["scope"]!!)
            return "${asked["redirect_uri"]}?code=$code&state=${asked["state"]}"
        }
        fun revoke(address: String) { refresh.remove(address); access.entries.removeIf { it.value == address } }
        fun current(address: String) = refresh[address]
        fun arrives(to: String, from: String, about: String, text: String, at: Instant = Instant.now()) {
            val bytes = ByteArrayOutputStream().also { MimeMessage(Session.getInstance(Properties())).apply { setFrom(InternetAddress(from)); setRecipients(jakarta.mail.Message.RecipientType.TO, to); subject = about; setText(text, "UTF-8"); saveChanges() }.writeTo(it) }.toByteArray()
            boxes.getOrPut(to, ::Mailbox).messages += Triple("m${serial.incrementAndGet()}", Instant.ofEpochSecond(at.epochSecond), bytes)
        }
    }

    companion object {
        private val microsoft = FakeMicrosoft()
        private val mail = GreenMail(arrayOf(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP), ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP))).apply { start() }

        @JvmStatic @DynamicPropertySource
        fun providers(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.public.url") { "https://cx.andino.ec" }
            registry.add("cx.omnichannel.insecure-mail") { "true" }
            registry.add("cx.omnichannel.delivery-interval") { "200ms" }
            registry.add("cx.mail.microsoft.client-id") { "app-cx" }
            registry.add("cx.mail.microsoft.client-secret") { "clave-app" }
            registry.add("cx.mail.microsoft.login-url") { microsoft.url }
            registry.add("cx.mail.microsoft.graph-url") { microsoft.url }
            registry.add("cx.mail.microsoft.smtp") { "127.0.0.1:${mail.smtp.port}" }
            registry.add("cx.mail.microsoft.imap") { "127.0.0.1:${mail.imap.port}" }
        }
    }
}
