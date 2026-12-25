package org.stuvvion.cx.intelligence.domain

import java.text.Normalizer
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

enum class SubjectKind { CALL, CHAT }
enum class Speaker { AGENT, CUSTOMER, UNKNOWN }

/** Algo que dijo una persona. Los tiempos van en milisegundos desde el comienzo. */
data class Turn(val speaker: Speaker, val text: String, val startMs: Long, val endMs: Long)

/** Lo que se sabe de una llamada o conversación ya terminada, con los datos personales ocultos. [separated] = se sabe quién dijo cada cosa. */
data class Dialogue(
    val id: UUID, val kind: SubjectKind, val subjectId: UUID, val institutionId: UUID?, val queueId: UUID?, val agentId: UUID?, val happenedAt: Instant, val separated: Boolean, val turns: List<Turn>,
    val firstReplySeconds: Long? = null,
)

// ---- ocultar ----
private val EMAIL = Regex("[\\p{L}0-9._%+-]+@[\\p{L}0-9.-]+\\.\\p{L}{2,}")
private val DIGITS = Regex("(?<![\\p{L}0-9$])\\+?[0-9](?:[ .()-]{0,2}[0-9]){6,}(?![\\p{L}0-9])")
private val DAY = Regex("[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}|[0-9]{1,2}-[0-9]{1,2}-[0-9]{4}")
private const val SPOKEN = "cero|un|uno|una|dos|tres|cuatro|cinco|seis|siete|ocho|nueve|diez|once|doce|trece|catorce|quince|veinte|treinta|cuarenta|cincuenta|sesenta|setenta|ochenta|noventa|dieci\\p{L}+|veinti\\p{L}+|cien|ciento|mil|doble|triple"
private val SPOKEN_DIGITS = Regex("\\b(?:$SPOKEN|[0-9]{1,4})(?:[ ,.-]+(?:(?:y|guion|guión) )?(?:$SPOKEN|[0-9]{1,4})){5,}\\b", RegexOption.IGNORE_CASE)

/**
 * Oculta correos y números largos (tarjetas, documentos, cuentas, teléfonos), también dichos en palabras, y los [names] conocidos.
 * No reconoce una dirección ni el nombre de un tercero: reduce lo que se expone, no lo hace anónimo.
 */
fun masked(text: String, names: List<String> = emptyList()): String {
    val hidden = DIGITS.replace(EMAIL.replace(text, "[correo]")) { if (DAY.matches(it.value)) it.value else "[número]" }.let { SPOKEN_DIGITS.replace(it, "[número]") }
    val words = names.flatMap { it.split(' ') }.filter { it.length > 2 && it.all(Char::isLetter) }.distinct()
    return if (words.isEmpty()) hidden else Regex("(?<!\\p{L})(?:${words.joinToString("|") { Regex.escape(it) }})(?!\\p{L})", RegexOption.IGNORE_CASE).replace(hidden, "[nombre]")
}

// ---- temas ----
/** Sin tildes, mayúsculas ni signos, y con un espacio a cada lado para comparar palabras enteras. */
fun comparable(text: String): String = " " + Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").replace(Regex("[^\\p{L}0-9]+"), " ").trim() + " "

/** [speaker] null = da igual quién lo diga. Basta con una de [phrases]. */
data class TopicPlan(val name: String, val speaker: Speaker? = null, val phrases: List<String>, val active: Boolean = true) {
    fun checked(): TopicPlan {
        if (speaker == Speaker.UNKNOWN) throw InvalidInputException("Elige si lo dice quien atiende, el cliente o cualquiera de los dos.")
        return copy(name = requiredText(name, "Nombre", 80), phrases = phrases(phrases))
    }
}

data class Topic(val id: UUID, val plan: TopicPlan, val version: Long)
data class TopicHit(val topicId: UUID, val hits: Int, val quote: String)

