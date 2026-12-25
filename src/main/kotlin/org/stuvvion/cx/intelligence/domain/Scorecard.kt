package org.stuvvion.cx.intelligence.domain

import java.util.UUID
import kotlin.math.roundToInt
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** QUESTION la responde la IA cuando alguien lo pide; las demás son reglas exactas. */
enum class CriterionKind(val calls: Boolean = true, val chats: Boolean = true) { SAID, NOT_SAID, MAX_SILENCE(chats = false), MAX_FIRST_REPLY(calls = false), QUESTION }

/** [phrases] para SAID y NOT_SAID; [seconds] para los máximos, y en SAID, dentro de cuántos segundos. [critical] = si falla, la nota es 0. */
data class Criterion(
    val key: String, val label: String, val weight: Int, val kind: CriterionKind, val phrases: List<String> = emptyList(), val seconds: Int? = null, val question: String? = null, val critical: Boolean = false,
) {
    fun checked(subject: SubjectKind): Criterion {
        if (!KEY.matches(key)) throw InvalidInputException("La clave de cada criterio admite de 1 a 40 letras minúsculas, números o guion bajo.")
        if (weight !in 1..100) throw InvalidInputException("El peso de cada criterio va de 1 a 100.")
        if (!(if (subject == SubjectKind.CALL) kind.calls else kind.chats)) throw InvalidInputException("«$label» no se puede medir en ${if (subject == SubjectKind.CALL) "llamadas" else "conversaciones escritas"}.")
        val limited = kind == CriterionKind.MAX_SILENCE || kind == CriterionKind.MAX_FIRST_REPLY
        if (limited && seconds == null) throw InvalidInputException("«$label» necesita un máximo en segundos.")
        if (seconds != null && seconds !in 1..86_400) throw InvalidInputException("Los segundos van de 1 a 86400.")
        val spoken = kind == CriterionKind.SAID || kind == CriterionKind.NOT_SAID
        return copy(
            label = requiredText(label, "Criterio", 120), phrases = if (spoken) phrases(phrases) else emptyList(), seconds = seconds.takeIf { limited || kind == CriterionKind.SAID },
            question = if (kind == CriterionKind.QUESTION) requiredText(question.orEmpty(), "Pregunta", 300) else null,
        )
    }

    private companion object { val KEY = Regex("[a-z0-9_]{1,40}") }
}

/** Qué se mira al evaluar. [queueIds] vacío = todas las colas. */
data class ScorecardPlan(val name: String, val kind: SubjectKind, val queueIds: Set<UUID> = emptySet(), val criteria: List<Criterion>, val active: Boolean = true) {
    fun checked(): ScorecardPlan {
        if (criteria.size !in 1..30) throw InvalidInputException("Escribe de 1 a 30 criterios.")
        if (criteria.map { it.key }.toSet().size != criteria.size) throw InvalidInputException("Hay una clave de criterio repetida.")
        return copy(name = requiredText(name, "Nombre", 80), criteria = criteria.map { it.checked(kind) })
    }
}

data class Scorecard(val id: UUID, val plan: ScorecardPlan, val version: Long) {
    fun fits(d: Dialogue) = plan.active && plan.kind == d.kind && (plan.queueIds.isEmpty() || d.queueId in plan.queueIds)
}

enum class Judge { RULE, AI }

/** [met] null = todavía sin evaluar, o no hubo con qué. [evidence] = la frase o el dato en que se basa. */
data class CriterionResult(val key: String, val label: String, val weight: Int, val critical: Boolean, val met: Boolean?, val evidence: String?, val judge: Judge, val question: String? = null)

fun Scorecard.evaluate(d: Dialogue): List<CriterionResult> = plan.criteria.map { c ->
    fun result(met: Boolean?, evidence: String?) = CriterionResult(c.key, c.label, c.weight, c.critical, met, evidence, if (c.kind == CriterionKind.QUESTION) Judge.AI else Judge.RULE, c.question)
    when (c.kind) {
        CriterionKind.SAID -> {
            val start = d.turns.minOfOrNull { it.startMs } ?: 0
            val turn = d.turns.saying(c.phrases, Speaker.AGENT).firstOrNull { c.seconds == null || it.startMs - start <= c.seconds * 1000L }
            result(turn != null, turn?.quote() ?: "No se dijo${c.seconds?.let { " en los primeros $it segundos" }.orEmpty()}.")
        }
        CriterionKind.NOT_SAID -> d.turns.saying(c.phrases, Speaker.AGENT).firstOrNull().let { result(it == null, it?.quote() ?: "No se dijo.") }
        CriterionKind.MAX_SILENCE -> d.talk()?.longestSilence.let { s -> result(s?.let { it <= c.seconds!! }, s?.let { "El silencio más largo duró $it s." }) }
        CriterionKind.MAX_FIRST_REPLY -> d.firstReplySeconds.let { s -> result(s?.let { it <= c.seconds!! }, s?.let { "La primera respuesta tardó $it s." }) }
        CriterionKind.QUESTION -> result(null, null)
    }
}

/** Sobre 100, solo con lo evaluado. null = no hay nada evaluado. */
fun score(results: List<CriterionResult>): Int? {
    val judged = results.filter { it.met != null }
    if (judged.isEmpty()) return null
    if (judged.any { it.critical && it.met == false }) return 0
    return (100.0 * judged.filter { it.met == true }.sumOf { it.weight } / judged.sumOf { it.weight }).roundToInt()
}
