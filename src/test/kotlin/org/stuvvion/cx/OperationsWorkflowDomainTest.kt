package org.stuvvion.cx

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.domain.Distribution
import org.stuvvion.cx.operations.domain.Hours
import org.stuvvion.cx.operations.domain.Load
import org.stuvvion.cx.operations.domain.QueuePlan
import org.stuvvion.cx.operations.domain.WorkCalendar
import org.stuvvion.cx.operations.domain.pick
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.workflow.domain.Check
import org.stuvvion.cx.workflow.domain.Condition
import org.stuvvion.cx.workflow.domain.Match
import org.stuvvion.cx.workflow.domain.Op
import org.stuvvion.cx.workflow.domain.Outcome
import org.stuvvion.cx.workflow.domain.Step
import org.stuvvion.cx.workflow.domain.StepKind
import org.stuvvion.cx.workflow.domain.WorkflowPlan
import org.stuvvion.cx.workflow.domain.render
import org.stuvvion.cx.workflow.domain.simulate

class OperationsWorkflowDomainTest {
    // ---- plazos ----
    private val zone = ZoneId.of("America/Guayaquil") // UTC-5
    private val office = Hours(setOf(1, 2, 3, 4, 5), LocalTime.of(9, 0), LocalTime.of(18, 0))
    private fun at(text: String) = Instant.parse("$text-05:00".let { java.time.OffsetDateTime.parse(it).toInstant().toString() })

    @Test fun `the deadline only runs while the queue is open`() {
        val calendar = WorkCalendar(office, setOf(LocalDate.of(2026, 12, 25)), zone)
        assertEquals(at("2026-12-24T12:00:00"), calendar.after(at("2026-12-24T11:00:00"), 60))
        assertEquals(at("2026-12-24T18:00:00"), calendar.after(at("2026-12-24T17:00:00"), 60))
        // Jueves 17:30 más dos horas: el viernes 25 es feriado, así que sigue el lunes.
        assertEquals(at("2026-12-28T10:30:00"), calendar.after(at("2026-12-24T17:30:00"), 120))
        assertEquals(at("2026-12-28T10:00:00"), calendar.after(at("2026-12-26T03:00:00"), 60))
        assertEquals(120, calendar.minutesBetween(at("2026-12-24T17:30:00"), at("2026-12-28T10:30:00")))
        assertEquals(0, calendar.minutesBetween(at("2026-12-24T12:00:00"), at("2026-12-24T11:00:00")))
        assertEquals(at("2026-12-27T01:00:00"), WorkCalendar(null, emptySet(), zone).after(at("2026-12-26T23:00:00"), 120))
    }

    @Test fun `waiting and resuming keeps the time that was left`() {
        val calendar = WorkCalendar(office, emptySet(), zone)
        val due = calendar.after(at("2026-12-21T16:00:00"), 240) // martes 11:00
        val left = calendar.minutesBetween(at("2026-12-21T17:00:00"), due)
        assertEquals(180, left)
        assertEquals(at("2026-12-23T12:00:00"), calendar.after(at("2026-12-23T09:00:00"), left))
    }

    // ---- reparto ----
    @Test fun `work goes to who has less or to whose turn it is, never over the maximum`() {
        val (a, b, c) = List(3) { UUID(0, it + 1L) }
        val early = Instant.EPOCH
        val loads = listOf(Load(a, 2, early), Load(b, 1, early.plusSeconds(60)), Load(c, 1, early.plusSeconds(30)))
        assertEquals(c, QueuePlan("Q", distribution = Distribution.LEAST_LOADED).pick(loads))
        assertEquals(a, QueuePlan("Q", distribution = Distribution.ROUND_ROBIN).pick(loads))
        assertEquals(c, QueuePlan("Q", distribution = Distribution.ROUND_ROBIN, maxOpen = 2).pick(loads))
        assertNull(QueuePlan("Q", distribution = Distribution.ROUND_ROBIN, maxOpen = 1).pick(loads))
        assertNull(QueuePlan("Q").pick(loads))
        assertEquals(b, QueuePlan("Q", distribution = Distribution.ROUND_ROBIN).pick(listOf(Load(a, 0, early), Load(b, 5, null)))) // quien nunca recibió va primero
    }

    // ---- reglas ----
    @Test fun `conditions are deterministic and explain themselves`() {
        val facts = mapOf("amount" to "1200.50", "product" to "Tarjeta Oro", "reference" to "0012")
        fun holds(fact: String, op: Op, value: String = "") = Check(fact, op, value).holds(facts)
        assertTrue(holds("amount", Op.EQUALS, "1200.5"))
        assertTrue(holds("amount", Op.AT_LEAST, "1200.50"))
        assertFalse(holds("amount", Op.GREATER, "1200.50"))
        assertTrue(holds("amount", Op.LESS, "10000")) // como número, no como texto
        assertTrue(holds("product", Op.EQUALS, " tarjeta oro "))
        assertTrue(holds("product", Op.ONE_OF, "Crédito, Tarjeta oro"))
        assertTrue(holds("product", Op.CONTAINS, "oro"))
        assertFalse(holds("reference", Op.EQUALS, "12")) // los ceros iniciales cuentan
        assertTrue(holds("reason", Op.ABSENT))
        assertTrue(holds("reason", Op.NOT_EQUALS, "x"))
        assertFalse(holds("reason", Op.LESS, "5"))
        val any = Condition(Match.ANY, listOf(Check("amount", Op.GREATER, "5000"), Check("product", Op.CONTAINS, "oro")))
        assertTrue(any.holds(facts))
        assertFalse(any.copy(match = Match.ALL).holds(facts))
        assertTrue(Condition().holds(emptyMap()))
        assertEquals("Venta de Tarjeta Oro (sin dato)", render("Venta de {product} ({reason})", facts, 160))
    }

