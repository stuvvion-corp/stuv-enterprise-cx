package org.stuvvion.cx.contactcenter.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

enum class ConfigKind { QUEUE, FORM, DISPOSITION, PAUSE, CAMPAIGN }

/** Lo que una persona configura: [plan] es el contenido completo de la versión vigente. */
data class Configured<P>(val id: UUID, val plan: P, val version: Long)

/** Una versión anterior o vigente. Para restaurarla se guarda su [plan] de nuevo, con las mismas validaciones. */
data class ConfigVersion(val version: Long, val plan: Any, val createdBy: String, val createdAt: Instant)

/** [slaSeconds] y [slaTarget]: qué porcentaje de las llamadas entrantes debe atenderse antes de cuántos segundos. */
data class QueuePlan(val name: String, val slaSeconds: Int = 20, val slaTarget: Int = 80, val skills: Set<String> = emptySet(), val agentIds: Set<UUID> = emptySet(), val active: Boolean = true) {
    fun checked(): QueuePlan {
        within(slaSeconds, 5..3600, "Los segundos del nivel de servicio van de 5 a 3600.")
        within(slaTarget, 1..100, "El objetivo de nivel de servicio va de 1 a 100 %.")
        return copy(name = requiredText(name, "Nombre", 80), skills = normalizedSkills(skills))
    }
}

/** Sin distinguir mayúsculas: «Inglés» e «inglés» son la misma habilidad. */
fun normalizedSkills(skills: Set<String>): Set<String> {
    if (skills.size > 20) throw InvalidInputException("Máximo 20 habilidades.")
    return skills.map { requiredText(it, "Habilidad", 40).lowercase() }.toSortedSet()
}

data class PausePlan(val name: String, val maxMinutes: Int? = null, val active: Boolean = true) {
    fun checked(): PausePlan {
        maxMinutes?.let { within(it, 1..1440, "La duración máxima va de 1 a 1440 minutos.") }
        return copy(name = requiredText(name, "Nombre", 60))
    }
}

enum class FieldType { TEXT, NUMBER, DATE, YES_NO, CHOICE }

/** [key] identifica la respuesta aunque cambie la etiqueta. */
data class FormField(val key: String, val label: String, val type: FieldType, val required: Boolean = false, val options: List<String> = emptyList()) {
    fun checked(): FormField {
        if (!KEY.matches(key)) throw InvalidInputException("La clave de cada campo admite de 1 a 40 letras minúsculas, números o guion bajo.")
        val choices = if (type == FieldType.CHOICE) options.map { requiredText(it, "Opción", 100) }.distinct() else emptyList()
        if (type == FieldType.CHOICE && choices.size !in 2..50) throw InvalidInputException("«$label» necesita entre 2 y 50 opciones distintas.")
        return copy(label = requiredText(label, "Etiqueta", 120), options = choices)
    }

    /** null = sin respuesta. */
    fun answer(raw: String?): String? {
        val value = optionalText(raw, label, 1000)
        if (value == null) {
            if (required) throw InvalidInputException("Falta responder «$label».")
            return null
        }
        val valid = when (type) {
            FieldType.TEXT -> true
            FieldType.NUMBER -> NUMBER.matches(value)
            FieldType.DATE -> runCatching { LocalDate.parse(value) }.isSuccess
            FieldType.YES_NO -> value == "true" || value == "false"
            FieldType.CHOICE -> value in options
        }
        if (!valid) throw InvalidInputException("La respuesta de «$label» no es válida.")
        return if (type == FieldType.NUMBER) BigDecimal(value).toPlainString() else value
    }

    private companion object {
        val KEY = Regex("[a-z0-9_]{1,40}")
        val NUMBER = Regex("-?[0-9]{1,15}(\\.[0-9]{1,6})?")
    }
}

data class FormPlan(val name: String, val fields: List<FormField>, val active: Boolean = true) {
    fun checked(): FormPlan {
        if (fields.size !in 1..40) throw InvalidInputException("Un formulario tiene entre 1 y 40 campos.")
        if (fields.map { it.key }.toSet().size != fields.size) throw InvalidInputException("Hay dos campos con la misma clave.")
        return copy(name = requiredText(name, "Nombre", 80), fields = fields.map { it.checked() })
    }

