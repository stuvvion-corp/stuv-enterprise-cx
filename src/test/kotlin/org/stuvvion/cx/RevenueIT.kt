package org.stuvvion.cx

import java.math.RoundingMode
import java.sql.SQLException
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.FakeApi
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 10: del archivo del banco a la factura pagada, con anulaciones, objeciones y ajustes. */
@Tag("integration")
class RevenueIT : HttpIT() {
    private val base = "/api/v1/revenue"
    private val today = LocalDate.now(ZoneId.of("America/Guayaquil"))
    private fun JsonNode.version() = this["version"].longValue()
    private fun JsonNode.batchId() = this["view"]["batch"].text("id")
    private fun JsonNode.batchVersion() = this["view"]["batch"].version()
    private fun JsonNode.total() = this["view"].text("total")

    private inner class Space {
        val admin = workspace()
        val bank = institution("AAA")
        private val statuses = admin.post("/api/v1/backoffice/statuses/suggested").ok(201).toList().associate { it["plan"].text("name") to it.text("id") }
        private val customer by lazy { admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Ana", "institutionId" to bank)).ok(201)["customer"].text("id") }
        init {
            template(bank)
            // Las operaciones «previa-*» solo enseñan los estados: ninguna es una venta.
            val known = listOf("APR" to "Aprobada", "ENT" to "Entregada", "DEV" to "Devuelta", "ACT" to "Activada", "CAN" to "Cancelada")
            file(*known.map { (code, _) -> "previa-$code;$code;;Tarjeta;" }.toTypedArray())
            for (waiting in admin.get("/api/v1/backoffice/bank-statuses").ok().toList().map { it["status"] })
                admin.put("/api/v1/backoffice/bank-statuses/${waiting.text("id")}", mapOf("statusId" to statuses.getValue(known.toMap().getValue(waiting.text("original"))), "version" to waiting.version())).ok()
            eventually("las equivalencias") { admin.get("/api/v1/backoffice/operations?waiting=true").ok().isEmpty.takeIf { it } }
        }

        fun institution(code: String) = admin.post("/api/v1/institutions", mapOf("code" to code, "name" to "Banco $code", "kind" to "BANK")).ok(201).text("id")
        fun template(institution: String) {
            fun column(field: String, vararg extra: Pair<String, Any?>) = mapOf("field" to field, "label" to field, "header" to field) + extra
            val columns = listOf(column("solicitud", "key" to true), column("estado"), column("fecha_estado", "type" to "DATE", "dateFormat" to "yyyy-MM-dd"), column("producto"), column("monto", "type" to "DECIMAL"))
            val plan = mapOf("target" to "OPERATIONS", "format" to "DELIMITED", "headerRow" to 1, "firstRow" to 2, "columns" to columns, "autoApprove" to false)
            val id = admin.post("/api/v1/ingestion/templates", mapOf("institutionId" to institution, "name" to "Operaciones", "plan" to plan)).ok(201).text("id")
            admin.post("/api/v1/ingestion/templates/$id/versions/1/publication").ok()
        }

        /** solicitud;estado;fecha;producto;monto. Espera a que CX evalúe lo que llegó. */
        fun file(vararg rows: String, institution: String = bank) {
            val text = (listOf("solicitud;estado;fecha_estado;producto;monto") + rows).joinToString("\n")
            val request = http.post().uri("/api/v1/ingestion/files?name=estados-${serial.incrementAndGet()}.csv&institutionId=$institution").header("Authorization", "Bearer ${FakeManagement.token(admin)}")
            val sent = request.header("Content-Type", "application/octet-stream").bodyValue(text.toByteArray()).exchange().expectBody(String::class.java).returnResult()
            assertEquals(201, sent.status.value(), sent.responseBody)
            val id = JSON.readTree(sent.responseBody)["batch"].text("id")
            fun batch(status: String) = eventually("el lote en $status") { admin.get("/api/v1/ingestion/batches/$id").ok()["summary"]["batch"].takeIf { it.text("status") == status } }
            batch("REVIEW")
            admin.post("/api/v1/ingestion/batches/$id/approval").ok()
            batch("COMPLETED").let { assertEquals(0, it["counts"]["failed"].intValue()) }
            settle()
        }
        fun settle() = eventually("la evaluación") { (admin.get("$base/contracts").ok().toList().none { !it["current"].isNull } || admin.get("$base/summary").ok()["pendingRating"].intValue() == 0).takeIf { it } }

        fun sale(reference: String, amount: String = "100.00") = admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "Tarjeta", "amount" to amount, "externalReference" to reference)).ok(201)["sale"]
        fun operation(reference: String) = admin.get("/api/v1/backoffice/operations?search=$reference").ok().toList().map { it["operation"] }.first { it.text("reference") == reference }