    // ---- estructura de un flujo ----
    private val queue = UUID(1, 1)
    private fun plan(vararg steps: Step, trigger: String = "SaleRegistered") = WorkflowPlan(trigger, Condition(), steps.toList())
    private fun task(key: String, title: String = "Tarea $key") = Step(key, StepKind.TASK, title, queueId = queue)
    private fun approval(key: String, next: String? = null, otherwise: String? = null, minutes: Int? = null, onTimeout: String? = null) =
        Step(key, StepKind.APPROVAL, "Aprobar $key", minutes = minutes, next = next, otherwise = otherwise, onTimeout = onTimeout)
    private fun rejects(part: String, plan: WorkflowPlan) = assertContains(assertFailsWith<InvalidInputException> { plan.checked() }.message!!, part)

    @Test fun `a flow that could not work is not accepted`() {
        plan(task("a"), task("b")).checked()
        rejects("entre 1 y 50", plan())
        rejects("misma clave", plan(task("a"), task("a")))
        rejects("paso posterior", plan(task("a"), task("b").copy(next = "a")))
        rejects("no existe", plan(task("a").copy(next = "z")))
        rejects("ningún camino", plan(task("a").copy(next = "END"), task("b")))
        rejects("cola", plan(task("a").copy(queueId = null)))
        rejects("falta la condición", plan(Step("a", StepKind.DECISION, "¿?")))
        rejects("no es un dato", plan(task("a", "Venta de {producto}")))
        rejects("empiezan por una tarea", plan(Step("a", StepKind.ESCALATE, "Subir", priority = Priority.HIGH)))
        rejects("no es un número", plan(task("a")).copy(condition = Condition(checks = listOf(Check("product", Op.GREATER, "5")))))
        rejects("se compara con un número", plan(task("a")).copy(condition = Condition(checks = listOf(Check("amount", Op.GREATER, "mil")))))
        rejects("no es un valor", plan(task("a"), trigger = "LeadCreated").copy(condition = Condition(checks = listOf(Check("source", Op.EQUALS, "FAX")))))
        rejects("no existe en", plan(task("a")).copy(condition = Condition(checks = listOf(Check("score", Op.GREATER, "5")))))
        rejects("inicio de flujo", plan(task("a"), trigger = "Nada"))
    }

    @Test fun `nothing that needs approval is reached without it`() {
        plan(approval("a"), task("pagar")).checked() // rechazar termina
        plan(approval("a", next = "pagar", otherwise = "avisar"), task("avisar").copy(next = "END"), task("pagar")).checked()
        rejects("si se rechaza", plan(approval("a", otherwise = "pagar"), task("pagar")))
        rejects("si nadie decide", plan(approval("a", minutes = 60, onTimeout = "pagar"), task("pagar")))
        // Tampoco dando un rodeo: «avisar» sigue hacia «pagar».
        rejects("si nadie decide", plan(approval("a", next = "pagar", minutes = 60, onTimeout = "avisar"), task("avisar"), task("pagar")))
    }

    @Test fun `a simulation shows the path without doing anything`() {
        val flow = plan(
            Step("grande", StepKind.DECISION, "¿Es grande?", condition = Condition(checks = listOf(Check("amount", Op.AT_LEAST, "1000"))), otherwise = "entregar"),
            approval("visto", otherwise = "END"), task("entregar", "Entregar {product}"),
        ).copy(condition = Condition(checks = listOf(Check("product", Op.PRESENT)))).checked()
        fun path(facts: Map<String, String>, outcomes: Map<String, Outcome> = emptyMap()) = flow.simulate(facts, outcomes).steps.map { it.key }
        assertEquals(listOf("grande", "visto", "entregar"), path(mapOf("product" to "Oro", "amount" to "1500")))
        assertEquals(listOf("grande", "entregar"), path(mapOf("product" to "Oro", "amount" to "10")))
        assertEquals(listOf("grande", "visto"), path(mapOf("product" to "Oro", "amount" to "1500"), mapOf("visto" to Outcome.OTHERWISE)))
        assertEquals("Entregar Oro", flow.simulate(mapOf("product" to "Oro", "amount" to "10"), emptyMap()).steps.last().title)
        assertFalse(flow.simulate(mapOf("amount" to "10"), emptyMap()).starts)
    }
}
