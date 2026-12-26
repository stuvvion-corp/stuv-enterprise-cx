package org.stuvvion.cx.workflow.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

enum class Match { ALL, ANY }
enum class Op(val label: String, val numeric: Boolean = false, val needsValue: Boolean = true) {
    EQUALS("es"), NOT_EQUALS("no es"), CONTAINS("contiene"), ONE_OF("es uno de"), GREATER("es mayor que", true), AT_LEAST("es al menos", true), LESS("es menor que", true), AT_MOST("es como máximo", true),
    PRESENT("tiene valor", needsValue = false), ABSENT("no tiene valor", needsValue = false),
}

/** [value] es texto; en ONE_OF, valores separados por comas. Si falta el dato, solo ABSENT y NOT_EQUALS se cumplen. No distingue mayúsculas. */
data class Check(val fact: String, val op: Op, val value: String = "") {
    fun holds(facts: Map<String, String>): Boolean {
        val actual = facts[fact]?.takeIf { it.isNotBlank() }
        if (actual == null) return op == Op.ABSENT || op == Op.NOT_EQUALS
        return when (op) {
            Op.EQUALS -> same(actual, value)
            Op.NOT_EQUALS -> !same(actual, value)
            Op.CONTAINS -> actual.contains(value.trim(), ignoreCase = true)
            Op.ONE_OF -> value.split(',').any { same(actual, it) }
            Op.GREATER -> compare(actual) { it > 0 }
            Op.AT_LEAST -> compare(actual) { it >= 0 }
            Op.LESS -> compare(actual) { it < 0 }
            Op.AT_MOST -> compare(actual) { it <= 0 }
            Op.PRESENT -> true
            Op.ABSENT -> false
        }
    }

    /** 1200.5 y 1200.50 son lo mismo; 0012 y 12 no, porque podrían ser identificadores. */
    private fun same(a: String, b: String): Boolean {
        val (x, y) = a.trim() to b.trim()
        if (x.equals(y, ignoreCase = true)) return true
        return PLAIN_NUMBER.matches(x) && PLAIN_NUMBER.matches(y) && BigDecimal(x).compareTo(BigDecimal(y)) == 0
    }

    private fun compare(actual: String, test: (Int) -> Boolean): Boolean {
        val number = actual.toBigDecimalOrNull() ?: return false
        return test(number.compareTo(BigDecimal(value.trim())))
    }

    fun checked(trigger: Trigger): Check {
        val known = trigger.facts.find { it.key == fact } ?: throw InvalidInputException("El dato «$fact» no existe en «${trigger.label}».")
        if (!op.needsValue) return copy(value = "")
        val text = requiredText(value, "Valor de «${known.label}»", 300)
        if (op.numeric && known.type != FactType.NUMBER) throw InvalidInputException("«${known.label}» no es un número.")
        if (known.type == FactType.NUMBER && op != Op.CONTAINS) {
            val numbers = if (op == Op.ONE_OF) text.split(',') else listOf(text)
            if (numbers.any { !NUMBER.matches(it.trim()) }) throw InvalidInputException("«${known.label}» se compara con un número, por ejemplo 1200.50.")
        }
        if (known.options.isNotEmpty() && op in setOf(Op.EQUALS, Op.NOT_EQUALS, Op.ONE_OF)) {
            val wrong = text.split(',').map { it.trim() }.find { v -> known.options.none { it.equals(v, ignoreCase = true) } }
            if (wrong != null) throw InvalidInputException("«$wrong» no es un valor de «${known.label}». Valores: ${known.options.joinToString()}.")
        }
        return copy(value = text)
    }

    /** Deja escrito qué se comparó, para que cada decisión se pueda auditar. */
    fun explain(trigger: Trigger, facts: Map<String, String>): String {
        val label = trigger.facts.find { it.key == fact }?.label ?: fact
        return "$label «${facts[fact] ?: "sin dato"}» ${op.label}${if (op.needsValue) " «$value»" else ""}: ${if (holds(facts)) "sí" else "no"}"
    }

    private companion object {
        val NUMBER = Regex("-?[0-9]{1,15}(\\.[0-9]{1,6})?")
        val PLAIN_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")
    }
}

