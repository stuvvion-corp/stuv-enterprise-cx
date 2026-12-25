package org.stuvvion.cx.support

import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.system.exitProcess
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.springframework.http.MediaType
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.util.LinkedMultiValueMap
import reactor.netty.http.client.HttpClient
import tools.jackson.databind.JsonNode

/**
 * El MVP de la especificación (sección 25) de principio a fin, solo por HTTP y con los permisos de cada persona: nada se prepara en la base.
 * [publicAddress]: la dirección con la que deben salir las páginas públicas; null si no hay proxy delante.
 */
class MvpFlow(override val http: WebTestClient, private val owner: Person, private val publicAddress: String? = null, private val report: (String) -> Unit = {}) : HttpSteps() {
    private val today = LocalDate.now(ZoneId.of("America/Guayaquil"))
    private val desk = "/api/v1/contact-center"
    private val office = "/api/v1/backoffice"
    private val files = "/api/v1/ingestion"
    private val revenue = "/api/v1/revenue"
    private lateinit var bank: String
    private lateinit var manager: Person
    private lateinit var agent: Person
    private lateinit var operator: Person
    private lateinit var banker: Person
    private lateinit var billing: Person

    private fun JsonNode.version() = this["version"].longValue()

    fun run() {
        step("Crear la empresa, su banco, sus usuarios y sus permisos", ::company)
        step("Captar un cliente desde una página pública", ::landing)
        step("Importar la base del banco", ::importCustomers)
        val customer = step("Llamar en una campaña y registrar la venta", ::sell)
        step("Recibir los resultados del banco y actualizar estados") { bankResults(customer) }
        step("Gestionar la entrega con sus tareas", ::deliver)
        step("Registrar la activación", ::activate)
        val contract = step("Acordar con el banco qué se cobra", ::contract)
        step("Conciliar y generar los reportes") { reconcile(customer) }
        step("Comprobar que la activación se puede facturar") { billing(contract) }
        step("Nadie ve lo que no le corresponde", ::boundaries)
    }

    private fun <T> step(name: String, action: () -> T): T {
        val started = System.nanoTime()
        return try { action() } catch (e: Throwable) { throw AssertionError("Falló «$name»: ${e.message}", e) }.also { report("ok  $name (${(System.nanoTime() - started) / 1_000_000} ms)") }
    }