    fun answers(raw: Map<String, String>): Map<String, String> {
        if (raw.keys.any { key -> fields.none { it.key == key } }) throw InvalidInputException("Hay respuestas que no son de este formulario. Vuelve a abrirlo.")
        return fields.mapNotNull { f -> f.answer(raw[f.key])?.let { f.key to it } }.toMap()
    }
}

/** Qué significa una tipificación para la campaña, sea cual sea su nombre. */
enum class DispositionResult { SUCCESS, CALLBACK, NOT_REACHED, REFUSED, WRONG_NUMBER, DO_NOT_CALL, OTHER }

/** [retryMinutes] solo vale para NOT_REACHED; sin él rige la espera de la campaña. [asksReason] pide a quien atiende que escriba por qué. */
data class DispositionPlan(
    val parentId: UUID? = null, val name: String, val category: String? = null, val result: DispositionResult, val retryMinutes: Int? = null, val formId: UUID? = null,
    val validFrom: LocalDate? = null, val validUntil: LocalDate? = null, val active: Boolean = true, val asksReason: Boolean = false,
) {
    fun checked(): DispositionPlan {
        if (retryMinutes != null && result != DispositionResult.NOT_REACHED) throw InvalidInputException("Solo se reintenta cuando no se pudo hablar con la persona.")
        retryMinutes?.let(::checkRetry)
        if (validFrom != null && validUntil != null && validUntil < validFrom) throw InvalidInputException("La vigencia termina antes de empezar.")
        return copy(name = requiredText(name, "Nombre", 80), category = optionalText(category, "Categoría", 60))
    }

    /** El motivo que escribió quien atiende, o null si esta tipificación no lo pide. */
    fun reason(text: String?): String? {
        val reason = optionalText(text, "Motivo", 300)
        if (asksReason && reason == null) throw InvalidInputException("Escribe el motivo de «$name».")
        if (!asksReason && reason != null) throw InvalidInputException("Esta tipificación no lleva motivo.")
        return reason
    }

    fun usableOn(day: LocalDate) = active && (validFrom == null || day >= validFrom) && (validUntil == null || day <= validUntil)
}

/** Las tipificaciones se ordenan en árbol, con hasta [MAX_LEVELS] niveles. Solo se cierra con una que no tenga otras dentro. */
const val MAX_LEVELS = 4

/** Desde la principal hasta [id]. Una que falta corta el camino. */
fun List<Configured<DispositionPlan>>.path(id: UUID?): List<Configured<DispositionPlan>> {
    val byId = associateBy { it.id }
    return generateSequence(byId[id]) { byId[it.plan.parentId] }.take(MAX_LEVELS + 1).toList().asReversed()
}

/** Las de [roots] y todo lo que tienen dentro, si están vigentes ese día. Lo que cuelga de una que no está vigente tampoco se ofrece. */
fun List<Configured<DispositionPlan>>.usableUnder(roots: Set<UUID>, day: LocalDate): List<Configured<DispositionPlan>> {
    val usable = filter { it.plan.usableOn(day) }
    return usable.filter { d -> usable.path(d.id).first().let { it.plan.parentId == null && it.id in roots } }
}

enum class Direction { INBOUND, OUTBOUND }

/**
 * PREVIEW: la persona ve el contacto antes de llamar y puede dejarlo pasar. PROGRESSIVE: el contacto llega con la llamada ya en curso.
 * POWER y PREDICTIVE marcan solas y entregan la llamada ya contestada: necesitan la telefonía propia y a quien atiende con su teléfono conectado.
 */
enum class DialStrategy(val needsTelephony: Boolean) { PREVIEW(false), PROGRESSIVE(false), POWER(true), PREDICTIVE(true) }

enum class CampaignStatus {
    DRAFT, ACTIVE, PAUSED, FINISHED;

    fun canBecome(next: CampaignStatus) = when (this) {
        DRAFT -> next == ACTIVE
        ACTIVE -> next == PAUSED || next == FINISHED
        PAUSED -> next == ACTIVE || next == FINISHED
        FINISHED -> false
    }
}