        fun plan(vararg rules: Map<String, Any?>, reconcile: Boolean = false) = mapOf("rules" to rules.toList(), "requiresReconciliation" to reconcile, "paymentDays" to 30)
        fun draft(plan: Map<String, Any?>, code: String = "C-1", institution: String? = bank, from: LocalDate = today.minusDays(60)) =
            admin.post("$base/contracts", mapOf("institutionId" to institution, "code" to code, "name" to "Colocación", "effectiveOn" to from.toString(), "plan" to plan)).ok(201)["view"]["contract"]
        fun publish(contract: JsonNode, who: Person = admin, code: Int = 200) = who.post("$base/contracts/${contract.text("id")}/draft/publication", mapOf("version" to contract.version())).ok(code)
        fun contract(plan: Map<String, Any?> = plan(ACTIVATION)): String = draft(plan).also { publish(it); settle() }.text("id")

        fun lines(query: String = "", who: Person = admin) = who.get("$base/lines?limit=200&$query").ok().toList()
        fun amounts(reference: String) = lines("operationId=${operation(reference).text("id")}").map { it["line"].text("kind") to it["line"].text("amount") }.reversed()
        fun status(reference: String) = lines("operationId=${operation(reference).text("id")}").last().text("status")
        fun batch(contract: String, code: Int = 201) = admin.post("$base/batches", mapOf("contractId" to contract, "lastDay" to today.toString())).ok(code)
        fun step(batch: JsonNode, action: String, vararg extra: Pair<String, Any?>, who: Person = admin, code: Int = 200) = who.post("$base/batches/${batch.batchId()}/$action", mapOf("version" to batch.batchVersion()) + extra).ok(code)
        fun invoice(batch: JsonNode, number: String, total: String, code: Int = 200) = step(batch, "invoice", "number" to number, "issuedOn" to today.toString(), "total" to total, code = code)
        fun pay(batch: JsonNode, amount: String, kind: String = "PAYMENT", code: Int = 201) = step(batch, "payments", "amount" to amount, "kind" to kind, "receivedOn" to today.toString(), code = code)
        fun banker(): Person = join(admin, role(admin, "Banco", "bank.portal", "bank.billing"), "banco").let { (person, id) ->
            admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(id))).ok()
            person
        }
    }

    // ---- de principio a fin ----
    @Test fun `from the bank file to a paid invoice`() {
        val s = Space()
        val contract = s.contract(s.plan(ACTIVATION, reconcile = true))
        s.sale("A-1"); s.sale("A-2")
        s.file("A-1;APR;$today;Tarjeta;100", "A-2;APR;$today;Tarjeta;100", "A-3;ACT;$today;Tarjeta;100")
        assertEquals(emptyList(), s.lines()) // aprobada no es cobrable
        s.file("A-1;ACT;$today;Tarjeta;100")
        assertEquals(listOf("CHARGE" to "20.00"), s.amounts("A-1"))
        assertEquals("PENDING_RECONCILIATION", s.status("A-1"))
        val unbilled = s.admin.get("$base/unbilled").ok().toList().associate { it.text("reference") to it.text("obstacle") }
        assertEquals("WAITING" to "NO_SALE", unbilled["A-2"] to unbilled["A-3"])
        s.batch(contract, 409) // falta conciliar

        val period = s.admin.post("/api/v1/reconciliations", mapOf("institutionId" to s.bank, "firstDay" to today.toString(), "lastDay" to today.toString())).ok(201)["reconciliation"]
        val path = "/api/v1/reconciliations/${period.text("id")}"
        s.admin.get("$path/items").ok().toList().filter { it.text("result") !in setOf("MATCHED", "PENDING") }.forEach { s.admin.put("$path/items/${it.text("key")}/explanation", mapOf("text" to "Revisado")).ok() }
        s.batch(contract, 409) // sin cerrar, no cuenta
        s.admin.post("$path/closing", mapOf("note" to "Listo", "version" to period.version())).ok()
        assertEquals("ELIGIBLE", s.status("A-1"))
        // A-2 se concilió cuando solo estaba aprobada: su activación, posterior, espera la siguiente.
        s.file("A-2;ACT;$today;Tarjeta;100")
        assertEquals("PENDING_RECONCILIATION", s.status("A-2"))

        val draft = s.batch(contract)
        assertEquals("20.00" to 1, draft.total() to draft["view"]["lines"].intValue())
        assertEquals("IN_DRAFT", s.status("A-1"))
        s.invoice(draft, "001", "23.00", 409)
        val approved = s.step(draft, "approval")
        s.step(draft, "approval", code = 409)
        s.invoice(approved, "001-001-000000001", "-23.00", 400)
        val invoiced = s.invoice(approved, "001-001-000000001", "23.00")
        assertEquals(today.plusDays(30).toString(), invoiced["view"]["batch"]["invoice"].text("dueOn"))
        s.pay(invoiced, "23.01", code = 400)
        val partial = s.pay(invoiced, "2.00", "WITHHOLDING")
        assertEquals("INVOICED" to "2.00", partial["view"]["batch"].text("status") to partial["view"].text("paid"))
        val paid = s.pay(partial, "21.00")
        assertEquals("PAID", s.status("A-1"))
        val payment = paid["payments"].toList().first { it.text("kind") == "PAYMENT" }.text("id")
        val reopened = s.step(paid, "payments/$payment/void", "reason" to "Era de otra factura")
        assertEquals("INVOICED" to "2.00", reopened["view"]["batch"].text("status") to reopened["view"].text("paid"))
        s.step(reopened, "invoice/void", "reason" to "x", code = 409) // tiene una retención
        for (action in listOf("contract.published", "billing_batch.approved", "billing_batch.invoiced", "billing_payment.voided")) assertContains(actions(s.admin), action)

        // Lo anotado no se puede tocar ni desde la base.
        for (sql in listOf("UPDATE revenue_line SET amount = 1", "DELETE FROM revenue_line", "UPDATE revenue_line SET batch_id = NULL WHERE batch_id IS NOT NULL", "UPDATE contract_version SET plan = '{}'", "UPDATE billing_payment SET amount = 1", "DELETE FROM billing_batch"))
            assertFailsWith<SQLException>(sql) { sql(s.admin, sql) }
    }

    @Test fun `what changes after invoicing goes to the next batch`() {
        val s = Space()
        val contract = s.contract()
        for (n in 1..2) s.sale("B-$n")
        s.file("B-1;ACT;$today;Tarjeta;100", "B-2;ACT;$today;Tarjeta;100", "B-1;ACT;$today;Tarjeta;100")
        assertEquals(1, s.amounts("B-1").size)
        val first = s.invoice(s.step(s.batch(contract), "approval"), "F-1", "46.00")
        s.file("B-1;DEV;$today;Tarjeta;100")
        assertEquals(listOf("CHARGE" to "20.00", "REVERSAL" to "-20.00"), s.amounts("B-1"))
        assertEquals("40.00", s.admin.get("$base/batches/${first.batchId()}").ok().total())
        // Un lote a favor del banco se documenta con una nota de crédito.
        val credit = s.step(s.batch(contract), "approval")
        assertEquals("-20.00", credit.total())
        s.invoice(credit, "F-1", "-23.00", 409) // número repetido
        s.invoice(credit, "NC-1", "23.00", 400)
        assertEquals("PAID", s.pay(s.invoice(credit, "NC-1", "-23.00"), "23.00")["view"]["batch"].text("status"))

        // Anular la venta también deshace el cobro.
        val sale = s.admin.get("/api/v1/sales").ok().toList().map { it["sale"] }.first { it.text("externalReference") == "B-2" }
        s.admin.post("/api/v1/sales/${sale.text("id")}/cancellation", mapOf("reason" to "Error", "version" to sale.version())).ok()
        eventually("deshacer el cobro") { (s.amounts("B-2").size == 2).takeIf { it } }
        val sum = s.admin.get("$base/summary?from=$today&to=$today").ok()["contracts"].toList().single()
        assertEquals(listOf("40.00", "-40.00", "0.00"), listOf("charged", "reversed", "net").map { sum.text(it) })
        assertEquals(0, s.admin.get("$base/summary?to=${today.minusDays(1)}").ok()["contracts"].size())
    }

    // ---- contratos ----
    @Test fun `terms are versioned, previewed and need a second person when the space asks for it`() {
        val s = Space()
        s.sale("V-1")
        s.file("V-1;ACT;$today;Tarjeta;100")
        val draft = s.draft(s.plan(ACTIVATION))
        assertEquals(0, s.lines().size)
        val preview = s.admin.post("$base/contracts/${draft.text("id")}/draft/preview").ok()
        assertEquals(listOf(1, 6), listOf("operations", "examined").map { preview[it].intValue() })
        assertEquals("20.00", preview.text("amount"))
        assertEquals(0, s.lines().size) // probar no escribe

        val (second, _) = join(s.admin, role(s.admin, "Finanzas", "revenue.approve", "configuration.approve", "institutions.all"), "finanzas")
        s.admin.put("/api/v1/settings/configuration.approvalRequired", mapOf("value" to true, "expectedVersion" to 0)).ok()
        s.publish(draft, code = 403)
        s.publish(draft, second); s.settle()
        assertEquals(listOf("CHARGE" to "20.00"), s.amounts("V-1"))
        val batch = s.batch(draft.text("id"))
        s.step(batch, "approval", code = 403)
        s.step(batch, "cancellation", "reason" to "Prueba")
        assertEquals("ELIGIBLE", s.status("V-1"))

        // Otras condiciones desde ayer: se anota la diferencia; las anteriores siguen en el historial.
        val path = "$base/contracts/${draft.text("id")}"
        fun save(from: LocalDate, amount: String, code: Int = 200): JsonNode {
            val now = s.admin.get(path).ok()["view"]["contract"]
            return s.admin.put("$path/draft", mapOf("effectiveOn" to from.toString(), "plan" to s.plan(ACTIVATION + ("levels" to listOf(mapOf("fixed" to amount)))), "version" to now.version())).ok(code)["view"]["contract"]
        }
        s.publish(save(today.minusDays(90), "25"), second, 409) // antes de las que ya rigen
        s.publish(save(today.minusDays(1), "25"), second); s.settle()
        assertEquals(listOf("CHARGE" to "20.00", "CORRECTION" to "5.00"), s.amounts("V-1"))
        assertEquals(listOf(2, 1), s.admin.get(path).ok()["versions"].toList().map { it["number"].intValue() })

        // Otro contrato no puede cobrar lo mismo, y un estado inventado no vale.
        val other = s.draft(s.plan(ACTIVATION), "C-2")
        assertContains(s.publish(other, second, 409).toString(), "C-1")
        s.admin.post("$base/contracts/${other.text("id")}/draft/discard", mapOf("version" to other.version())).ok()
        s.admin.post("$base/contracts", mapOf("code" to "C-3", "name" to "x", "effectiveOn" to today.toString(), "plan" to s.plan(ACTIVATION - "milestone" + ("statusId" to UUID.randomUUID())))).ok(400)
        s.admin.post("$base/contracts", mapOf("institutionId" to s.bank, "code" to "c-1", "name" to "x", "effectiveOn" to today.toString(), "plan" to s.plan(ACTIVATION))).ok(409)
    }

    @Test fun `bonuses, penalties, percentages and adjustments add up in a batch`() {
        val s = Space()
        val percent = mapOf("key" to "apr", "name" to "Aprobación", "milestone" to "APPROVED", "levels" to listOf(mapOf("percent" to "2"), mapOf("from" to "1000", "percent" to "1")))
        val penalty = mapOf("key" to "pen", "name" to "Cancelación", "kind" to "PENALTY", "milestone" to "CANCELLED", "levels" to listOf(mapOf("fixed" to "3")))
        val bonus = mapOf("key" to "bon", "name" to "Meta", "kind" to "BONUS", "counts" to listOf("act"), "levels" to listOf(mapOf("from" to "2", "fixed" to "50")))
        val contract = s.contract(s.plan(ACTIVATION, percent, penalty, bonus))
        s.sale("P-1"); s.sale("P-2", "2000.00"); s.sale("P-3")
        s.file("P-1;APR;$today;Tarjeta;100", "P-2;APR;$today;Tarjeta;2000", "P-3;APR;$today;Tarjeta;100")
        s.file("P-1;ACT;$today;Tarjeta;100", "P-2;ACT;$today;Tarjeta;2000", "P-3;CAN;$today;Tarjeta;100")
        assertEquals(listOf("CHARGE" to "2.00", "PENALTY" to "-3.00"), s.amounts("P-3"))

        val adjustment = s.admin.post("$base/adjustments", mapOf("contractId" to contract, "amount" to "-4.50", "reason" to "Descuento pactado")).ok(201)["adjustment"].text("id")
        s.admin.post("$base/adjustments", mapOf("contractId" to contract, "amount" to "0", "reason" to "x")).ok(400)
        assertEquals(1, s.admin.get("$base/summary").ok()["openAdjustments"].intValue())
        s.admin.post("$base/adjustments/$adjustment/decision", mapOf("accept" to true)).ok()
        s.admin.post("$base/adjustments/$adjustment/decision", mapOf("accept" to false, "note" to "x")).ok(409)

        val draft = s.batch(contract) // 22 + 40 - 1 - 4.50, y la meta de 2 activaciones al aprobar
        assertEquals("56.50" to "50.00", s.admin.get("$base/batches/${draft.batchId()}").ok().let { it.total() to it["bonuses"].single().text("amount") })
        val line = s.lines("batchId=${draft.batchId()}").first { it["reference"].stringValue() == "P-2" }["line"].text("id")
        val less = s.step(draft, "exclusions", "lineId" to line) // salen los dos cobros de P-2 y ya no hay meta
        assertEquals("16.50" to 0, less.total() to less["bonuses"].size())
        s.step(less, "cancellation", "reason" to "Volver a juntar")
        val approved = s.step(s.batch(contract), "approval")
        assertEquals("106.50", approved.total())
        // Al anular un lote aprobado, la bonificación no vuelve al libro: el siguiente la calcula otra vez.
        s.step(approved, "cancellation", "reason" to "Error")
        assertEquals("106.50", s.step(s.batch(contract), "approval").total())
        val csv = http.get().uri("$base/lines/report?contractId=$contract").header("Authorization", "Bearer ${FakeManagement.token(s.admin)}").exchange().expectBody(String::class.java).returnResult().responseBody!!
        assertContains(csv, "\"Penalización\";\"-3.00\"")
    }

    // ---- objeciones y portal ----
    @Test fun `the bank sees only what was approved and disputes it`() {
        val s = Space()
        val contract = s.contract(s.plan(ACTIVATION) + ("notes" to "Margen interno"))
        s.sale("O-1"); s.sale("O-2")
        s.file("O-1;ACT;$today;Tarjeta;100", "O-2;ACT;$today;Tarjeta;100")
        val banker = s.banker()
        val draft = s.batch(contract)
        assertEquals(0, banker.get("$base/batches").ok().size())
        assertEquals(0, s.lines(who = banker).size)
        banker.get("$base/batches/${draft.batchId()}").ok(404)
        val hidden = s.lines().first()["line"].text("id")
        banker.post("$base/lines/$hidden/disputes", mapOf("reason" to "x")).ok(404)
        s.admin.post("$base/lines/$hidden/disputes", mapOf("reason" to "x")).ok(409)

        val approved = s.step(draft, "approval")
        val seen = banker.get("$base/batches/${draft.batchId()}").ok()
        assertEquals("", seen["view"]["batch"].text("createdEmail"))
        assertTrue(seen["view"]["batch"]["approvedEmail"].isNull)
        val terms = banker.get("$base/contracts/$contract").ok()
        assertTrue(terms["versions"].single()["plan"]["notes"].isNull && terms["versions"].single().text("createdEmail") == "")
        for (path in listOf("summary", "unbilled", "adjustments")) banker.get("$base/$path").ok(403)
        banker.post("$base/batches", mapOf("contractId" to contract, "lastDay" to today.toString())).ok(403)

        val (one, two) = s.lines(who = banker).also { lines -> assertTrue(lines.all { it["line"].text("by") == "" }) }.map { it["line"].text("id") }
        val dispute = banker.post("$base/lines/$one/disputes", mapOf("amount" to "5.00", "reason" to "Se activó tarde")).ok(201)["dispute"]
        assertTrue(dispute["byBank"].booleanValue())
        banker.post("$base/lines/$one/disputes", mapOf("reason" to "Otra vez")).ok(409)
        s.invoice(approved, "F-9", "40.00", 409) // hay una objeción abierta
        banker.post("$base/disputes/${dispute.text("id")}/resolution", mapOf("credited" to "5", "note" to "x")).ok(403)
        s.admin.post("$base/disputes/${dispute.text("id")}/resolution", mapOf("credited" to "5.01", "note" to "x")).ok(400)
        s.admin.post("$base/disputes/${dispute.text("id")}/resolution", mapOf("credited" to "5.00", "note" to "De acuerdo")).ok()
        s.invoice(approved, "F-9", "40.00", 409) // cambió el total desde que lo vio
        val current = s.admin.get("$base/batches/${draft.batchId()}").ok()
        assertEquals("35.00", current.total())
        val invoiced = s.invoice(current, "F-9", "40.25")

        // Ya facturado, lo reconocido va al siguiente lote y no se descuenta dos veces.
        val late = banker.post("$base/lines/$two/disputes", mapOf("reason" to "No es nuestra")).ok(201)["dispute"]
        assertEquals("DISPUTED", s.lines("batchId=${invoiced.batchId()}").first { it["line"].text("id") == two }.text("status"))
        val answer = s.admin.post("$base/disputes/${late.text("id")}/resolution", mapOf("credited" to "20", "note" to "Correcto")).ok()
        assertEquals("20.00", answer["dispute"].text("credited"))
        s.file("O-1;DEV;$today;Tarjeta;100", "O-2;DEV;$today;Tarjeta;100")
        assertEquals("-35.00", s.batch(contract).total())
        assertTrue(banker.get("$base/disputes").ok().toList().all { it["dispute"]["closedBy"].isNull })

        // Ni otro espacio ni alguien sin esa institución ven nada.
        workspace().get("$base/batches/${invoiced.batchId()}").ok(404)
        val (reader, _) = join(s.admin, role(s.admin, "Lector", "revenue.read"))
        assertEquals(0, reader.get("$base/contracts").ok().size())
        reader.get("$base/batches/${invoiced.batchId()}").ok(404)
        assertEquals(0, reader.get("$base/summary").ok()["contracts"].size())
    }

    @Test fun `the same charge never enters two batches, and flows follow billing`() {
        val s = Space()
        val queue = s.admin.post("/api/v1/operations/queues", mapOf("name" to "Cobros")).ok(201).text("id")
        for ((trigger, title) in listOf("BillingEligibilityGranted" to "Cobrar {reference}: {concept}", "BillingBatchApproved" to "Facturar lote {batch} por {amount}")) {
            val plan = mapOf("trigger" to trigger, "condition" to mapOf("match" to "ALL", "checks" to emptyList<Any>()), "steps" to listOf(mapOf("key" to "t", "kind" to "TASK", "title" to title, "queueId" to queue)))
            val flow = s.admin.post("/api/v1/workflows", mapOf("name" to trigger, "plan" to plan)).ok(201).text("id")
            s.admin.post("/api/v1/workflows/$flow/publication", mapOf("note" to "x", "version" to 1)).ok()
        }
        val contract = s.contract()
        (1..5).forEach { s.sale("C-$it") }
        s.file(*(1..5).map { "C-$it;ACT;$today;Tarjeta;100" }.toTypedArray())
        val results = runBlocking { List(6) { async(Dispatchers.IO) { call(s.admin, HttpMethod.POST, "$base/batches", mapOf("contractId" to contract, "lastDay" to today.toString())) } }.awaitAll() }
        val created = results.single { it.status == 201 }.body
        assertTrue(results.filter { it.status != 201 }.all { it.status == 409 })
        assertEquals("100.00", created.total())
        s.step(created, "approval")
        s.batch(contract, 409) // no queda nada
        val titles = eventually("las tareas") { s.admin.get("/api/v1/tasks?limit=200").ok().toList().map { it["item"].text("title") }.takeIf { it.size == 6 } }
        assertContains(titles, "Cobrar C-1: Activación")
        assertContains(titles, "Facturar lote 1 por 100.00")
        assertFalse(titles.toSet().size < 6)
    }

    // ---- factura electrónica ----
    private fun Space.electronic(contract: String) {
        admin.put("$base/invoicing-account", mapOf("emissionPointId" to POINT, "apiKey" to "stv_clave_de_prueba", "accounts" to mapOf("receivable" to "1.1", "income" to "4.1", "vat" to "2.1", "bank" to "1.0", "withholding" to "1.2"))).ok()
        admin.put("$base/contracts/$contract/billing-data", mapOf("data" to mapOf("idType" to "RUC", "number" to "1710034065001", "name" to "Banco AAA", "email" to "pagos@example.com"))).ok()
    }
    private fun Space.documents(batch: JsonNode) = admin.get("$base/batches/${batch.batchId()}/electronic-documents").ok().toList()
    private fun Space.emit(batch: JsonNode, vararg body: Pair<String, Any?>, code: Int = 202) = admin.post("$base/batches/${batch.batchId()}/electronic-documents", mapOf(*body)).ok(code)

    @Test fun `an approved batch becomes an invoice authorized by the SRI and a credit note corrects it`() {
        val s = Space()
        val contract = s.contract(s.plan(ACTIVATION, mapOf("key" to "pen", "name" to "Cancelación", "kind" to "PENALTY", "milestone" to "CANCELLED", "levels" to listOf(mapOf("fixed" to "3")))))
        s.sale("E-1"); s.sale("E-2"); s.sale("E-3")
        s.file("E-1;ACT;$today;Tarjeta;100", "E-2;ACT;$today;Tarjeta;100", "E-3;CAN;$today;Tarjeta;100")
        val batch = s.step(s.batch(contract), "approval")
        assertContains(s.emit(batch, code = 409).toString(), "punto de emisión")
        s.electronic(contract)
        val account = s.admin.get("$base/invoicing-account").ok()
        assertTrue(account["ready"].booleanValue() && "stv_" !in account.toString())
        s.admin.put("$base/contracts/$contract/billing-data", mapOf("data" to mapOf("idType" to "RUC", "number" to "1710034065", "name" to "X"), "version" to 1)).ok(400)

        s.emit(batch)
        s.emit(batch, code = 409) // ya va una en camino
        s.invoice(batch, "001-001-000000001", "1.00", 409)
        val invoiced = eventually("la factura autorizada") { s.admin.get("$base/batches/${batch.batchId()}").ok()["view"]["batch"].takeIf { it.text("status") == "INVOICED" } }
        // 40 de activaciones menos 3 de penalización, más 15 % de IVA.
        assertEquals("42.55", invoiced["invoice"].text("total"))
        assertContains(Regex("001-002-\\d{9}").find(invoiced["invoice"].text("number"))?.value.orEmpty(), "001-002-")
        val sent = issuer.calls.filter { it.method == "POST" && it.path == "/api/v1/invoices" && s.documents(batch)[0].text("id") == it.headers["idempotency-key"] }
        val body = JSON.readTree(sent.last().body)
        assertEquals(listOf("40.00" to "3.00"), body["lines"].toList().map { it["unitPrice"].asString().toBigDecimal().setScale(2).toPlainString() to it["discount"].asString().toBigDecimal().setScale(2).toPlainString() })
        assertEquals("04", body["buyer"].text("idType"))
        assertEquals("Bearer stv_clave_de_prueba", sent.last().headers["authorization"])
        val document = s.documents(batch).single().text("id")
        val file = http.get().uri("$base/batches/${batch.batchId()}/electronic-documents/$document/file").header("Authorization", "Bearer ${FakeManagement.token(s.admin)}").exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody
        assertEquals("%PDF-ride", file)

        val entries = http.get().uri("$base/accounting-entries?from=$today&to=$today").header("Authorization", "Bearer ${FakeManagement.token(s.admin)}").exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!
        for (part in listOf("\"1.1\"", "\"42.55\";\"\"", "\"4.1\"", "\"\";\"37.00\"", "\"2.1\"", "\"\";\"5.55\"")) assertContains(entries, part)

        s.file("E-1;CAN;$today;Tarjeta;100")
        val credit = s.step(s.batch(contract), "approval")
        assertContains(s.emit(credit, code = 400).toString(), "nota de crédito")
        s.emit(credit, "supportBatchId" to batch.batchId(), "reason" to "Cancelada")
        val noted = eventually("la nota de crédito") { s.admin.get("$base/batches/${credit.batchId()}").ok()["view"]["batch"].takeIf { it.text("status") == "INVOICED" } }
        assertTrue(noted["invoice"].text("total").startsWith("-"))
        assertEquals(invoiced["invoice"].text("number"), JSON.readTree(issuer.calls.last { it.path.endsWith("/credit-notes") }.body)["data"]["support"].text("number"))
    }

    @Test fun `a rejected invoice leaves the batch free and the bank settlement shows the differences`() {
        val s = Space()
        val contract = s.contract()
        s.sale("R-1"); s.sale("R-2"); s.sale("R-3")
        s.file("R-1;ACT;$today;Tarjeta;100", "R-2;ACT;$today;Tarjeta;100", "R-3;ACT;$today;Tarjeta;100")
        val batch = s.step(s.batch(contract), "approval")
        s.electronic(contract)
        s.admin.put("$base/contracts/$contract/billing-data", mapOf("data" to mapOf("idType" to "RUC", "number" to "1710034065001", "name" to "RECHAZADO"), "version" to 1)).ok()
        s.emit(batch)
        val rejected = eventually("el rechazo") { s.documents(batch).single().takeIf { it.text("status") == "REJECTED" } }
        assertContains(rejected.text("error"), "RUC no existe")
        assertEquals("APPROVED", s.admin.get("$base/batches/${batch.batchId()}").ok()["view"]["batch"].text("status"))

        fun settle(text: String) = http.put().uri("$base/batches/${batch.batchId()}/settlement").header("Authorization", "Bearer ${FakeManagement.token(s.admin)}").header("Content-Type", "text/csv").bodyValue(text).exchange().expectBody(String::class.java).returnResult().let { it.status.value() to JSON.readTree(it.responseBody) }
        assertEquals(400, settle("R-1;20.00\nR-2;1.234").first)
        val compared = settle("Solicitud;Comisión\nR-1;20,00\nR-2;15.00\nR-9;20.00").second["settlement"]["comparison"]
        assertEquals(mapOf("R-2" to "AMOUNT_DIFFERS", "R-3" to "NOT_PAID", "R-9" to "NOT_CHARGED"), compared["differences"].toList().associate { it.text("reference") to it.text("result") })

        // Vencida: se avisa una sola vez.
        s.invoice(batch, "001-001-000000777", "69.00")
        sql(s.admin, "UPDATE billing_batch SET due_on = current_date - 2, issued_on = current_date - 40")
        eventually("el aviso de vencimiento") { count(s.admin, "SELECT count(*) FROM outbox_event WHERE type = 'BillingBatchOverdue'").takeIf { it == 1 } }
    }

    private fun count(admin: Person, query: String): Int = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
        c.createStatement().executeQuery(query).run { next(); getInt(1) }
    }

    private fun sql(admin: Person, statement: String): Int = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
        c.createStatement().executeUpdate(statement)
    }

    companion object {
        private val serial = AtomicInteger()
        private const val POINT = "7b0a1f52-3c4d-4e5f-8a9b-0c1d2e3f4a5b"
        /** STUVVION Facturación de mentira: acepta, tarda una consulta y autoriza en producción; el total es el de los pagos. */
        private val issued = ConcurrentHashMap<String, Pair<String, String>>()
        private val issuer = FakeApi { call ->
            fun answer(id: String, state: String, total: String, error: String? = null): String {
                val key = "25122026" + "01" + "1790012345001" + "2" + "001002" + "%09d".format(Math.floorMod(id.hashCode(), 1_000_000_000)) + "1234567810"
                return """{"id":"$id","accessKey":"$key","environment":2,"state":"$state","total":$total,"authorizedAt":${if (state == "AUTHORIZED") "\"2026-12-25T10:00:00Z\"" else "null"},"lastError":${error?.let { "\"$it\"" } ?: "null"}}"""
            }
            when {
                call.path.endsWith("/ride.pdf") -> FakeApi.Answer(200, "%PDF-ride".toByteArray(), "application/pdf")
                call.method == "POST" -> {
                    val body = HttpIT.JSON.readTree(call.body)
                    val id = UUID.nameUUIDFromBytes(call.headers.getValue("idempotency-key").toByteArray()).toString()
                    val lines = (body["data"] ?: body)["lines"].toList().sumOf { (it["unitPrice"].asString().toBigDecimal() - it["discount"].asString().toBigDecimal()) }
                    val total = body["payments"]?.get(0)?.get("total")?.asString() ?: (lines * "1.15".toBigDecimal()).setScale(2, RoundingMode.HALF_UP).toPlainString()
                    issued[id] = (if ("RECHAZADO" in call.body) "NOT_AUTHORIZED" else "AUTHORIZED") to total
                    FakeApi.Answer(202, answer(id, "SIGNED", total))
                }
                else -> call.path.substringAfterLast('/').let { id -> issued.getValue(id).let { (state, total) -> FakeApi.Answer(200, answer(id, state, total, "RUC no existe".takeIf { state != "AUTHORIZED" })) } }
            }
        }
        private val ACTIVATION = mapOf("key" to "act", "name" to "Activación", "milestone" to "ACTIVATED", "levels" to listOf(mapOf("fixed" to "20")), "reversedBy" to listOf("RETURNED", "CANCELLED"), "reversalDays" to 90)

        @JvmStatic @DynamicPropertySource
        fun revenue(registry: DynamicPropertyRegistry) {
            registry.add("cx.ingestion.workers") { "2" }
            registry.add("cx.ingestion.poll-interval") { "100ms" }
            registry.add("cx.telephony.key") { Base64.getEncoder().encodeToString(ByteArray(32) { 9 }) }
            registry.add("cx.revenue.invoicing-url") { issuer.url }
            registry.add("cx.revenue.invoicing-interval") { "300ms" }
        }
    }
}