/** Sin comprobaciones se cumple siempre. */
data class Condition(val match: Match = Match.ALL, val checks: List<Check> = emptyList()) {
    fun holds(facts: Map<String, String>) = checks.isEmpty() || if (match == Match.ALL) checks.all { it.holds(facts) } else checks.any { it.holds(facts) }

    fun explain(trigger: Trigger, facts: Map<String, String>) = checks.joinToString(if (match == Match.ALL) "; " else "; o bien ") { it.explain(trigger, facts) }.ifEmpty { "sin condiciones" }

    fun checked(trigger: Trigger): Condition {
        if (checks.size > 20) throw InvalidInputException("Máximo 20 comprobaciones por condición.")
        return copy(checks = checks.map { it.checked(trigger) })
    }
}

/**
 * DECISION: sigue por un camino u otro. TASK: crea una tarea y, con [Step.wait], espera a que se cierre. APPROVAL: espera a que una persona decida.
 * MESSAGE: escribe al cliente con una plantilla. NOTIFY: avisa a personas del equipo. WEBHOOK: envía los datos a otro sistema. CASE: abre un caso.
 * WAIT: espera un tiempo. NOTE: escribe en el historial del cliente. ESCALATE: sube la prioridad o cambia de cola la tarea que inició el flujo.
 */
enum class StepKind { DECISION, TASK, APPROVAL, WAIT, NOTE, ESCALATE, MESSAGE, NOTIFY, WEBHOOK, CASE }

/** Cómo termina un paso. */
enum class Outcome { NEXT, OTHERWISE, TIMEOUT }

/**
 * [next] = a qué paso va si todo sigue su curso; null = al siguiente de la lista. [otherwise] = si la condición no se cumple, la tarea se cancela o se rechaza; null = termina.
 * [onTimeout] = si nadie decide en [minutes]; null = lo mismo que un rechazo. [approverIds] vacío = cualquiera con permiso para aprobar.
 */
data class Step(
    val key: String, val kind: StepKind, val title: String, val text: String? = null, val condition: Condition? = null, val queueId: UUID? = null, val priority: Priority? = null, val wait: Boolean = false,
    val minutes: Int? = null, val approverIds: Set<UUID> = emptySet(), val next: String? = null, val otherwise: String? = null, val onTimeout: String? = null,
    val message: MessageStep? = null, val memberIds: Set<UUID> = emptySet(), val integrationId: UUID? = null, val caseKind: String? = null,
)

/** [values] completa las variables de la plantilla; admite {datos}. */
data class MessageStep(val channelId: UUID, val templateId: UUID, val purpose: Purpose, val values: Map<String, String> = emptyMap())

/** Cuándo empieza un flujo de calendario: los días de la semana (1 = lunes) o del mes (31 = el último) elegidos, a esa hora. */
data class Schedule(val at: LocalTime, val days: Set<Int> = emptySet(), val monthDays: Set<Int> = emptySet()) {
    fun checked(): Schedule {
        if (days.isEmpty() == monthDays.isEmpty()) throw InvalidInputException("Elige días de la semana o días del mes.")
        if (days.any { it !in 1..7 } || monthDays.any { it !in 1..31 }) throw InvalidInputException("Hay un día que no existe.")
        return this
    }

    fun nextAfter(moment: Instant, zone: ZoneId): Instant {
        var day = LocalDate.ofInstant(moment, zone)
        while (true) {
            // Un mes corto celebra en su último día lo que tocaba después.
            val due = if (days.isNotEmpty()) day.dayOfWeek.value in days else day.dayOfMonth in monthDays || (day.dayOfMonth == day.lengthOfMonth() && monthDays.any { it > day.dayOfMonth })
            if (due) day.atTime(at).atZone(zone).toInstant().takeIf { it > moment }?.let { return it }
            day = day.plusDays(1)
        }
    }
}

const val END = "END"

/** Un paso solo puede llevar a otro posterior: ningún flujo da vueltas, así que todos terminan. */
data class WorkflowPlan(val trigger: String, val condition: Condition = Condition(), val steps: List<Step> = emptyList(), val schedule: Schedule? = null) {
    fun step(key: String): Step = steps.first { it.key == key }