fun phrases(raw: List<String>): List<String> {
    val clean = raw.map { requiredText(it, "Frase", 120) }.distinctBy(::comparable)
    if (clean.isEmpty() || clean.size > 50) throw InvalidInputException("Escribe de 1 a 50 frases.")
    if (clean.any { comparable(it).isBlank() }) throw InvalidInputException("Cada frase necesita alguna letra o número.")
    return clean
}

/** Los turnos en que [speaker] dice alguna de [phrases]. Si no se sabe quién habla, cuentan todos. */
fun List<Turn>.saying(phrases: List<String>, speaker: Speaker?): List<Turn> {
    val wanted = phrases.map(::comparable)
    return filter { (speaker == null || it.speaker == speaker || it.speaker == Speaker.UNKNOWN) && comparable(it.text).let { said -> wanted.any { phrase -> phrase in said } } }
}

fun Dialogue.topics(topics: List<Topic>): List<TopicHit> = topics.mapNotNull { topic ->
    turns.saying(topic.plan.phrases, topic.plan.speaker).takeIf { it.isNotEmpty() }?.let { TopicHit(topic.id, it.size, it.first().quote()) }
}

fun Turn.quote(): String = if (text.length <= 200) text else text.take(199) + "…"

// ---- ritmo ----
/** Cuánto habló cada parte. [interruptions] = veces que quien atiende empezó a hablar encima del cliente. Los tres últimos datos por persona solo existen si se sabe quién habla. */
data class Talk(val seconds: Long, val silenceSeconds: Long, val longestSilence: Long, val agentSeconds: Long?, val customerSeconds: Long?, val interruptions: Int?)

fun Dialogue.talk(): Talk? {
    if (kind != SubjectKind.CALL || turns.isEmpty()) return null
    val ordered = turns.sortedBy { it.startMs }
    var end = ordered.first().startMs
    var silence = 0L
    var longest = 0L
    for (turn in ordered) {
        val gap = turn.startMs - end
        if (gap > PAUSE) { silence += gap; longest = maxOf(longest, gap) }
        end = maxOf(end, turn.endMs)
    }
    fun spoken(who: Speaker) = ordered.filter { it.speaker == who }.sumOf { it.endMs - it.startMs } / 1000
    val interruptions = ordered.filter { it.speaker == Speaker.AGENT }.count { a -> ordered.any { it.speaker == Speaker.CUSTOMER && a.startMs - it.startMs > OVERLAP && it.endMs - a.startMs > OVERLAP } }
    return Talk(
        (end - ordered.first().startMs) / 1000, silence / 1000, longest / 1000, if (separated) spoken(Speaker.AGENT) else null, if (separated) spoken(Speaker.CUSTOMER) else null, if (separated) interruptions else null,
    )
}

/** Una pausa más corta es la respiración normal de una conversación. */
private const val PAUSE = 2_000L
private const val OVERLAP = 700L

// ---- plantillas ----
private val COMMON = setOf("para", "como", "esta", "este", "esto", "pero", "porque", "cuando", "donde", "gracias", "hola", "buenos", "buenas", "dias", "tardes", "noches", "favor", "quiero", "quisiera", "tengo", "sobre", "puede", "puedo", "usted", "ustedes", "desde", "hasta", "nuestro", "nuestra")
private fun roots(text: String) = comparable(text).split(' ').filter { it.length > 3 && it !in COMMON }.map { it.take(5) }.toSet()

/** [candidates] que comparten palabras con lo que preguntó la persona, de más a menos. Una palabra que sale en casi todas pesa poco. */
fun <T> ranked(question: String, candidates: List<Pair<T, String>>): List<T> {
    val asked = roots(question)
    val texts = candidates.map { (item, text) -> item to roots(text) }
    fun weight(word: String) = 1.0 / texts.count { word in it.second }
    return texts.map { (item, words) -> item to words.filter { it in asked }.sumOf(::weight) }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
}
