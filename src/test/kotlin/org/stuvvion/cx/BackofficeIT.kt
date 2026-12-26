package org.stuvvion.cx

import java.sql.SQLException
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.FakeManagement
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 8: operaciones de los bancos, entregas, casos y conciliación, desde el archivo hasta los flujos. */
@Tag("integration")
class BackofficeIT : HttpIT() {
    private val office = "/api/v1/backoffice"
    private val today = LocalDate.now(ZoneId.of("America/Guayaquil"))
    private fun JsonNode.version() = this["version"].longValue()
    private fun JsonNode.orNull(field: String) = this[field]?.takeIf { !it.isNull }?.stringValue()

    private inner class Space(suggested: Boolean = true) {
        val admin = workspace()
        val bank = institution("AAA")
        val statuses: Map<String, String> = if (suggested) admin.post("$office/statuses/suggested").ok(201).toList().associate { it["plan"].text("name") to it.text("id") } else emptyMap()
        init { template(bank) }

        fun institution(code: String) = admin.post("/api/v1/institutions", mapOf("code" to code, "name" to "Banco $code", "kind" to "BANK")).ok(201).text("id")
        private fun column(field: String, vararg extra: Pair<String, Any?>) = mapOf("field" to field, "label" to field, "header" to field) + extra
        fun template(institution: String) {
            val columns = listOf(
                column("solicitud", "key" to true), column("estado"), column("fecha_estado", "type" to "DATE", "dateFormat" to "yyyy-MM-dd"), column("motivo"), column("producto"), column("monto", "type" to "DECIMAL"), column("nombre"),
                column("documento", "type" to "DOCUMENT", "sensitive" to true), column("agencia"), column("cuenta", "sensitive" to true),
            )
            val plan = mapOf("target" to "OPERATIONS", "format" to "DELIMITED", "headerRow" to 1, "firstRow" to 2, "columns" to columns, "autoApprove" to false)
            val id = admin.post("/api/v1/ingestion/templates", mapOf("institutionId" to institution, "name" to "Operaciones", "plan" to plan)).ok(201).text("id")
            admin.post("/api/v1/ingestion/templates/$id/versions/1/publication").ok()
        }

        /** Envía un archivo del banco, lo aprueba y espera a que termine. Devuelve los totales. */
        fun file(vararg rows: String, institution: String = bank): JsonNode {
            val text = (listOf("solicitud;estado;fecha_estado;motivo;producto;monto;nombre;documento;agencia;cuenta") + rows).joinToString("\n")
            val request = http.post().uri("/api/v1/ingestion/files?name=estados-${serial.incrementAndGet()}.csv&institutionId=$institution").header("Authorization", "Bearer ${FakeManagement.token(admin)}")
            val sent = request.header("Content-Type", "application/octet-stream").bodyValue(text.toByteArray()).exchange().expectBody(String::class.java).returnResult()
            assertEquals(201, sent.status.value(), sent.responseBody)
            val id = JSON.readTree(sent.responseBody)["batch"].text("id")
            fun batch(status: String) = eventually("el lote en $status") { admin.get("/api/v1/ingestion/batches/$id").ok()["summary"]["batch"].takeIf { it.text("status") == status } }
            batch("REVIEW")
            admin.post("/api/v1/ingestion/batches/$id/approval").ok()
            return batch("COMPLETED")["counts"].also { assertEquals(0, it["failed"].intValue(), admin.get("/api/v1/ingestion/batches/$id/rows").body.toString()) }
        }

        fun operations(query: String = "", who: Person = admin) = who.get("$office/operations?$query").ok().toList()
        fun operation(reference: String): JsonNode = operations("search=$reference").first { it["operation"].text("reference") == reference }.let { admin.get("$office/operations/${it["operation"].text("id")}").ok() }
        fun status(reference: String) = operation(reference)["view"].orNull("status")
        fun customer(name: String, document: String? = null, institution: String? = bank): String = admin.post(
            "/api/v1/customers", mapOf("kind" to "PERSON", "name" to name, "institutionId" to institution) + if (document == null) emptyMap() else mapOf("documentType" to "CEDULA", "documentNumber" to document),
        ).ok(201)["customer"].text("id")
        fun sale(customer: String, reference: String?, amount: String = "100.00") =
            admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to "Tarjeta", "amount" to amount, "externalReference" to reference)).ok(201)["sale"]
        fun queue(name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/operations/queues", mapOf("name" to name) + extra).ok(201).text("id")
        fun flow(trigger: String, title: String, queue: String, vararg checks: Map<String, String>) {
            val plan = mapOf("trigger" to trigger, "condition" to mapOf("match" to "ALL", "checks" to checks.toList()), "steps" to listOf(mapOf("key" to "t", "kind" to "TASK", "title" to title, "queueId" to queue)))
            val draft = admin.post("/api/v1/workflows", mapOf("name" to "$trigger ${serial.incrementAndGet()}", "plan" to plan)).ok(201)
            admin.post("/api/v1/workflows/${draft.text("id")}/publication", mapOf("note" to "x", "version" to 1)).ok()
        }
        fun tasks() = admin.get("/api/v1/tasks").ok().toList().map { it["item"] }
        fun mapStatus(original: String, status: String, who: Person = admin, code: Int = 200): JsonNode {
            val waiting = admin.get("$office/bank-statuses").ok().toList().first { it["status"].text("original") == original }["status"]
            return who.put("$office/bank-statuses/${waiting.text("id")}", mapOf("statusId" to statuses.getValue(status), "version" to waiting.version())).ok(code)
        }
        /** Dice de antemano qué significan los estados del banco. */
        fun known(vararg pairs: Pair<String, String>) {
            file(*pairs.mapIndexed { i, (original, _) -> "previa-$i-$original;$original;;;;;;;;" }.toTypedArray())
            pairs.forEach { (original, status) -> mapStatus(original, status) }
            eventually("las equivalencias") { operations("waiting=true").isEmpty().takeIf { it } }
        }
        fun texts(reference: String) = operation(reference)["events"].toList().map { it["event"].text("text") }
    }

    // ---- estados ----
    @Test fun `an unknown bank status waits for a person and is then applied to every operation`() {
        val s = Space()
        val queue = s.queue("Revisión")
        s.flow("BankStatusUnknown", "Revisar «{bankStatus}»", queue)
        val counts = s.file("S-1;En ruta;2026-01-10;;Tarjeta Oro;1.500,00;;;Centro;123456".replace("1.500,00", "1500.00"), "S-2;en  RUTA;2026-01-11;;;;;;;")
        assertEquals(2, counts["applied"].intValue())
        val waiting = s.admin.get("$office/bank-statuses").ok().toList().single()
        assertEquals("En ruta" to 2, waiting["status"].text("original") to waiting["waiting"].intValue())
        val first = s.operation("S-1")
        assertEquals("En ruta", first["view"]["operation"].text("bankText"))
        assertTrue(first["view"]["status"].isNull)
        assertEquals("1500.00", first["view"]["operation"].text("amount"))
        assertEquals("""{"agencia":"Centro"}""", first["view"]["operation"]["data"].toString()) // el número de cuenta, sensible, se queda en el archivo
        assertEquals(listOf("Revisar «En ruta»"), eventually("una sola tarea") { s.tasks().takeIf { it.isNotEmpty() } }.map { it.text("title") })

        s.mapStatus("En ruta", "Aprobada")
        eventually("aplicar la equivalencia") { (s.status("S-1") == "Aprobada" && s.status("S-2") == "Aprobada").takeIf { it } }
        assertEquals("2026-01-10", s.operation("S-1")["view"]["operation"].text("statusOn"))
        // El historial conserva lo que dijo el banco.
        val said = s.operation("S-2")["events"].toList().filter { !it["event"]["bankText"].isNull }
        assertEquals(listOf(false, true), said.map { it["event"]["applied"].booleanValue() })
        assertEquals("en  RUTA", said[0]["event"].text("bankText"))
        assertContains(actions(s.admin), "bank_status.mapped")

        // Otro banco con la misma palabra no hereda la equivalencia.
        val other = s.institution("BBB").also { s.template(it) }
        s.file("S-1;En ruta;;;;;;;;", institution = other)
        assertEquals(2, s.operations("search=S-1").size)
        assertEquals(1, s.operations("waiting=true").size)
    }

    @Test fun `repeated, late and forbidden statuses never overwrite the history`() {
        val s = Space()
        s.known("APR" to "Aprobada", "RECH" to "Rechazada", "ACT" to "Activada")
        s.file("X-1;APR;2026-02-01;;;;;;;")
        assertEquals(1, s.file("X-1;apr;2026-02-05;;;;;;;")["existing"].intValue())
        s.file("X-1;ACT;2026-01-15;;;;;;;")
        assertEquals("Aprobada", s.status("X-1"))
        assertContains(s.texts("X-1").last(), "Llegó tarde")
        s.file("X-1;RECH;2026-02-10;Sin cupo;;;;;;")
        assertEquals("Rechazada", s.status("X-1"))
        assertContains(s.texts("X-1").last(), "Sin cupo")

        // Rechazada es final: activarla lo decide una persona.
        s.file("X-1;ACT;2026-02-20;;;;;;;")
        assertEquals("Rechazada", s.status("X-1"))
        val exception = s.admin.get("$office/exceptions").ok().toList().single()["exception"]
        assertEquals("UNEXPECTED_STATUS", exception.text("kind"))
        s.admin.post("$office/exceptions/${exception.text("id")}/resolution", mapOf("accept" to true, "note" to "")).ok(400)
        val after = s.admin.post("$office/exceptions/${exception.text("id")}/resolution", mapOf("accept" to true, "note" to "El banco lo confirmó por correo")).ok()
        assertEquals("Activada", after["view"].text("status"))
        assertEquals("2026-02-20", after["view"]["operation"].text("activatedOn"))
        s.admin.post("$office/exceptions/${exception.text("id")}/resolution", mapOf("accept" to false, "note" to "x")).ok(409)

        for (sql in listOf("UPDATE operation_event SET text = 'x'", "DELETE FROM operation_event", "DELETE FROM bank_operation", "UPDATE operation_exception SET note = 'x'", "UPDATE operation_exception SET opened_at = now()")) {
            assertFailsWith<SQLException>(sql) { sql(s.admin, sql) }
        }
    }

    @Test fun `mapping may need a second person and statuses are configured with permission`() {
        val s = Space()
        s.file("P-1;Nuevo;;;;;;;;")
        val (second, _) = join(s.admin, role(s.admin, "Segunda", "backoffice.statuses", "configuration.approve", "institutions.all"), "segunda")
        s.admin.put("/api/v1/settings/configuration.approvalRequired", mapOf("value" to true, "expectedVersion" to 0)).ok()
        assertEquals(s.statuses["Ingresada"], s.mapStatus("Nuevo", "Ingresada")["status"].text("proposedId"))
        s.mapStatus("Nuevo", "Ingresada", code = 409)
        s.mapStatus("Nuevo", "Aprobada", second) // otra propuesta, no una confirmación
        assertEquals(s.statuses["Aprobada"], s.mapStatus("Nuevo", "Aprobada")["status"].text("statusId"))
        eventually("aplicarla") { (s.status("P-1") == "Aprobada").takeIf { it } }

        s.admin.post("$office/statuses", mapOf("name" to "aprobada")).ok(409)
        s.admin.post("$office/statuses", mapOf("name" to "Visitada", "next" to listOf(UUID.randomUUID()))).ok(400)
        s.admin.post("$office/statuses/suggested").ok(409)
        val (reader, _) = join(s.admin, role(s.admin, "Lector", "backoffice.read"))
        reader.get("$office/statuses").ok()
        reader.post("$office/statuses", mapOf("name" to "Otra")).ok(403)
        assertEquals(emptyList(), s.operations(who = reader)) // no está autorizado en ese banco
        reader.get("$office/operations/${s.operation("P-1")["view"]["operation"].text("id")}").ok(404)
    }

    // ---- clientes y ventas ----
    @Test fun `an operation belongs to the sale with its number, before or after the file`() {
        val s = Space()
        val ana = s.customer("Ana", "0102030400")
        s.sale(ana, "V-1")
        s.file("V-1;;;;Tarjeta;100;Ana Paz;0102030400;;", "V-2;;;;Tarjeta;50;;;;", "V-3;;;;;;Luis Mora;1710034065;;")
        assertEquals(ana, s.operation("V-1")["view"]["operation"].text("customerId"))
        assertTrue(s.operation("V-2")["view"]["operation"]["customerId"].isNull)
        assertEquals("Luis Mora", s.operation("V-3")["view"].text("customerName"))
        assertEquals(emptyList(), s.admin.get("$office/exceptions").ok().toList())

        // La venta llega después del archivo; el documento de la otra es de otra persona.
        s.sale(ana, "V-2")
        s.sale(ana, "V-3")
        eventually("unir las ventas") { s.operations("customerId=$ana").takeIf { it.size == 3 } }
        val exception = s.admin.get("$office/exceptions").ok().toList().single()
        assertEquals("OTHER_CUSTOMER" to "V-3", exception["exception"].text("kind") to exception.text("reference"))
        assertContains(exception["exception"].text("detail"), "Luis Mora")

        // Sin número en la venta, la une una persona, y una sola vez.
        s.file("V-4;;;;;;;;;")
        val loose = s.sale(ana, null).text("id")
        val fourth = s.operation("V-4")["view"]["operation"]
        s.admin.post("$office/operations/${fourth.text("id")}/sale", mapOf("saleId" to loose, "version" to fourth.version())).ok()
        s.file("V-5;;;;;;;;;")
        val fifth = s.operation("V-5")["view"]["operation"]
        s.admin.post("$office/operations/${fifth.text("id")}/sale", mapOf("saleId" to loose, "version" to fifth.version())).ok(409)
        val own = s.sale(s.customer("Propio", institution = null), null).text("id")
        s.admin.post("$office/operations/${fifth.text("id")}/sale", mapOf("saleId" to own, "version" to fifth.version())).ok(400)
    }

    @Test fun `a different amount is never replaced silently, and a decision is not asked twice`() {
        val s = Space()
        s.file("M-1;;;;Tarjeta;100;;;;")
        s.file("M-1;;;;TARJETA;120;;;;")
        assertEquals("100.00", s.operation("M-1")["view"]["operation"].text("amount"))
        fun open() = s.admin.get("$office/exceptions").ok().toList().map { it["exception"] }
        s.admin.post("$office/exceptions/${open().single().text("id")}/resolution", mapOf("accept" to false, "note" to "Error del banco")).ok()
        assertEquals(1, s.file("M-1;;;;Tarjeta;120;;;;")["existing"].intValue())
        assertEquals(0, open().size)
        s.file("M-1;;;;Tarjeta;130;;;;")
        assertEquals("130.00", s.admin.post("$office/exceptions/${open().single().text("id")}/resolution", mapOf("accept" to true, "note" to "Correcto")).ok()["view"]["operation"].text("amount"))
    }

    // ---- entregas ----
    @Test fun `a delivery is coordinated again until it is done, and flows follow it`() {
        val s = Space()
        val customer = s.customer("Eva")
        s.sale(customer, "D-1")
        s.file("D-1;;;;Tarjeta;100;;;;")
        val queue = s.queue("Entregas")
        s.flow("DeliveryFailed", "Llamar por {reference}: {reason}", queue)
        s.flow("ProductDelivered", "Confirmar {reference}", queue)
        val id = s.operation("D-1")["view"]["operation"].text("id")
        fun plan(day: LocalDate) = mapOf("day" to day.toString(), "address" to "Av. Loja 123", "recipient" to "Eva", "slot" to "9:00 a 12:00")
        fun last(detail: JsonNode) = detail["deliveries"].toList().first()
        s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today.minusDays(1)))).ok(400)
        s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today))).ok(201)
        s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today.plusDays(1)))).ok(400) // falta el motivo
        val second = last(s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today), "reason" to "Lo pidió")).ok(201))
        assertEquals(2, second["attempt"].intValue())
        val sent = last(s.admin.post("$office/deliveries/${second.text("id")}/dispatch", mapOf("version" to second.version())).ok())
        s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today), "reason" to "x")).ok(409)
        s.admin.post("$office/deliveries/${second.text("id")}/completion", mapOf("version" to second.version(), "text" to "Eva")).ok(409) // versión vieja
        s.admin.post("$office/deliveries/${second.text("id")}/failure", mapOf("version" to sent.version(), "text" to "No estaba")).ok()
        eventually("la tarea del fallo") { s.tasks().find { it.text("title") == "Llamar por D-1: No estaba" } }.let { assertEquals(id, it.text("subjectId")) }

        val third = last(s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today))).ok(201))
        assertEquals(1, s.admin.get("$office/deliveries").ok().size())
        assertEquals(1, s.admin.get("$office/summary").ok()["deliveriesToday"].intValue())
        val done = s.admin.post("$office/deliveries/${third.text("id")}/completion", mapOf("version" to third.version(), "text" to "Recibió Eva")).ok()
        assertEquals(today.toString(), done["view"]["operation"].text("deliveredOn"))
        s.admin.post("$office/operations/$id/deliveries", mapOf("plan" to plan(today))).ok(409)
        eventually("la tarea de confirmar") { s.tasks().find { it.text("title") == "Confirmar D-1" } }
        assertEquals(2, s.operation("D-1")["tasks"].size())
        assertEquals(2, s.admin.get("$office/deliveries?open=false").ok().size() - 1) // cancelada, fallida y entregada

        // Que el banco lo diga después no lo entrega dos veces, y una rechazada no se reparte.
        s.known("ENT" to "Entregada", "RECH" to "Rechazada")
        s.file("D-1;ENT;;;;;;;;", "D-2;RECH;;;;;;;;")
        Thread.sleep(1500)
        assertEquals(1, s.tasks().count { it.text("title") == "Confirmar D-1" })
        s.admin.post("$office/operations/${s.operation("D-2")["view"]["operation"].text("id")}/deliveries", mapOf("plan" to plan(today))).ok(409)
        val history = eventually("el historial") { s.admin.get("/api/v1/customers/$customer/timeline").ok().toList().map { it.text("text") }.takeIf { t -> t.any { "entregado. Recibió Eva" in it } } }
        assertTrue(history.any { "No estaba" in it })
        assertFailsWith<SQLException> { sql(s.admin, "UPDATE delivery SET result = 'x' WHERE status = 'DELIVERED'") }

        // Con una tarea abierta todavía no se puede eliminar a la persona; después, la operación queda sin decir de quién fue.
        val request = "/api/v1/privacy-requests/${privacyRequest(s.admin, "ERASURE", customer)}"
        s.admin.post("$request/verification", mapOf("proof" to "Cédula", "version" to 1)).ok()
        s.admin.post("$request/approval", mapOf("version" to 2)).ok()
        s.admin.post("$request/fulfilment", mapOf("text" to "x", "version" to 3)).let { assertEquals(409, it.status); assertContains(it.body.text("message"), "tareas sin cerrar") }
        s.admin.post("$request/rejection", mapOf("text" to "Tiene una entrega en curso", "version" to 3)).ok()
        for (task in s.tasks()) s.admin.post("/api/v1/tasks/${task.text("id")}/cancellation", mapOf("text" to "Ya no hace falta")).ok()
        forget(s.admin, customer, "Av. Loja 123", "\"Eva\"", "Recibió Eva", ",Eva,")
        assertEquals("(eliminado)", s.operation("D-1")["deliveries"].toList().first()["plan"].text("address"))
    }

    // ---- casos ----
    @Test fun `a case is attended with a task and closes with it`() {
        val s = Space()
        val customer = s.customer("Rosa")
        val queue = s.queue("Reclamos", "slaMinutes" to 60, "evidenceRequired" to true)
        val (agent, _) = join(s.admin, role(s.admin, "Agente", "cases.work", "institutions.all"))
        fun open(vararg extra: Pair<String, Any?>) = mapOf("customerId" to customer, "kind" to "CLAIM", "title" to "Cobro doble") + extra
        val first = agent.post("/api/v1/cases", open("queueId" to queue, "priority" to "HIGH")).ok(201)
        assertEquals(1, first["view"]["case"]["number"].intValue())
        assertEquals("Caso 1: Cobro doble", first["tasks"].single().text("title"))
        assertEquals(2, agent.post("/api/v1/cases", open()).ok(201)["view"]["case"]["number"].intValue())
        s.file("C-1;;;;;;;;;")
        agent.post("/api/v1/cases", open("operationId" to s.operation("C-1")["view"]["operation"].text("id"))).ok(400) // no es suya
        agent.get("$office/operations").ok(403)

        val path = "/api/v1/cases/${first["view"]["case"].text("id")}"
        agent.post("$path/notes", mapOf("text" to "Llamé al banco")).ok()
        agent.post("$path/resolution", mapOf("text" to "Se devolvió")).ok(409) // la cola exige evidencia
        s.admin.post("/api/v1/tasks/${first["tasks"].single().text("id")}/notes", mapOf("text" to "Comprobante 9", "evidence" to true)).ok()
        val closed = agent.post("$path/resolution", mapOf("text" to "Se devolvió")).ok()
        assertEquals("DONE" to "Se devolvió", closed["tasks"].single().text("status") to closed["view"]["case"].text("resolution"))
        agent.post("$path/notes", mapOf("text" to "x")).ok(409)
        assertEquals(1, agent.get("/api/v1/cases?open=true&customerId=$customer").ok().size())
        assertEquals(1, agent.get("/api/v1/cases?search=1").ok().size())
        assertFailsWith<SQLException> { sql(s.admin, "UPDATE service_case SET title = 'x' WHERE closed_at IS NOT NULL") }
        for (case in agent.get("/api/v1/cases?open=true&customerId=$customer").ok().toList()) agent.post("/api/v1/cases/${case["case"].text("id")}/resolution", mapOf("text" to "Repetido")).ok()
        for (task in s.tasks().filter { it.text("status") !in setOf("DONE", "CANCELLED") }) s.admin.post("/api/v1/tasks/${task.text("id")}/cancellation", mapOf("text" to "x")).ok()
        forget(s.admin, customer, "Rosa", "Cobro doble", "Llamé al banco", "Comprobante 9", "Se devolvió")
    }

    @Test fun `a wrong link is undone for good and many operations are handled at once`() {
        val s = Space()
        val ana = s.customer("Ana", "0102030400")
        s.sale(ana, "W-1")
        s.file("W-1;;;;Tarjeta;100;Luis Mora;1710034065;;", "W-2;;;;;;;;;", "W-3;;;;;;;;;")
        fun operation() = s.operation("W-1")["view"]
        assertEquals(ana, operation()["operation"].text("customerId"))
        val path = "$office/operations/${operation()["operation"].text("id")}/sale/separation"
        s.admin.post(path, mapOf("reason" to "", "version" to operation()["operation"].version())).ok(400)
        s.admin.post(path, mapOf("reason" to "Es de Luis", "version" to operation()["operation"].version())).ok()
        assertTrue(operation()["operation"]["saleId"].isNull)
        assertTrue(operation()["operation"]["customerId"].isNull)
        assertEquals(0, s.admin.get("$office/exceptions").ok().size())
        s.file("W-1;;;;Tarjeta;100;Luis Mora;1710034065;Norte;") // el mismo número no la vuelve a unir
        assertTrue(operation()["operation"]["saleId"].isNull)
        assertEquals("Luis Mora", operation().text("customerName"))
        s.admin.post(path, mapOf("reason" to "x", "version" to operation()["operation"].version())).ok(409)

        val queue = s.queue("Revisión")
        val ids = listOf("W-1", "W-2", "W-3").map { s.operation(it)["view"]["operation"].text("id") }
        val unknown = UUID.randomUUID().toString()
        val result = s.admin.post("$office/operations/tasks", mapOf("operationIds" to ids + unknown, "queueId" to queue, "title" to "Llamar al banco")).ok()
        assertEquals(3 to unknown, result["done"].intValue() to result["failures"].single().text("id"))
        assertEquals(3, s.tasks().size)
        s.file("W-1;;;;Otra;200;;;;")
        val open = s.admin.get("$office/exceptions").ok().toList().map { it["exception"].text("id") }
        assertEquals(1, s.admin.post("$office/exceptions/resolution", mapOf("exceptionIds" to open, "accept" to true, "note" to "Confirmado")).ok()["done"].intValue())
        assertEquals("200.00", operation()["operation"].text("amount"))
        s.admin.post("$office/exceptions/resolution", mapOf("exceptionIds" to emptyList<String>(), "accept" to true, "note" to "x")).ok(400)
    }

    @Test fun `a case is reopened keeping what was answered, and an open reconciliation can be discarded`() {
        val s = Space()
        val opened = s.admin.post("/api/v1/cases", mapOf("customerId" to s.customer("Rosa"), "kind" to "CLAIM", "title" to "Cobro doble", "queueId" to s.queue("Reclamos"))).ok(201)
        val path = "/api/v1/cases/${opened["view"]["case"].text("id")}"
        s.admin.post("$path/reopening", mapOf("reason" to "x")).ok(409)
        s.admin.post("$path/resolution", mapOf("text" to "Se devolvió")).ok()
        assertFailsWith<SQLException> { sql(s.admin, "UPDATE service_case SET closed_at = NULL, closed_by = NULL, resolution = NULL, title = 'x', reopened = 1") }
        val again = s.admin.post("$path/reopening", mapOf("reason" to "Volvió a pasar", "queueId" to s.queue("Segunda línea"))).ok()
        assertEquals(1, again["view"]["case"]["reopened"].intValue())
        assertTrue(again["view"]["case"]["closedAt"].isNull)
        assertEquals(2, again["tasks"].size())
        assertTrue(again["entries"].toList().map { it.text("text") }.containsAll(listOf("Se resolvió: Se devolvió", "Se reabrió: Volvió a pasar")))
        s.admin.post("$path/resolution", mapOf("text" to "Resuelto del todo")).ok()

        s.file("D-1;;;;;50;;;;")
        val base = "/api/v1/reconciliations"
        fun create() = s.admin.post(base, mapOf("institutionId" to s.bank, "firstDay" to today.toString(), "lastDay" to today.toString())).ok(201)["reconciliation"].text("id")
        s.admin.delete("$base/${create()}").ok(204)
        assertEquals(0, s.admin.get(base).ok().size())
        assertContains(actions(s.admin), "reconciliation.discarded")
        val kept = create()
        s.admin.get("$base/$kept/items").ok().toList().forEach { s.admin.put("$base/$kept/items/${it.text("key")}/explanation", mapOf("text" to "Revisado")).ok() }
        s.admin.post("$base/$kept/closing", mapOf("note" to "Listo", "version" to 1)).ok()
        s.admin.delete("$base/$kept").ok(409)
        assertFailsWith<SQLException> { sql(s.admin, "DELETE FROM reconciliation") }
    }

    // ---- conciliación y portal ----
    @Test fun `every difference is explained before closing, and the bank only sees what is closed`() {
        val s = Space()
        val ana = s.customer("Ana")
        s.sale(ana, "R-1"); s.sale(ana, "R-2"); val third = s.sale(ana, "R-3").text("id"); s.sale(ana, "R-4")
        s.known("ACT" to "Activada", "RECH" to "Rechazada")
        s.file("R-1;ACT;;;;100;;;;", "R-2;ACT;;;;90;;;;", "R-4;RECH;;;;100;;;;", "=R-9;ACT;;;;10;;;;")
        val base = "/api/v1/reconciliations"
        s.admin.post(base, mapOf("institutionId" to s.bank, "firstDay" to today.toString(), "lastDay" to today.plusDays(1).toString())).ok(400)
        val view = s.admin.post(base, mapOf("institutionId" to s.bank, "firstDay" to today.toString(), "lastDay" to today.toString())).ok(201)
        val id = view["reconciliation"].text("id")
        fun totals(v: JsonNode) = v["totals"].toList().associate { it.text("result") to it["count"].intValue() }
        assertEquals(mapOf("MATCHED" to 1, "NOT_REPORTED" to 1, "NOT_SOLD" to 3, "AMOUNT_DIFFERS" to 1, "STATUS_DIFFERS" to 1), totals(view)) // 2 de NOT_SOLD son las que enseñaron los estados
        fun items(who: Person = s.admin) = who.get("$base/$id/items").ok().toList()
        fun explain(item: JsonNode, text: String) = s.admin.put("$base/$id/items/${item.text("key")}/explanation", mapOf("text" to text))
        explain(items().first { it.text("result") == "MATCHED" }, "x").ok(404)
        explain(items().first { it.orNull("reference") == "R-2" }, "Descuento").ok()
        explain(items().first { it.orNull("reference") == "R-3" }, "Aún no llega").ok()
        s.admin.post("$base/$id/closing", mapOf("note" to "Marzo", "version" to 1)).ok(409)

        // Cambian los datos: solo se conserva lo que sigue siendo cierto.
        s.file("R-3;ACT;;;;80;;;;")
        val again = s.admin.post("$base/$id/calculation").ok()
        assertEquals(2, totals(again)["AMOUNT_DIFFERS"])
        val now = items().associateBy { it.orNull("reference") }
        assertEquals("Descuento", now.getValue("R-2").text("explanation"))
        assertTrue(now.getValue("R-3")["explanation"].isNull)
        assertEquals(third, now.getValue("R-3").text("saleId"))

        val (banker, bankerId) = join(s.admin, role(s.admin, "Banco", "bank.portal"), "banco")
        s.admin.put("/api/v1/institutions/${s.bank}/members", mapOf("memberIds" to listOf(bankerId))).ok()
        assertEquals(0, banker.get(base).ok().size())
        banker.get("$base/$id/items").ok(404)
        items().filter { it.text("result") !in setOf("MATCHED", "PENDING") && it["explanation"].isNull }.forEach { explain(it, "Revisado").ok() }
        s.admin.post("$base/$id/closing", mapOf("note" to "Marzo", "version" to 1)).ok(409) // se recalculó desde entonces
        s.admin.post("$base/$id/closing", mapOf("note" to "Marzo", "version" to again["reconciliation"].version())).ok()
        s.admin.post("$base/$id/calculation").ok(409)
        assertFailsWith<SQLException> { sql(s.admin, "UPDATE reconciliation_item SET explanation = 'x'") }
        assertFailsWith<SQLException> { sql(s.admin, "DELETE FROM reconciliation_item") }

        val shown = banker.get(base).ok().toList().single()["reconciliation"]
        assertEquals("" to "Marzo", shown.text("createdBy") to shown.text("note"))
        assertTrue(shown["closedBy"].isNull)
        assertTrue(items(banker).all { it["explainedBy"].isNull })
        banker.post("$base/$id/calculation").ok(403)
        val report = http.get().uri("$base/$id/report").header("Authorization", "Bearer ${FakeManagement.token(banker)}").exchange().expectBody(String::class.java).returnResult().responseBody!!
        assertContains(report, "\"R-2\";\"Monto distinto\";\"100.00\";\"90.00\"")
        assertContains(report, "\"'=R-9\"")

        // El banco consulta sus operaciones, sin lo interno.
        val other = s.institution("BBB").also { s.template(it) }
        s.file("O-1;ACT;;;;;;;;", institution = other)
        val seen = s.operations(who = banker)
        assertFalse(seen.any { it["operation"].text("reference") == "O-1" })
        val detail = banker.get("$office/operations/${seen.first { it["operation"].text("reference") == "R-2" }["operation"].text("id")}").ok()
        assertTrue(detail["exceptions"].isEmpty && detail["tasks"].isEmpty && detail["events"].toList().all { it["event"].text("actor") == "" })
        banker.get("$office/exceptions").ok(403)
        banker.get("$office/deliveries").ok(403)
        workspace().get("$office/operations/${detail["view"]["operation"].text("id")}").ok(404)
    }

    private fun sql(admin: Person, statement: String): Int = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
        c.createStatement().executeUpdate(statement)
    }

    companion object {
        private val serial = AtomicInteger()

        @JvmStatic @DynamicPropertySource
        fun backoffice(registry: DynamicPropertyRegistry) {
            registry.add("cx.ingestion.workers") { "2" }
            registry.add("cx.ingestion.poll-interval") { "100ms" }
        }
    }
}
