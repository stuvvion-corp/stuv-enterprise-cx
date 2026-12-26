package org.stuvvion.cx.support

import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Pasos por HTTP que hace una persona con su sesión. Sirven contra el servicio en memoria ([HttpIT]) o contra uno desplegado ([MvpFlow]). */
abstract class HttpSteps {
    protected abstract val http: WebTestClient

    class Reply(val status: Int, val body: JsonNode)

    protected fun call(who: Person?, method: HttpMethod, path: String, body: Any? = null, token: String? = null): Reply {
        val request = http.method(method).uri(path)
        (token ?: who?.let { FakeManagement.token(it) })?.let { request.header("Authorization", "Bearer $it") }
        val result = if (body == null) request.exchange() else request.contentType(MediaType.APPLICATION_JSON).bodyValue(JSON.writeValueAsString(body)).exchange()
        val response = result.expectBody(String::class.java).returnResult()
        return Reply(response.status.value(), response.responseBody?.takeIf { it.isNotBlank() }?.let(JSON::readTree) ?: JSON.createObjectNode())
    }

    protected fun Person.get(path: String) = call(this, HttpMethod.GET, path)
    protected fun Person.post(path: String, body: Any? = null) = call(this, HttpMethod.POST, path, body)
    protected fun Person.put(path: String, body: Any) = call(this, HttpMethod.PUT, path, body)
    protected fun Person.delete(path: String) = call(this, HttpMethod.DELETE, path)
    protected fun Reply.ok(status: Int = 200): JsonNode = body.also { assertEquals(status, this.status, it.toString()) }
    protected fun JsonNode.text(field: String) = this[field].stringValue()
    protected fun JsonNode.texts(field: String) = this[field].toList().map { it.stringValue() }

    protected fun role(admin: Person, name: String, vararg permissions: String): String =
        admin.post("/api/v1/roles", mapOf("name" to name, "permissions" to permissions.toList())).ok(201).text("id")

    protected fun invite(admin: Person, email: String, roleId: String): JsonNode =
        admin.post("/api/v1/members", mapOf("email" to email, "displayName" to "Persona", "roleIds" to listOf(roleId))).ok(201)

    protected fun join(admin: Person, roleId: String, name: String = "agente"): Pair<Person, String> {
        val person = Person(admin.organization, "$name-${UUID.randomUUID().toString().take(8)}@andino.ec")
        val id = invite(admin, person.email, roleId).text("id")
        person.post("/api/v1/members/activation").ok()
        return person to id
    }

    protected fun member(admin: Person, id: String) = admin.get("/api/v1/members").ok().toList().first { it.text("id") == id }
    protected fun adminRole(admin: Person) = admin.get("/api/v1/roles").ok().toList().first { it["system"].booleanValue() }.text("id")
    protected fun actions(admin: Person) = admin.get("/api/v1/audit-events?limit=200").ok().toList().map { it.text("action") }

    companion object { val JSON: JsonMapper = JsonMapper.builder().build() }
}

/** El servicio completo por HTTP, con la seguridad real, PostgreSQL real y los dos roles de base de datos. Las pruebas comparten base: solo las de telefonía, omnicanal e ingesta cambian sus tareas periódicas. */
@SpringBootTest(properties = ["cx.telephony.sweep-interval=1h", "cx.telephony.dialer-interval=1h", "cx.omnichannel.delivery-interval=1h", "cx.omnichannel.sweep-interval=1h", "cx.ingestion.workers=0", "cx.intelligence.enabled=false"])
abstract class HttpIT : HttpSteps() {
    @Autowired lateinit var context: ApplicationContext

    override val http: WebTestClient by lazy { WebTestClient.bindToApplicationContext(context).apply(SecurityMockServerConfigurers.springSecurity()).configureClient().build() }

    protected fun owner(organization: UUID = newOrganization()) = Person(organization, "duena-${organization.toString().take(8)}@andino.ec", "OWNER")

    /** Espacio creado, con su propietaria como primera administradora. */
    protected fun workspace(): Person = owner().also { it.post("/api/v1/tenant").ok(201) }

    protected fun privacyRequest(admin: Person, kind: String, id: String, type: String = "CUSTOMER") =
        admin.post("/api/v1/privacy-requests", mapOf("kind" to kind, "subjectType" to type, "subjectId" to id, "requester" to "La persona titular", "replyTo" to "titular@ejemplo.ec", "receivedOn" to "${LocalDate.now(ZoneId.of("America/Guayaquil"))}")).ok(201)["request"].text("id")

    /** Atiende una solicitud de eliminación de principio a fin y comprueba que no queda ninguno de [needles] en ninguna tabla del espacio. */
    protected fun forget(admin: Person, id: String, vararg needles: String, type: String = "CUSTOMER") {
        for (needle in needles) assertTrue(TestDatabase.findText(admin.organization, listOf(needle)).isNotEmpty(), "«$needle» no estaba: la prueba no probaría nada")
        val path = "/api/v1/privacy-requests/${privacyRequest(admin, "ERASURE", id, type)}"
        admin.post("$path/verification", mapOf("proof" to "Mostró su cédula", "version" to 1)).ok()
        admin.post("$path/approval", mapOf("version" to 2)).ok()
        // Los avisos internos se entregan en segundo plano: mientras haya alguno por entregar, se rechaza.
        val done = eventually("la eliminación") { admin.post("$path/fulfilment", mapOf("text" to "Se eliminaron tus datos", "version" to 3)).takeIf { it.status != 409 || "avisos internos" !in it.body.text("message") } }.ok()
        assertEquals("DONE", done["request"].text("status"))
        assertEquals(emptyMap(), TestDatabase.findText(admin.organization, needles.toList()))
    }

    companion object {
        val JSON: JsonMapper = HttpSteps.JSON
        private val enabled = List(500) { UUID.randomUUID() }
        private val next = java.util.concurrent.atomic.AtomicInteger()
        /** Una organización que puede crear su espacio. */
        fun newOrganization() = enabled[next.getAndIncrement()]

        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            val db = "${TestDatabase.host}:${TestDatabase.port}/${TestDatabase.database}"
            registry.add("spring.r2dbc.url") { "r2dbc:postgresql://$db" }
            registry.add("spring.r2dbc.username") { TestDatabase.APP }
            registry.add("spring.r2dbc.password") { TestDatabase.PASSWORD }
            registry.add("spring.flyway.url") { "jdbc:postgresql://$db" }
            registry.add("spring.flyway.user") { TestDatabase.MIGRATOR }
            registry.add("spring.flyway.password") { TestDatabase.PASSWORD }
            registry.add("cx.security.jwks-uri") { "${FakeManagement.url}/.well-known/jwks.json" }
            registry.add("cx.management.url") { FakeManagement.url }
            registry.add("cx.public.client-ip-header") { "X-Real-IP" }
            registry.add("cx.events.poll-interval") { "200ms" }
            registry.add("cx.operations.sweep-interval") { "300ms" }
            registry.add("cx.workflow.interval") { "200ms" }
            registry.add("cx.backoffice.interval") { "300ms" }
            registry.add("cx.revenue.interval") { "300ms" }
            registry.add("cx.mail.host") { "127.0.0.1" }
            registry.add("cx.mail.port") { FakeSmtp.port }
            registry.add("cx.mail.from") { "no-responder@andino.ec" }
            registry.add("cx.mail.starttls") { false }
            registry.add("cx.mail.app-url") { "https://cx.andino.ec" }
            registry.add("cx.provisioning.allowed-organizations") { enabled.joinToString(",") }
        }
    }
}
