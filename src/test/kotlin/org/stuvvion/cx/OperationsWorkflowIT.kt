package org.stuvvion.cx

import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 9: tareas, colas de trabajo, plazos y motor de workflow. */
@Tag("integration")
class OperationsWorkflowIT : HttpIT() {
    private fun queue(admin: Person, name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/operations/queues", mapOf("name" to name) + extra).ok(201).text("id")
    private fun task(who: Person, queue: String, title: String, vararg extra: Pair<String, Any?>) = who.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to title) + extra).ok(201)["view"]["item"]
    private fun tasks(who: Person, query: String = "") = who.get("/api/v1/tasks?$query").ok().toList().map { it["item"] }
    private fun titles(who: Person, query: String = "") = tasks(who, query).map { it.text("title") }
    private fun worker(admin: Person, name: String = "operador") = join(admin, role(admin, "Operador ${UUID.randomUUID()}", "tasks.work"), name)
    private fun customer(admin: Person, name: String, vararg extra: Pair<String, Any?>) = admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to name) + extra).ok(201)["customer"].text("id")
    private fun sale(admin: Person, customer: String, product: String, amount: String) = admin.post("/api/v1/sales", mapOf("customerId" to customer, "product" to product, "amount" to amount)).ok(201)
    private fun JsonNode.version() = this["version"].longValue()

    private fun step(key: String, kind: String, title: String, vararg extra: Pair<String, Any?>) = mapOf("key" to key, "kind" to kind, "title" to title) + extra
    private fun plan(trigger: String, vararg steps: Map<String, Any?>, checks: List<Map<String, String>> = emptyList()) =
        mapOf("trigger" to trigger, "condition" to mapOf("match" to "ALL", "checks" to checks), "steps" to steps.toList())
    private fun check(fact: String, op: String, value: String = "") = mapOf("fact" to fact, "op" to op, "value" to value)

    private fun publish(admin: Person, name: String, plan: Map<String, Any?>, vararg extra: Pair<String, Any?>): JsonNode {
        val draft = admin.post("/api/v1/workflows", mapOf("name" to name, "plan" to plan) + extra).ok(201)
        return admin.post("/api/v1/workflows/${draft.text("id")}/publication", mapOf("note" to "Primera versión", "version" to 1)).ok()
    }

    private fun runs(who: Person, workflow: JsonNode) = who.get("/api/v1/workflow-runs?workflowId=${workflow.text("id")}").ok().toList().map { it["run"] }
    private fun run(who: Person, workflow: JsonNode, status: String) = eventually("una ejecución $status") { runs(who, workflow).firstOrNull { it.text("status") == status } }
    private fun trail(who: Person, run: JsonNode) = who.get("/api/v1/workflow-runs/${run.text("id")}").ok()["entries"].toList().map { it.text("text") }

    private fun <T> database(tenant: UUID, action: (java.sql.Connection) -> T): T = TestDatabase.connect(TestDatabase.APP).use { c ->
        c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
        action(c)
    }
    private fun sql(admin: Person, statement: String) = database(admin.organization) { it.createStatement().executeUpdate(statement) }

    // ---- tareas ----
    @Test fun `a task is worked from the queue to its result`() {
        val admin = workspace()
        val (ana, anaId) = worker(admin)
        val (other, _) = worker(admin)
        val queue = queue(admin, "Entregas", "memberIds" to listOf(anaId), "slaMinutes" to 60, "evidenceRequired" to true)
        val id = task(admin, queue, "Llevar tarjeta", "customerId" to customer(admin, "Rosa"), "priority" to "HIGH").text("id")
        task(admin, queue, "Menos urgente")

        assertEquals(listOf("Llevar tarjeta", "Menos urgente"), titles(ana)) // por prioridad
        assertEquals(emptyList(), titles(other))
        other.get("/api/v1/tasks/$id").ok(404)
        ana.post("/api/v1/tasks/$id/start").ok(409) // todavía no es suya
        assertEquals(id, ana.post("/api/v1/tasks/next").ok()["view"]["item"].text("id"))
        ana.post("/api/v1/tasks/$id/take").ok(409)
        ana.post("/api/v1/tasks/$id/start").ok()
        val waiting = ana.post("/api/v1/tasks/$id/wait", mapOf("text" to "No estaba en casa")).ok()["view"]["item"]
        assertTrue(waiting["dueAt"].isNull && waiting["slaLeft"].intValue() in 58..60)
        assertEquals("IN_PROGRESS", ana.post("/api/v1/tasks/$id/start").ok()["view"]["item"].text("status"))
        ana.post("/api/v1/tasks/$id/completion", mapOf("text" to "Entregada")).ok(409) // falta la evidencia
        ana.post("/api/v1/tasks/$id/notes", mapOf("text" to "Guía 000123", "evidence" to true)).ok()
        val done = ana.post("/api/v1/tasks/$id/completion", mapOf("text" to "Entregada")).ok()
        assertEquals("DONE", done["view"]["item"].text("status"))
        assertEquals(listOf("CHANGE", "CHANGE", "CHANGE", "CHANGE", "CHANGE", "EVIDENCE", "CHANGE"), done["entries"].toList().map { it.text("kind") })
        ana.post("/api/v1/tasks/$id/notes", mapOf("text" to "tarde")).ok(409)
        assertFailsWith<SQLException> { sql(admin, "UPDATE work_item SET result = 'otra cosa' WHERE id = '$id'") }
        assertFailsWith<SQLException> { sql(admin, "UPDATE work_item_entry SET text = 'x'") }

        ana.get("/api/v1/tasks/summary").ok(403)
        val totals = admin.get("/api/v1/tasks/summary").ok()["queues"].toList().single()
        assertEquals(listOf(1L, 1L, 1L, 100L), listOf("open", "unassigned", "done", "onTimePercent").map { totals[it].longValue() })
        assertContains(actions(admin), "task.completed")
    }

    @Test fun `shifts and absences decide who receives work and how well each hour is covered`() {
        val admin = workspace()
        val zone = ZoneId.of("America/Guayaquil")
        val today = LocalDate.now(zone)
        val (ana, anaId) = worker(admin, "ana")
        val (_, luisId) = worker(admin, "luis")
        val queue = queue(admin, "Turnos", "memberIds" to listOf(anaId, luisId), "distribution" to "ROUND_ROBIN", "onShiftOnly" to true, "minutesPerTask" to 90)
        task(admin, queue, "Nadie de turno")
        assertEquals(listOf("Nadie de turno"), titles(admin, "unassigned=true"))

        // Dos turnos nocturnos seguidos cubren cualquier hora a la que corra la prueba.
        fun shift(member: String, from: LocalDate, to: LocalDate, starts: String, ends: String) =
            admin.post("/api/v1/operations/shifts", mapOf("memberIds" to listOf(member), "from" to from, "to" to to, "startsAt" to starts, "endsAt" to ends, "skipHolidays" to false))
        ana.post("/api/v1/operations/shifts", mapOf("memberIds" to listOf(anaId), "from" to today, "to" to today, "startsAt" to "08:00", "endsAt" to "17:00")).ok(403)
        assertEquals(3, shift(anaId, today.minusDays(1), today.plusDays(1), "12:00", "00:00").ok(201).size())
        assertEquals(3, shift(anaId, today.minusDays(1), today.plusDays(1), "00:00", "12:00").ok(201).size())
        assertContains(shift(anaId, today, today, "11:00", "13:00").ok(409).text("message"), "ya tiene un turno")
        shift(luisId, today, today, "00:00", "16:00").ok(201)
        shift(luisId, today, today, "16:00", "00:00").ok(201)
        val away = admin.post("/api/v1/operations/absences", mapOf("memberId" to luisId, "firstDay" to today.minusDays(1), "lastDay" to today.plusDays(1), "kind" to "VACATION")).ok(201)
        admin.post("/api/v1/operations/absences", mapOf("memberId" to luisId, "firstDay" to today, "lastDay" to today, "kind" to "OTHER")).ok(409)

        // Con turno, el barrido reparte lo pendiente; quien está ausente no recibe nada.
        repeat(2) { task(admin, queue, "Con turno $it") }
        eventually("el reparto a quien está de turno") { tasks(admin, "queueId=$queue").takeIf { all -> all.size == 3 && all.all { it.text("assigneeId") == anaId } } }

        sql(admin, """INSERT INTO work_item (id, tenant_id, queue_id, title, priority, status, created_at, created_by)
            SELECT gen_random_uuid(), '${admin.organization}', '$queue', 'antes', 'LOW', 'OPEN', '${today.minusDays(7)}T10:30:00-05:00', 'prueba' FROM generate_series(1, 16)""")
        val hours = admin.get("/api/v1/operations/queues/$queue/coverage?from=$today&days=1").ok().toList()
        assertEquals(24, hours.size)
        assertEquals(listOf(1, 3), listOf("people", "needed").map { hours[10][it].intValue() }) // 16 en 8 semanas = 2 por hora, a 90 minutos
        assertEquals(2.0, hours[10]["expected"].asDouble())
        assertEquals(0, hours[11]["needed"].intValue())

        val mine = ana.get("/api/v1/operations/shifts?from=$today&to=$today").ok()
        assertEquals(setOf(anaId), mine["shifts"].toList().map { it.text("memberId") }.toSet())
        assertEquals(0, mine["absences"].size())
        admin.delete("/api/v1/operations/absences/${away.text("id")}").ok(204)
        assertEquals(2, admin.post("/api/v1/operations/shifts/removal", mapOf("memberIds" to listOf(luisId), "from" to today, "to" to today)).ok()["removed"].intValue())
    }

    @Test fun `completed work is evaluated once with a scorecard`() {
        val admin = workspace()
        val (ana, anaId) = worker(admin, "ana")
        val (luis, luisId) = worker(admin, "luis")
        val queue = queue(admin, "Calidad", "memberIds" to listOf(anaId, luisId))
        val card = admin.post("/api/v1/operations/scorecards", mapOf("name" to "Atención", "queueId" to queue, "criteria" to listOf(mapOf("name" to "Saludo", "weight" to 1), mapOf("name" to "Solución", "weight" to 3), mapOf("name" to "Identidad", "weight" to 1, "critical" to true)))).ok(201).text("id")
        fun done(): String {
            val id = task(admin, queue, "Gestionar", "assigneeId" to anaId).text("id")
            ana.post("/api/v1/tasks/$id/start").ok()
            ana.post("/api/v1/tasks/$id/completion", mapOf("text" to "Listo")).ok()
            return id
        }
        fun review(id: String, vararg met: Boolean?) = admin.post("/api/v1/tasks/$id/review", mapOf("scorecardId" to card, "met" to met.toList(), "comment" to "Revisado"))
        val open = task(admin, queue, "Abierta", "assigneeId" to anaId).text("id")
        review(open, true, true, true).ok(409)
        val first = done()
        review(first, true, true).ok(400)
        assertEquals(75, review(first, false, true, null).ok(201)["score"].intValue())
        review(first, true, true, true).ok(409)
        assertEquals(0, review(done(), true, true, false).ok(201)["score"].intValue()) // falló lo crítico
        assertEquals(listOf("Saludo", "Solución", "Identidad"), ana.get("/api/v1/tasks/$first/review").ok()["answers"].toList().map { it.text("criterion") })
        luis.get("/api/v1/tasks/$first/review").ok(404)
        val person = admin.get("/api/v1/tasks/summary").ok()["people"].toList().single { it.text("memberId") == anaId }
        assertEquals(listOf(2, 38), listOf("reviews", "quality").map { person[it].intValue() })
    }

    @Test fun `automatic queues share the work without passing the maximum`() {
        val admin = workspace()
        val people = List(3) { worker(admin).second }
        val queue = queue(admin, "Reparto", "memberIds" to people, "distribution" to "LEAST_LOADED", "maxOpen" to 2)
        // Se crean a la vez: el reparto no puede contar mal.
        val pool = Executors.newFixedThreadPool(4)
        pool.invokeAll(List(8) { i -> Callable { task(admin, queue, "Caso $i") } }).forEach { it.get() }
        pool.shutdown()
        val open = tasks(admin, "open=true")
        assertEquals(8, open.size)
        assertEquals(setOf(2), open.filter { !it["assigneeId"].isNull }.groupBy { it.text("assigneeId") }.map { it.value.size }.toSet())
        assertEquals(2, tasks(admin, "unassigned=true").size)
        // Al quedar libre un lugar, se llena solo.
        admin.post("/api/v1/tasks/${open.first { !it["assigneeId"].isNull }.text("id")}/cancellation", mapOf("text" to "Repetida")).ok()
        eventually("el siguiente reparto") { tasks(admin, "unassigned=true").takeIf { it.size == 1 } }
    }

    @Test fun `overdue tasks are escalated and nothing stays with who left`() {
        val admin = workspace()
        val (_, ana) = worker(admin)
        val (_, boss) = worker(admin, "jefa")
        val queue = queue(admin, "Reclamos", "memberIds" to listOf(ana), "distribution" to "ROUND_ROBIN", "slaMinutes" to 60, "escalateTo" to boss)
        val id = task(admin, queue, "Reclamo").text("id")
        fun current() = admin.get("/api/v1/tasks/$id").ok()["view"]["item"]
        assertEquals(ana, current().text("assigneeId"))
        sql(admin, "UPDATE work_item SET due_at = now() - interval '1 minute' WHERE id = '$id'")
        eventually("el escalado") { current().takeIf { it["assigneeId"].stringValue() == boss } }
        assertEquals(1, tasks(admin, "overdue=true").size)
        admin.post("/api/v1/members/$boss/suspension", mapOf("version" to member(admin, boss).version())).ok()
        eventually("que vuelva a la cola") { current().takeIf { it.text("assigneeId") == ana } }
        assertEquals(1, admin.get("/api/v1/tasks/$id").ok()["entries"].toList().count { it.text("text").startsWith("Venció") }) // se avisa una vez
    }

    @Test fun `supervision reassigns, and only within what each person can see`() {
        val admin = workspace()
        val (ana, anaId) = worker(admin)
        val bank = admin.post("/api/v1/institutions", mapOf("code" to "BCO", "name" to "Banco", "kind" to "BANK")).ok(201).text("id")
        val queue = queue(admin, "General", "memberIds" to listOf(anaId), "distribution" to "ROUND_ROBIN")
        val second = queue(admin, "Otra")
        val hidden = task(admin, queue, "Del banco", "institutionId" to bank)
        assertTrue(hidden["assigneeId"].isNull) // Ana no está autorizada en el banco
        assertEquals(emptyList(), titles(ana))
        val change = mapOf("queueId" to queue, "priority" to "URGENT", "assigneeId" to anaId, "version" to hidden.version())
        admin.put("/api/v1/tasks/${hidden.text("id")}", change).ok(400)
        admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(anaId))).ok()
        eventually("el reparto") { tasks(ana).firstOrNull { !it["assigneeId"].isNull } }
        admin.put("/api/v1/tasks/${hidden.text("id")}", change).ok(409) // cambió desde que se leyó
        val now = tasks(admin).single()
        val moved = admin.put("/api/v1/tasks/${hidden.text("id")}", mapOf("queueId" to second, "priority" to "URGENT", "assigneeId" to null, "version" to now.version())).ok()["view"]["item"]
        assertEquals(listOf(second, "URGENT", "OPEN"), listOf("queueId", "priority", "status").map { moved.text(it) })
        ana.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "Para otra", "assigneeId" to member(admin, anaId).text("id"))).ok(201)
        ana.post("/api/v1/operations/queues", mapOf("name" to "X")).ok(403)
        admin.post("/api/v1/operations/queues", mapOf("name" to "general")).ok(409)
        assertEquals(1, admin.get("/api/v1/operations/queues/$queue/versions").ok().size())
        admin.post("/api/v1/operations/holidays", mapOf("day" to "2027-01-01", "name" to "Año nuevo")).ok(201)
        admin.post("/api/v1/operations/holidays", mapOf("day" to "2027-01-01", "name" to "Otra vez")).ok(409)
        admin.delete("/api/v1/operations/holidays/2027-01-01").ok(204)
    }

    // ---- flujos ----
    @Test fun `a sale goes through decision, approval and delivery to the customer history`() {
        val admin = workspace()
        val (ana, anaId) = worker(admin)
        val (boss, _) = join(admin, role(admin, "Aprobadora", "approvals.decide", "workflows.read"), "jefa")
        val queue = queue(admin, "Entregas", "memberIds" to listOf(anaId), "distribution" to "ROUND_ROBIN")
        val flow = publish(
            admin, "Entrega de tarjetas",
            plan(
                "SaleRegistered",
                step("grande", "DECISION", "¿Monto alto?", "condition" to mapOf("match" to "ALL", "checks" to listOf(check("amount", "AT_LEAST", "1000"))), "otherwise" to "entregar"),
                step("visto", "APPROVAL", "Aprobar {product} por {amount}"),
                step("entregar", "TASK", "Entregar {product}", "queueId" to queue, "wait" to true),
                step("nota", "NOTE", "Avisar", "text" to "{product} entregada"),
                checks = listOf(check("product", "CONTAINS", "tarjeta")),
            ),
        )
        val rosa = customer(admin, "Rosa")
        sale(admin, rosa, "Crédito", "5000.00") // no cumple la condición de inicio
        sale(admin, rosa, "Tarjeta oro", "1200.50")

        val approval = eventually("la aprobación") { boss.get("/api/v1/approvals").ok().toList().firstOrNull() }
        assertEquals("Aprobar Tarjeta oro por 1200.50", approval["approval"].text("title"))
        assertEquals("Rosa", approval.text("customerName"))
        val decision = "/api/v1/approvals/${approval["approval"].text("id")}/decision"
        admin.post(decision, mapOf("approve" to true)).ok(403) // la venta la registró esta misma persona
        ana.post(decision, mapOf("approve" to true)).ok(403)
        boss.post(decision, mapOf("approve" to true, "note" to "Visto")).ok(204)
        boss.post(decision, mapOf("approve" to false, "note" to "No")).ok(409)

        val task = eventually("la tarea") { tasks(ana).firstOrNull() }
        assertEquals(listOf("Entregar Tarjeta oro", "sale", rosa), listOf("title", "subjectType", "customerId").map { task.text(it) })
        ana.post("/api/v1/tasks/${task.text("id")}/completion", mapOf("text" to "Recibida")).ok()
        val run = run(admin, flow, "COMPLETED")
        assertEquals(1, runs(admin, flow).size)
        val trail = trail(admin, run)
        assertContains(trail[1], "Monto «1200.50» es al menos «1000»: sí")
        assertTrue(trail.any { it.contains("aprobado. Visto") }, "$trail")
        val history = eventually("la nota en el historial") { admin.get("/api/v1/customers/$rosa/timeline").ok().toList().map { it.text("text") }.takeIf { h -> h.any { it.startsWith("Nota") } } }
        assertContains(history, "Nota: Tarjeta oro entregada")
        assertContains(history, "Tarea realizada: Entregar Tarjeta oro. Resultado: Recibida")
        assertFailsWith<SQLException> { sql(admin, "DELETE FROM workflow_run_entry") }
        for (action in listOf("workflow.published", "workflow_approval.approved")) assertContains(actions(admin), action)
    }

    @Test fun `rejection, silence and cancelled tasks take the other way`() {
        val admin = workspace()
        val (boss, _) = join(admin, role(admin, "Aprobadora", "approvals.decide"), "jefa")
        val queue = queue(admin, "Pagos")
        val flow = publish(
            admin, "Pago",
            plan(
                "SaleRegistered",
                step("ok", "APPROVAL", "Aprobar pago", "minutes" to 60, "next" to "pagar", "otherwise" to "avisar"),
                step("avisar", "TASK", "Avisar del rechazo", "queueId" to queue, "next" to "END"),
                step("pagar", "TASK", "Pagar", "queueId" to queue, "wait" to true, "otherwise" to "END"),
                step("cierre", "TASK", "Archivar", "queueId" to queue),
            ),
        )
        fun approval() = eventually("la aprobación") { boss.get("/api/v1/approvals").ok().toList().firstOrNull() }["approval"]
        val customer = customer(admin, "Luis")
        sale(admin, customer, "A", "1.00")
        val first = approval().text("id")
        boss.post("/api/v1/approvals/$first/decision", mapOf("approve" to false)).ok(400) // un rechazo lleva motivo
        boss.post("/api/v1/approvals/$first/decision", mapOf("approve" to false, "note" to "Sin fondos")).ok(204)
        eventually("el aviso") { titles(admin).takeIf { it == listOf("Avisar del rechazo") } }

        sale(admin, customer, "B", "1.00")
        val silent = approval()
        sql(admin, "UPDATE workflow_run SET wake_at = now() WHERE id = '${silent.text("runId")}'")
        eventually("el segundo aviso") { titles(admin).takeIf { it.count { t -> t == "Avisar del rechazo" } == 2 } }
        assertEquals(listOf("EXPIRED", "REJECTED"), boss.get("/api/v1/approvals?pending=false").ok().toList().map { it["approval"].text("status") })

        sale(admin, customer, "C", "1.00")
        boss.post("/api/v1/approvals/${approval().text("id")}/decision", mapOf("approve" to true)).ok(204)
        val pay = eventually("el pago") { tasks(admin).firstOrNull { it.text("title") == "Pagar" } }
        admin.post("/api/v1/tasks/${pay.text("id")}/cancellation", mapOf("text" to "Desistió")).ok()
        eventually("tres terminadas") { runs(admin, flow).takeIf { r -> r.count { it.text("status") == "COMPLETED" } == 3 } }
        assertTrue("Archivar" !in titles(admin))
    }

    @Test fun `what is running keeps its version and an old one can be restored`() {
        val admin = workspace()
        val queue = queue(admin, "Q")
        fun content(title: String) = plan("SaleRegistered", step("espera", "WAIT", "Esperar", "minutes" to 60), step("t", "TASK", title, "queueId" to queue))
        val draft = admin.post("/api/v1/workflows", mapOf("name" to "Seguimiento", "plan" to content("Versión uno"))).ok(201)
        val path = "/api/v1/workflows/${draft.text("id")}"
        val customer = customer(admin, "Eva")
        sale(admin, customer, "Antes de publicar", "1.00")
        admin.post("$path/activation", mapOf("active" to true, "version" to 1)).ok(409)
        admin.post("$path/publication", mapOf("note" to "Inicio", "version" to 1)).ok()
        sale(admin, customer, "X", "1.00")
        val run = run(admin, draft, "RUNNING")
        admin.put(path, mapOf("name" to "Seguimiento", "plan" to content("Versión dos"), "version" to 1)).ok(409)
        admin.put(path, mapOf("name" to "Seguimiento", "plan" to content("Versión dos"), "version" to 2)).ok()
        val second = admin.post("$path/publication", mapOf("note" to "Cambio", "version" to 3)).ok()
        assertEquals(2, second["published"].intValue())

        fun finishWait(id: String) = eventually("que venza la espera") { sql(admin, "UPDATE workflow_run SET wake_at = now() WHERE id = '$id' AND step = 'espera' AND status = 'RUNNING'").takeIf { it == 1 } }
        finishWait(run.text("id"))
        eventually("la tarea de la primera") { titles(admin).takeIf { it == listOf("Versión uno") } }

        val restored = admin.post("$path/restoration", mapOf("number" to 1, "version" to second.version())).ok()
        assertEquals(2, restored["published"].intValue()) // sigue rigiendo la dos hasta publicar
        val third = admin.post("$path/publication", mapOf("note" to "Volvemos a la uno", "version" to restored.version())).ok()
        assertEquals(listOf(3, 2, 1), admin.get("$path/versions").ok().toList().map { it["number"].intValue() })
        assertFailsWith<SQLException> { sql(admin, "UPDATE workflow_version SET note = 'x'") }

        admin.post("$path/activation", mapOf("active" to false, "version" to third.version())).ok()
        sale(admin, customer, "Apagado", "1.00")
        Thread.sleep(1000)
        assertEquals(1, runs(admin, draft).size) // ni antes de publicar ni apagado
    }

    @Test fun `a broken run waits for a person and continues where it was`() {
        val admin = workspace()
        val queue = queue(admin, "Frágil")
        val flow = publish(admin, "Roto", plan("SaleRegistered", step("a", "TASK", "Primera", "queueId" to queue), step("w", "WAIT", "Pausa", "minutes" to 60), step("b", "TASK", "Segunda", "queueId" to queue)))
        val stored = admin.get("/api/v1/operations/queues").ok().toList().single()
        sale(admin, customer(admin, "Iván"), "X", "1.00")
        eventually("la espera") { runs(admin, flow).firstOrNull { !it["step"].isNull && it.text("step") == "w" } }
        admin.put("/api/v1/operations/queues/$queue", mapOf("plan" to mapOf("name" to "Frágil", "active" to false), "version" to stored.version())).ok()
        sql(admin, "UPDATE workflow_run SET wake_at = now()")
        val failed = run(admin, flow, "FAILED")
        assertContains(failed.text("error"), "Paso «Segunda»")
        admin.put("/api/v1/operations/queues/$queue", mapOf("plan" to mapOf("name" to "Frágil"), "version" to stored.version() + 1)).ok()
        admin.post("/api/v1/workflow-runs/${failed.text("id")}/retry").ok()
        run(admin, flow, "COMPLETED")
        assertEquals(listOf("Primera", "Segunda"), titles(admin).sorted()) // lo ya hecho no se repite
    }

    @Test fun `stopping a run withdraws what it had asked for`() {
        val admin = workspace()
        val queue = queue(admin, "Q")
        val flow = publish(admin, "Manual", plan("Manual", step("t", "TASK", "Revisar a {customer}: {reason}", "queueId" to queue, "wait" to true)))
        val (ana, _) = worker(admin)
        val customer = customer(admin, "Sara")
        assertEquals(listOf(flow.text("id")), ana.get("/api/v1/workflows/startable?customerId=$customer").ok().toList().map { it.text("id") })
        val id = ana.post("/api/v1/workflows/${flow.text("id")}/runs", mapOf("customerId" to customer, "reason" to "Lo pidió")).ok(201).text("runId")
        eventually("la tarea") { titles(admin, "open=true").takeIf { it == listOf("Revisar a Sara: Lo pidió") } }
        ana.post("/api/v1/workflow-runs/$id/cancellation", mapOf("reason" to "x")).ok(403)
        admin.post("/api/v1/workflow-runs/$id/cancellation", mapOf("reason" to "Error")).ok()
        assertEquals(emptyList(), titles(admin, "open=true"))
        admin.post("/api/v1/workflow-runs/$id/cancellation", mapOf("reason" to "Error")).ok(409)
        admin.post("/api/v1/workflow-runs/$id/retry").ok(409)
    }

    @Test fun `flows that start each other are cut and overdue tasks can be escalated by rule`() {
        val admin = workspace()
        val queue = queue(admin, "Q", "slaMinutes" to 60)
        val urgent = queue(admin, "Urgentes")
        val loop = publish(admin, "Bucle", plan("WorkItemCreated", step("t", "TASK", "Otra más", "queueId" to queue), checks = listOf(check("queue", "EQUALS", "Q"))))
        val rule = publish(admin, "Escalar", plan("WorkItemOverdue", step("e", "ESCALATE", "Plazo vencido", "queueId" to urgent, "priority" to "URGENT"), checks = listOf(check("title", "EQUALS", "Origen"))))
        val id = task(admin, queue, "Origen").text("id")
        assertContains(run(admin, loop, "FAILED").text("error"), "encadenados")
        assertEquals(7, runs(admin, loop).size)
        sql(admin, "UPDATE work_item SET due_at = now() WHERE id = '$id'")
        run(admin, rule, "COMPLETED")
        val item = admin.get("/api/v1/tasks/$id").ok()["view"]["item"]
        assertEquals(listOf(urgent, "URGENT"), listOf(item.text("queueId"), item.text("priority")))
    }

    @Test fun `publishing may need a second person, and reach and permissions are respected`() {
        val admin = workspace()
        val queue = queue(admin, "Q")
        val content = plan("LeadCreated", step("t", "TASK", "Llamar", "queueId" to queue), checks = listOf(check("source", "EQUALS", "WEB")))
        val bank = admin.post("/api/v1/institutions", mapOf("code" to "BCO", "name" to "Banco", "kind" to "BANK")).ok(201).text("id")
        val (designer, designerId) = join(admin, role(admin, "Diseño", "workflows.read", "workflows.manage"), "disena")
        designer.post("/api/v1/workflows", mapOf("name" to "Todo", "plan" to content)).ok(403) // alcanza a instituciones que no ve
        designer.post("/api/v1/workflows", mapOf("name" to "Banco", "plan" to content, "institutionId" to bank)).ok(400)
        admin.put("/api/v1/institutions/$bank/members", mapOf("memberIds" to listOf(designerId))).ok()
        val draft = designer.post("/api/v1/workflows", mapOf("name" to "Banco", "plan" to content, "institutionId" to bank)).ok(201)
        val path = "/api/v1/workflows/${draft.text("id")}/publication"
        designer.post(path, mapOf("note" to "x", "version" to 1)).ok(403)

        join(admin, role(admin, "Segunda", "configuration.approve"), "segunda")
        admin.put("/api/v1/settings/configuration.approvalRequired", mapOf("value" to true, "expectedVersion" to 0)).ok()
        val own = admin.post("/api/v1/workflows", mapOf("name" to "Propio", "plan" to content)).ok(201)
        admin.post("/api/v1/workflows/${own.text("id")}/publication", mapOf("note" to "x", "version" to 1)).ok(403)
        admin.post(path, mapOf("note" to "Revisado", "version" to 1)).ok()

        // Solo actúa sobre los leads de su institución.
        admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Propio", "phone" to "0991234567")).ok(201)
        admin.post("/api/v1/leads", mapOf("source" to "WEB", "name" to "Del banco", "phone" to "0991234567", "institutionId" to bank)).ok(201)
        assertEquals(bank, run(admin, draft, "COMPLETED").text("institutionId"))
        assertEquals(1, tasks(admin).size)

        val simulated = designer.post("/api/v1/workflows/simulation", mapOf("plan" to content, "facts" to mapOf("source" to "CALL"))).ok()
        assertEquals(false, simulated["starts"].booleanValue())
        designer.post("/api/v1/workflows/simulation", mapOf("plan" to plan("LeadCreated"))).ok(400)
        assertEquals(1, tasks(admin).size)
    }

    @Test fun `one tenant cannot reach the work of another`() {
        val (a, b) = workspace() to workspace()
        val queue = queue(a, "Q")
        val id = task(a, queue, "Privada").text("id")
        val flow = publish(a, "F", plan("Manual", step("t", "TASK", "T", "queueId" to queue)))
        b.get("/api/v1/tasks/$id").ok(404)
        b.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "x")).ok(400)
        b.post("/api/v1/workflows", mapOf("name" to "G", "plan" to plan("Manual", step("t", "TASK", "T", "queueId" to queue)))).ok(400)
        b.get("/api/v1/workflows/${flow.text("id")}/versions").ok(404)
        for (path in listOf("tasks", "operations/queues", "workflows", "workflow-runs", "approvals")) assertEquals(0, b.get("/api/v1/$path").ok().size(), path)
        for (table in listOf("work_queue", "work_item", "work_item_entry", "workflow", "workflow_version")) {
            assertEquals(0, database(b.organization) { c -> c.createStatement().executeQuery("SELECT count(*) FROM $table").use { it.next(); it.getInt(1) } }, table)
        }
    }

    @Test fun `a due date set by hand must be in the future`() {
        val admin = workspace()
        val queue = queue(admin, "Q", "slaMinutes" to 60)
        val due = Instant.parse("2030-01-01T15:00:00Z")
        assertEquals(due, Instant.parse(task(admin, queue, "Con fecha", "dueAt" to "$due").text("dueAt")))
        admin.post("/api/v1/tasks", mapOf("queueId" to queue, "title" to "Tarde", "dueAt" to "2020-01-01T00:00:00Z")).ok(400)
    }
}