/**
 * [days] van de 1 (lunes) a 7. El horario usa la zona horaria del espacio. [dispositionIds] son tipificaciones principales; incluyen sus subtipificaciones.
 * [linesPerAgent] = llamadas simultáneas por persona libre: fijas en POWER, como máximo en PREDICTIVE. [maxAbandonPercent] frena la predictiva. [recorded] graba las llamadas que pasan por la central.
 * [goalTotal] y [goalDaily] = contactos con éxito que se esperan en toda la campaña y cada día.
 */
data class CampaignPlan(
    val name: String, val product: String? = null, val direction: Direction, val purpose: Purpose, val queueId: UUID, val dispositionIds: Set<UUID> = emptySet(), val script: String? = null,
    val strategy: DialStrategy = DialStrategy.PREVIEW, val priority: Int = 5, val maxAttempts: Int = 5, val retryMinutes: Int = 120,
    val days: Set<Int> = setOf(1, 2, 3, 4, 5), val opensAt: LocalTime = LocalTime.of(9, 0), val closesAt: LocalTime = LocalTime.of(18, 0), val startsOn: LocalDate? = null, val endsOn: LocalDate? = null,
    val linesPerAgent: Int = 1, val maxAbandonPercent: Int = 3, val recorded: Boolean = false, val goalTotal: Int? = null, val goalDaily: Int? = null,
    /** Tope de llamadas por hora del marcador. */
    val hourlyLimit: Int? = null,
    /** Escuchar si contesta un contestador automático. */
    val detectMachines: Boolean = false,
) {
    fun checked(): CampaignPlan {
        if (purpose == Purpose.DATA_SHARING) throw InvalidInputException("Una campaña es de publicidad, de ventas o de atención.")
        checkPriority(priority)
        within(maxAttempts, 1..50, "Los intentos van de 1 a 50.")
        checkRetry(retryMinutes)
        within(linesPerAgent, 1..5, "Las líneas por persona van de 1 a 5.")
        goalTotal?.let { within(it, 1..10_000_000, "La meta de la campaña debe ser mayor que cero.") }
        hourlyLimit?.let { within(it, 1..100_000, "El tope por hora va de 1 a 100000 llamadas.") }
        goalDaily?.let { within(it, 1..1_000_000, "La meta diaria debe ser mayor que cero.") }
        if (goalTotal != null && goalDaily != null && goalDaily > goalTotal) throw InvalidInputException("La meta diaria no puede superar la de toda la campaña.")
        within(maxAbandonPercent, 1..20, "El abandono máximo va de 1 a 20 %.")
        if (days.isEmpty() || days.any { it !in 1..7 }) throw InvalidInputException("Elige al menos un día de atención.")
        if (closesAt <= opensAt) throw InvalidInputException("La hora de cierre debe ser posterior a la de apertura.")
        if (startsOn != null && endsOn != null && endsOn < startsOn) throw InvalidInputException("La fecha de fin es anterior a la de inicio.")
        val text = script?.trim()?.takeIf { it.isNotEmpty() }
        if (text != null && text.length > 8000) throw InvalidInputException("El guion admite hasta 8000 caracteres.")
        return copy(name = requiredText(name, "Nombre"), product = optionalText(product, "Producto"), script = text, days = days.toSortedSet())
    }

    fun opensOn(local: LocalDateTime) = local.dayOfWeek.value in days && local.toLocalTime() >= opensAt && local.toLocalTime() < closesAt &&
        (startsOn == null || local.toLocalDate() >= startsOn) && (endsOn == null || local.toLocalDate() <= endsOn)
}

data class Campaign(val id: UUID, val institutionId: UUID?, val code: String, val status: CampaignStatus, val plan: CampaignPlan, val version: Long)

/** Para ofrecer algo hace falta un consentimiento vigente; para atender un servicio basta con que la persona no lo haya retirado. */
fun mayCall(purpose: Purpose, consent: Boolean?) = if (purpose == Purpose.SERVICE) consent != false else consent == true

fun checkPriority(priority: Int) = within(priority, 1..10, "La prioridad va de 1 a 10.")
private fun checkRetry(minutes: Int) = within(minutes, 1..43200, "La espera entre intentos va de 1 minuto a 30 días.")
private fun within(value: Int, range: IntRange, message: String) { if (value !in range) throw InvalidInputException(message) }