    private fun company() {
        owner.post("/api/v1/tenant").ok(201)
        bank = owner.post("/api/v1/institutions", mapOf("code" to "BCO", "name" to "Banco del Ensayo", "kind" to "BANK")).ok(201).text("id")
        val people = listOf(
            "supervisor" to role(owner, "Supervisor", "customers.read", "customers.manage", "growth.read", "campaigns.manage", "leads.manage", "contact.manage", "contact.supervise", "ingestion.read", "ingestion.operate", "ingestion.templates"),
            "agente" to role(owner, "Agente", "contact.agent", "customers.read", "growth.read", "sales.manage"),
            "operaciones" to role(owner, "Operaciones", "backoffice.read", "backoffice.operate", "backoffice.statuses", "backoffice.reconcile", "ingestion.read", "ingestion.operate", "tasks.work", "tasks.manage", "workflows.read", "workflows.manage", "workflows.publish"),
            "banco" to role(owner, "Banco", "bank.portal", "bank.upload"),
            "facturacion" to role(owner, "Facturación", "revenue.contracts", "revenue.bill"),
        ).map { (name, role) -> join(owner, role, name) }
        owner.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to people.map { it.second })).ok()
        people.map { it.first }.let { (first, second, third, fourth, fifth) -> manager = first; agent = second; operator = third; banker = fourth; billing = fifth }
        agentId = people[1].second
        operatorId = people[2].second
        agent.post("/api/v1/roles", mapOf("name" to "Propio", "permissions" to listOf("roles.manage"))).ok(403)
    }
    private lateinit var agentId: String
    private lateinit var operatorId: String

    private fun landing() {
        val content = mapOf(
            "title" to "Tarjeta del ensayo", "body" to "Pide tu tarjeta.", "button" to "Quiero la mía", "thanks" to "Te llamaremos pronto.", "indexable" to false, "askCompany" to false, "askInterest" to false,
            "consentChannels" to listOf("VOICE"), "policyUrl" to "https://ejemplo.ec/privacidad",
        )
        val page = manager.post("/api/v1/landing-pages", mapOf("institutionId" to bank, "content" to content)).ok(201)
        manager.post("/api/v1/landing-pages/${page.text("id")}/status", mapOf("status" to "PUBLISHED", "version" to 1)).ok()
        val path = "/p/${page.text("slug")}"
        if (publicAddress != null) assertEquals("$publicAddress$path", manager.get("/api/v1/landing-pages").ok().toList().single().text("url"))

        val shown = http.get().uri("$path?utm_source=ensayo").exchange().expectBody(String::class.java).returnResult()
        assertEquals(200, shown.status.value(), shown.responseBody)
        assertContains(shown.responseBody.orEmpty(), "Tarjeta del ensayo")
        assertContains(shown.responseHeaders["Content-Security-Policy"].orEmpty().single(), "default-src 'none'")
        val id = UUID.randomUUID().toString()
        val form = LinkedMultiValueMap<String, String>().apply { mapOf("id" to id, "name" to "Rosa Paz", "phone" to "0987654321", "policy" to "on", "consent" to "VOICE").forEach { (k, v) -> add(k, v) } }
        http.post().uri(path).contentType(MediaType.APPLICATION_FORM_URLENCODED).bodyValue(form).exchange().expectStatus().isOk

        val lead = manager.get("/api/v1/leads").ok().toList().map { it["lead"] }.single { it.text("id") == id }
        val qualified = manager.post("/api/v1/leads/$id/status", mapOf("status" to "QUALIFIED", "version" to lead.version())).ok()["lead"]
        val converted = manager.post("/api/v1/leads/$id/conversion", mapOf("version" to qualified.version())).ok()["lead"]
        assertEquals("Rosa Paz", manager.get("/api/v1/customers/${converted.text("customerId")}").ok()["customer"].text("name"))
    }

    private fun importCustomers() {
        val columns = listOf(column("nombre", "required" to true), column("documento", "type" to "DOCUMENT", "sensitive" to true, "required" to true), column("telefono", "type" to "PHONE"))
        template(
            "CUSTOMERS", columns,
            "fileName" to "base*", "consents" to listOf(mapOf("channel" to "VOICE", "purpose" to "SALES")), "consentEvidence" to "Contrato de cuenta del banco",
        )
        val counts = file(manager, "base.csv", "nombre;documento;telefono", "Ana Mora;0102030400;0991234567", "Luis Mal;0102030401;0991234568")
        assertEquals(listOf(1, 1), listOf("applied", "rejected").map { counts[it].intValue() }) // la segunda cédula no es válida
        val ana = manager.get("/api/v1/customers?search=Ana").ok().toList().single()
        assertEquals(listOf("+593991234567"), manager.get("/api/v1/customers/${ana.text("id")}").ok()["contacts"].toList().map { it.text("value") })
    }

    private fun sell(): String {
        owner.post("$desk/suggested").ok(204)
        val queue = manager.post("$desk/queues", mapOf("name" to "Ventas", "agentIds" to listOf(agentId))).ok(201).text("id")
        val dispositions = manager.get("$desk/dispositions").ok().toList()
        val plan = mapOf(
            "name" to "Tarjetas", "direction" to "OUTBOUND", "purpose" to "SALES", "queueId" to queue, "dispositionIds" to dispositions.filter { it["plan"]["parentId"].isNull }.map { it.text("id") },
            "days" to (1..7).toList(), "opensAt" to "00:00", "closesAt" to "23:59:59", "script" to "Buenos días",
        )
        val campaign = manager.post("$desk/campaigns", mapOf("code" to "TAR", "institutionId" to bank, "plan" to plan)).ok(201).text("id")
        manager.post("$desk/campaigns/$campaign/status", mapOf("status" to "ACTIVE", "version" to 1)).ok()
        val segment = manager.post("/api/v1/segments", mapOf("name" to "Ana", "criteria" to mapOf("consentChannel" to "VOICE", "consentPurpose" to "SALES"))).ok(201).text("id")
        val loaded = manager.post("$desk/campaigns/$campaign/contacts", mapOf("segmentId" to segment)).ok()
        assertTrue(loaded["added"].intValue() >= 1, loaded.toString())

        agent.put("$desk/desk/state", mapOf("state" to "AVAILABLE")).ok()
        val sold = dispositions.first { it["plan"].text("name") == "Venta" }.text("id")
        var ana: String? = null
        repeat(loaded["added"].intValue()) {
            val work = agent.post("$desk/desk/sync").ok()["work"]
            val call = work["interaction"].text("id")
            agent.post("$desk/desk/calls/$call/start").ok()
            agent.post("$desk/desk/calls/$call/end").ok()
            agent.post("$desk/desk/calls/$call/close", mapOf("dispositionId" to sold, "notes" to "Acepta")).ok()
            if (work.text("customerName") == "Ana Mora") ana = work["interaction"].text("customerId")
        }
        val customer = requireNotNull(ana) { "la campaña no entregó a Ana" }
        agent.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "Tarjeta Oro", "amount" to "150.00", "externalReference" to "OP-1")).ok(201)
        return customer
    }

    private fun bankResults(customer: String) {
        owner.post("$office/statuses/suggested").ok(201)
        val queue = operator.post("/api/v1/operations/queues", mapOf("name" to "Entregas")).ok(201).text("id")
        flow("OperationStatusChanged", "Coordinar {reference}", queue, mapOf("fact" to "milestone", "op" to "EQUALS", "value" to "APPROVED"))
        flow("DeliveryFailed", "Llamar por {reference}: {reason}", queue)
        val columns = listOf(
            column("solicitud", "key" to true), column("estado"), column("fecha_estado", "type" to "DATE", "dateFormat" to "yyyy-MM-dd"), column("producto"), column("monto", "type" to "DECIMAL"),
        )
        template("OPERATIONS", columns, "fileName" to "estados*")
        // Lo sube el propio banco desde su portal; lo aprueba el equipo.
        results("OP-1;APR;$today;Tarjeta Oro;150.00")
        val waiting = operator.get("$office/bank-statuses").ok().toList().single()["status"]
        assertEquals("APR", waiting.text("original"))
        operator.put("$office/bank-statuses/${waiting.text("id")}", mapOf("statusId" to status("Aprobada"), "version" to waiting.version())).ok()
        val operation = eventually("la operación aprobada") { operation().takeIf { it["view"]["status"].takeIf { s -> !s.isNull }?.stringValue() == "Aprobada" } }
        assertEquals(customer, operation["view"]["operation"].text("customerId"))
    }

    private fun deliver() {
        eventually("la tarea de coordinar") { tasks().find { it.text("title") == "Coordinar OP-1" } }
        val path = "$office/operations/${operation()["view"]["operation"].text("id")}/deliveries"
        fun plan() = operator.post(path, mapOf("plan" to mapOf("day" to "$today", "address" to "Av. Loja 123", "recipient" to "Ana", "slot" to "9:00 a 12:00"))).ok(201)["deliveries"].toList().first()
        fun result(delivery: JsonNode, kind: String, text: String) = operator.post("$office/deliveries/${delivery.text("id")}/$kind", mapOf("version" to delivery.version(), "text" to text)).ok()
        result(plan(), "failure", "No estaba")
        eventually("la tarea de la entrega fallida") { tasks().find { it.text("title") == "Llamar por OP-1: No estaba" } }
        assertEquals("$today", result(plan(), "completion", "Recibió Ana")["view"]["operation"].text("deliveredOn"))
    }

    private fun activate() {
        results("OP-1;ACT;$today;Tarjeta Oro;150.00")
        val waiting = operator.get("$office/bank-statuses").ok().toList().map { it["status"] }.single { it.text("original") == "ACT" }
        operator.put("$office/bank-statuses/${waiting.text("id")}", mapOf("statusId" to status("Activada"), "version" to waiting.version())).ok()
        eventually("la activación") { operation()["view"]["operation"]["activatedOn"].takeIf { !it.isNull } }
    }

    /** Cobra el 10 % de cada venta activada, y solo después de conciliar. */
    private fun contract(): String {
        val rule = mapOf("key" to "activacion", "name" to "Activación", "milestone" to "ACTIVATED", "levels" to listOf(mapOf("percent" to "10")))
        val plan = mapOf("rules" to listOf(rule), "requiresReconciliation" to true, "paymentDays" to 30)
        val request = mapOf("institutionId" to bank, "code" to "C-1", "name" to "Colocación", "effectiveOn" to "$today", "plan" to plan)
        val contract = billing.post("$revenue/contracts", request).ok(201)["view"]["contract"]
        val publication = "$revenue/contracts/${contract.text("id")}/draft/publication"
        billing.post(publication, mapOf("version" to contract.version())).ok(403) // lo aprueba otra persona
        owner.post(publication, mapOf("version" to contract.version())).ok()
        eventually("el cobro a la espera de la conciliación") { charge()?.takeIf { it.text("status") == "PENDING_RECONCILIATION" } }
        return contract.text("id")
    }
    private fun charge() = billing.get("$revenue/lines?operationId=${operation()["view"]["operation"].text("id")}").ok().toList().singleOrNull()

    private fun billing(contract: String) {
        val charge = eventually("el cobro listo para facturar") { charge()?.takeIf { it.text("status") == "ELIGIBLE" } }
        assertEquals("CHARGE" to "15.00", charge["line"].text("kind") to charge["line"].text("amount"))
        val batch = billing.post("$revenue/batches", mapOf("contractId" to contract, "lastDay" to "$today")).ok(201)["view"]
        assertEquals("15.00", batch.text("total"))
        agent.get("$revenue/lines").ok(403)
    }

    private fun reconcile(customer: String) {
        val base = "/api/v1/reconciliations"
        val view = operator.post(base, mapOf("institutionId" to bank, "firstDay" to "$today", "lastDay" to "$today")).ok(201)
        assertEquals(listOf("MATCHED"), view["totals"].toList().filter { it["count"].intValue() > 0 }.map { it.text("result") }, view.toString())
        val path = "$base/${view["reconciliation"].text("id")}"
        operator.post("$path/closing", mapOf("note" to "Ensayo", "version" to view["reconciliation"].version())).ok()
        assertContains(text(banker, "$path/report"), "\"OP-1\"")
        assertTrue(manager.get("$desk/report?days=1").ok().toString().contains("Tarjetas"))
        assertTrue(manager.get("/api/v1/growth/summary?days=1").ok().size() > 0)
        val told = eventually("el historial del cliente") { manager.get("/api/v1/customers/$customer/timeline").ok().toList().map { it.text("type") }.toSet().takeIf { "InteractionClosed" in it && "DeliveryCompleted" in it } }
        assertTrue(told.size >= 3, told.toString())
        assertContains(actions(owner), "bank_status.mapped")
    }

    private fun boundaries() {
        assertEquals(1, banker.get("$office/operations").ok().size())
        banker.get("/api/v1/customers").ok(403)
        banker.get("$office/exceptions").ok(403)
        agent.get("$office/operations").ok(403)
        val stranger = Person(UUID.randomUUID(), "otra@ejemplo.ec", "OWNER")
        assertFalse(stranger.get("/api/v1/customers").status == 200)
        stranger.post("/api/v1/tenant").ok(403) // su organización no está autorizada a usar CX
        http.get().uri("/api/v1/customers").exchange().expectStatus().isUnauthorized
    }

    // ---- ayudas ----
    private fun column(field: String, vararg extra: Pair<String, Any?>) = mapOf("field" to field, "label" to field, "header" to field) + extra
    private fun template(target: String, columns: List<Map<String, Any?>>, vararg extra: Pair<String, Any?>) {
        val plan = mapOf("target" to target, "format" to "DELIMITED", "headerRow" to 1, "firstRow" to 2, "columns" to columns) + extra
        val id = manager.post("$files/templates", mapOf("institutionId" to bank, "name" to target, "plan" to plan)).ok(201).text("id")
        manager.post("$files/templates/$id/versions/1/publication").ok(403) // la aprueba otra persona
        owner.post("$files/templates/$id/versions/1/publication").ok()
    }

    /** Sube un archivo como [sender], lo aprueba el supervisor y devuelve los totales. */
    private fun file(sender: Person, name: String, vararg lines: String): JsonNode {
        val sent = http.post().uri("$files/files?name=$name&institutionId=$bank").header("Authorization", "Bearer ${FakeManagement.token(sender)}").header("Content-Type", "application/octet-stream")
            .bodyValue(lines.joinToString("\n").toByteArray()).exchange().expectBody(String::class.java).returnResult()
        assertEquals(201, sent.status.value(), sent.responseBody)
        val id = JSON.readTree(sent.responseBody)["batch"].text("id")
        fun batch(status: String) = eventually("el lote en $status") { manager.get("$files/batches/$id").ok()["summary"]["batch"].takeIf { it.text("status") == status } }
        batch("REVIEW")
        manager.post("$files/batches/$id/approval").ok()
        return batch("COMPLETED")["counts"]
    }
    private fun results(vararg rows: String) = assertEquals(1, file(banker, "estados-${UUID.randomUUID()}.csv", "solicitud;estado;fecha_estado;producto;monto", *rows)["applied"].intValue())
    private fun flow(trigger: String, title: String, queue: String, vararg checks: Map<String, String>) {
        val plan = mapOf("trigger" to trigger, "condition" to mapOf("match" to "ALL", "checks" to checks.toList()), "steps" to listOf(mapOf("key" to "t", "kind" to "TASK", "title" to title, "queueId" to queue)))
        val id = operator.post("/api/v1/workflows", mapOf("institutionId" to bank, "name" to trigger, "plan" to plan)).ok(201).text("id")
        operator.post("/api/v1/workflows/$id/publication", mapOf("note" to "Ensayo", "version" to 1)).ok()
    }
    private fun status(name: String) = operator.get("$office/statuses").ok().toList().first { it["plan"].text("name") == name }.text("id")
    private fun operation() = operator.get("$office/operations?search=OP-1").ok().toList().single().let { operator.get("$office/operations/${it["operation"].text("id")}").ok() }
    private fun tasks() = owner.get("/api/v1/tasks").ok().toList().map { it["item"] }
    private fun text(who: Person, path: String): String =
        http.get().uri(path).header("Authorization", "Bearer ${FakeManagement.token(who)}").exchange().expectBody(String::class.java).returnResult().also { assertEquals(200, it.status.value()) }.responseBody.orEmpty()
}

/** Contra un servidor de ensayo: su dirección y una organización que figure en CX_ALLOWED_ORGANIZATIONS y no tenga espacio. */
fun main(args: Array<String>) {
    val (url, organization) = args.filter { it.isNotBlank() }.also { require(it.size == 2) { "Faltan -Purl y -Porganization" } }
    require(!url.trimEnd('/').endsWith("stuvvion.com")) { "Este recorrido crea datos: no se ejecuta contra producción." }
    // El certificado del ensayo lo firma el propio ensayo.
    val client = HttpClient.create().secure { it.sslContext(SslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build()) }
    val http = WebTestClient.bindToServer(ReactorClientHttpConnector(client)).baseUrl(url).responseTimeout(Duration.ofSeconds(30)).build()
    println("Management simulado en ${FakeManagement.url}")
    val result = runCatching { MvpFlow(http, Person(UUID.fromString(organization), "duena@ejemplo.ec", "OWNER"), url, ::println).run() }
    result.exceptionOrNull()?.let { System.err.println(it.message); it.cause?.printStackTrace() }
    exitProcess(if (result.isSuccess) 0 else 1)
}
