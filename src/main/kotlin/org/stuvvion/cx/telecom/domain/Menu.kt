package org.stuvvion.cx.telecom.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** CAMPAIGN: a la cola de esa campaña. MENU: a otro menú. MESSAGE: oye un audio y se cuelga. VOICEMAIL: oye un audio y deja un mensaje. */
enum class StepKind { CAMPAIGN, MENU, MESSAGE, HANGUP, VOICEMAIL }

/** Qué se hace con quien llama. [id] = la campaña, el menú o el audio; HANGUP no lleva. */
data class Step(val kind: StepKind, val id: UUID? = null) {
    init { if ((kind == StepKind.HANGUP) != (id == null)) throw InvalidInputException("Elige a dónde lleva cada opción.") }
}

/** Reproduce [audioId] y espera una tecla. [otherwise] = si no marca nada válido en [attempts] intentos. Sin [options] es un aviso: suena entero y sigue. */
data class MenuPlan(
    val name: String, val audioId: UUID, val options: Map<String, Step> = emptyMap(), val otherwise: Step = Step(StepKind.HANGUP), val seconds: Int = 5, val attempts: Int = 3, val active: Boolean = true,
) {
    val steps get() = options.values + otherwise

    fun checked(): MenuPlan {
        if (options.keys.any { !KEY.matches(it) }) throw InvalidInputException("Cada opción es una sola tecla: del 0 al 9 o *.")
        if (seconds !in 1..20) throw InvalidInputException("La espera va de 1 a 20 segundos.")
        if (attempts !in 1..5) throw InvalidInputException("Los intentos van de 1 a 5.")
        return copy(name = requiredText(name, "Nombre", 80), options = options.toSortedMap())
    }

    private companion object { val KEY = Regex("[0-9*]") }
}

/** [day] de 1 (lunes) a 7. */
data class Opening(val day: Int, val from: LocalTime, val to: LocalTime)

/** Cuándo se atiende, en la zona horaria del espacio. Los [closedDates] no se atiende en todo el día. */
data class SchedulePlan(val name: String, val openings: List<Opening>, val closedDates: Set<LocalDate> = emptySet(), val active: Boolean = true) {
    fun checked(): SchedulePlan {
        if (openings.isEmpty() || openings.size > 50) throw InvalidInputException("Indica de 1 a 50 tramos de atención.")
        if (closedDates.size > 200) throw InvalidInputException("Máximo 200 días cerrados.")
        for (o in openings) {
            if (o.day !in 1..7) throw InvalidInputException("El día va de 1 (lunes) a 7 (domingo).")
            if (o.to <= o.from) throw InvalidInputException("Cada tramo termina después de empezar. Si pasa de medianoche, divídelo en dos.")
        }
        val sorted = openings.sortedWith(compareBy({ it.day }, { it.from }))
        if (sorted.zipWithNext().any { (a, b) -> a.day == b.day && b.from < a.to }) throw InvalidInputException("Hay tramos del mismo día que se pisan.")
        return copy(name = requiredText(name, "Nombre", 80), openings = sorted, closedDates = closedDates.toSortedSet())
    }

    /** 23:59 cuenta hasta medianoche. */
    fun isOpen(at: LocalDateTime): Boolean = at.toLocalDate() !in closedDates && openings.any { o ->
        o.day == at.dayOfWeek.value && at.toLocalTime() >= o.from && (at.toLocalTime() < o.to || o.to >= END_OF_DAY)
    }

    private companion object { val END_OF_DAY: LocalTime = LocalTime.of(23, 59) }
}

/** Un audio no cambia: para corregirlo se sube otro. */
data class Audio(val id: UUID, val name: String, val seconds: Int, val createdBy: String, val createdAt: Instant)

/** Duración de un WAV que la central sabe reproducir: PCM de 16 bits, un canal. */
fun wavSeconds(bytes: ByteArray): Int {
    fun bad(): Nothing = throw InvalidInputException("El audio debe ser un WAV de 16 bits y un solo canal, de 8 a 48 kHz.")
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(at: Int) = String(bytes, at, 4, Charsets.ISO_8859_1)
    if (bytes.size < 44 || tag(0) != "RIFF" || tag(8) != "WAVE") bad()
    var rate = 0
    var at = 12
    while (at <= bytes.size - 8) {
        val size = b.getInt(at + 4)
        if (size < 0) bad()
        if (tag(at) == "fmt ") {
            if (size < 16 || at + 24 > bytes.size || b.getShort(at + 8).toInt() != 1 || b.getShort(at + 10).toInt() != 1 || b.getShort(at + 22).toInt() != 16) bad()
            rate = b.getInt(at + 12)
            if (rate !in 8_000..48_000) bad()
        } else if (tag(at) == "data") {
            if (rate == 0 || size == 0 || size > bytes.size - at - 8) bad()
            val seconds = (size + rate * 2 - 1) / (rate * 2)
            if (seconds > 180) throw InvalidInputException("El audio dura más de 3 minutos.")
            return seconds
        }
        if (size > bytes.size - at - 8) bad()
        at += 8 + size + size % 2
    }
    bad()
}