    /** null = termina. */
    fun after(step: Step, outcome: Outcome): Step? {
        val target = when (outcome) {
            Outcome.NEXT -> step.next ?: return steps.getOrNull(steps.indexOf(step) + 1)
            Outcome.OTHERWISE -> step.otherwise
            Outcome.TIMEOUT -> step.onTimeout ?: step.otherwise
        }
        return if (target == null || target == END) null else step(target)
    }

    fun trigger(): Trigger = Triggers.of(trigger) ?: throw InvalidInputException("No existe ese inicio de flujo.")

    /** Todo lo que se puede comprobar sin consultar la base. */
    fun checked(): WorkflowPlan {
        val trigger = trigger()
        if (steps.size !in 1..50) throw InvalidInputException("Un flujo tiene entre 1 y 50 pasos.")
        if (steps.any { !KEY.matches(it.key) || it.key == END }) throw InvalidInputException("La clave de cada paso admite de 1 a 40 letras, números o guion bajo.")
        if (steps.map { it.key }.toSet().size != steps.size) throw InvalidInputException("Hay dos pasos con la misma clave.")
        val timed = if (this.trigger != Triggers.SCHEDULE) null else (schedule ?: throw InvalidInputException("Indica cuándo empieza el flujo.")).checked()
        val plan = copy(condition = condition.checked(trigger), steps = steps.map { it.checked(trigger) }, schedule = timed)
        plan.checkPaths()
        return plan
    }

    private fun Step.checked(trigger: Trigger): Step {
        val name = requiredText(title, "Título del paso", 160)
        fun fail(message: String): Nothing = throw InvalidInputException("Paso «$name»: $message")
        (listOf(name, text.orEmpty()) + message?.values?.values.orEmpty()).flatMap(::placeholders).find { p -> trigger.facts.none { it.key == p } }?.let { fail("«{$it}» no es un dato de «${trigger.label}».") }
        if ((text?.length ?: 0) > 2000) fail("el texto admite hasta 2000 caracteres.")
        if (minutes != null && minutes !in 1..525_600) fail("la espera va de 1 minuto a 365 días.")
        val base = Step(key, kind, name, next = next)
        return when (kind) {
            StepKind.DECISION -> base.copy(condition = condition?.takeIf { it.checks.isNotEmpty() }?.checked(trigger) ?: fail("falta la condición."), otherwise = otherwise)
            StepKind.TASK -> base.copy(text = text?.takeIf { it.isNotBlank() }, queueId = queueId ?: fail("elige la cola de trabajo."), priority = priority ?: Priority.NORMAL, wait = wait, otherwise = otherwise.takeIf { wait })
            StepKind.APPROVAL -> base.copy(text = text?.takeIf { it.isNotBlank() }, minutes = minutes, approverIds = approverIds, otherwise = otherwise, onTimeout = onTimeout.takeIf { minutes != null })
            StepKind.WAIT -> base.copy(minutes = minutes ?: fail("indica cuánto esperar."))
            StepKind.NOTE -> base.copy(text = text?.takeIf { it.isNotBlank() } ?: fail("escribe la nota."))
            StepKind.ESCALATE -> {
                if (trigger.entityType != Triggers.TASK) fail("solo se puede escalar en flujos que empiezan por una tarea.")
                if (priority == null && queueId == null) fail("elige una prioridad o una cola.")
                base.copy(queueId = queueId, priority = priority)
            }
            StepKind.MESSAGE -> {
                if (trigger.type == Triggers.SCHEDULE) fail("un flujo de calendario no trata de un cliente. Usa un envío masivo.")
                val written = message ?: fail("elige el canal y la plantilla.")
                if (written.values.size > 20 || written.values.values.any { it.length > 500 }) fail("cada dato de la plantilla admite hasta 500 caracteres.")
                base.copy(message = written, otherwise = otherwise)
            }
            StepKind.NOTIFY -> base.copy(text = text?.takeIf { it.isNotBlank() } ?: fail("escribe el aviso."), memberIds = memberIds.ifEmpty { fail("elige a quién avisar.") })
            StepKind.WEBHOOK -> base.copy(text = text?.takeIf { it.isNotBlank() }, integrationId = integrationId ?: fail("elige la integración."))
            StepKind.CASE -> {
                if (trigger.type == Triggers.SCHEDULE) fail("un flujo de calendario no trata de un cliente.")
                if (trigger.entityType == "service_case") fail("este flujo ya empieza por un caso.")
                base.copy(text = text?.takeIf { it.isNotBlank() }, queueId = queueId, priority = priority ?: Priority.NORMAL, caseKind = caseKind?.takeIf { it in CASE_KINDS } ?: fail("elige el tipo de caso."))
            }
        }
    }

    private fun checkPaths() {
        steps.forEachIndexed { i, step ->
            for (target in listOfNotNull(step.next, step.otherwise, step.onTimeout) - END) {
                val index = steps.indexOfFirst { it.key == target }
                if (index < 0) throw InvalidInputException("Paso «${step.title}»: lleva a un paso que no existe.")
                if (index <= i) throw InvalidInputException("Paso «${step.title}»: solo puede llevar a un paso posterior.")
            }
        }
        val reached = reachable(steps.first())
        steps.find { it !in reached }?.let { throw InvalidInputException("Al paso «${it.title}» no se llega por ningún camino.") }
        for (step in steps.filter { it.kind == StepKind.APPROVAL }) {
            val approved = after(step, Outcome.NEXT) ?: continue
            for ((outcome, text) in listOf(Outcome.OTHERWISE to "se rechaza", Outcome.TIMEOUT to "nadie decide")) {
                val other = after(step, outcome) ?: continue
                if (approved in reachable(other)) throw InvalidInputException("Paso «${step.title}»: si $text, el flujo llegaría igual a «${approved.title}», que necesita aprobación.")
            }
        }
    }

    private fun reachable(from: Step): Set<Step> {
        val seen = mutableSetOf<Step>()
        fun visit(step: Step) { if (seen.add(step)) Outcome.entries.filter { step.can(it) }.forEach { o -> after(step, o)?.let(::visit) } }
        visit(from)
        return seen
    }

    private companion object {
        val KEY = Regex("[A-Za-z0-9_]{1,40}")
        val CASE_KINDS = setOf("CLAIM", "REQUEST", "QUESTION", "OTHER")
    }
}

/** Finales posibles de cada paso. */
fun Step.can(outcome: Outcome) = when (outcome) {
    Outcome.NEXT -> true
    Outcome.OTHERWISE -> kind == StepKind.DECISION || kind == StepKind.APPROVAL || (kind == StepKind.TASK && wait) || (kind == StepKind.MESSAGE && otherwise != null)
    Outcome.TIMEOUT -> kind == StepKind.APPROVAL && minutes != null
}

private val PLACEHOLDER = Regex("\\{([A-Za-z]+)\\}")
fun placeholders(text: String): List<String> = PLACEHOLDER.findAll(text).map { it.groupValues[1] }.toList()

/** Sustituye {dato} por su valor en el evento. */
fun render(text: String, facts: Map<String, String>, max: Int): String {
    val result = PLACEHOLDER.replace(text) { m -> facts[m.groupValues[1]]?.takeIf { it.isNotBlank() } ?: "sin dato" }
    return if (result.length <= max) result else result.take(max - 1) + "…"
}

/** Recorrido de una simulación. */
data class SimulatedStep(val key: String, val kind: StepKind, val title: String, val text: String?, val outcome: Outcome)
data class Simulation(val starts: Boolean, val explanation: String, val steps: List<SimulatedStep>)

/** Recorre el flujo sin hacer nada. [outcomes] dice cómo terminarían tareas y aprobaciones; sin indicarlo, siguen su curso. */
fun WorkflowPlan.simulate(facts: Map<String, String>, outcomes: Map<String, Outcome>): Simulation {
    val trigger = trigger()
    val explanation = condition.explain(trigger, facts)
    if (!condition.holds(facts)) return Simulation(false, explanation, emptyList())
    val path = mutableListOf<SimulatedStep>()
    var step: Step? = steps.first()
    while (step != null) {
        val outcome = if (step.kind == StepKind.DECISION) if (step.condition!!.holds(facts)) Outcome.NEXT else Outcome.OTHERWISE else outcomes[step.key]?.takeIf(step::can) ?: Outcome.NEXT
        path += SimulatedStep(step.key, step.kind, render(step.title, facts, 160), step.condition?.explain(trigger, facts) ?: step.text?.let { render(it, facts, 2000) }, outcome)
        step = after(step, outcome)
    }
    return Simulation(true, explanation, path)
}
