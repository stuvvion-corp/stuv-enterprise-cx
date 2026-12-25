package org.stuvvion.cx.intelligence.domain

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class ForecastMethod(val label: String) {
    LAST_WEEK("Igual que el mismo día de la semana pasada"),
    WEEKDAY_AVERAGE("Media de ese día de la semana en las últimas 8 semanas"),
    TREND("Tendencia suavizada, ajustada por día de la semana"),
}

data class ForecastPoint(val day: LocalDate, val value: Double, val low: Double, val high: Double)

/** [errorPercent] = cuánto se equivocó este método al pronosticar semanas que ya pasaron, sobre el total real. */
data class Forecast(val method: ForecastMethod, val errorPercent: Double, val points: List<ForecastPoint>)

/** Hace falta para comparar los métodos con semanas ya ocurridas. */
const val FORECAST_MIN_DAYS = 56
private const val FOLD = 14

/**
 * Elige entre tres métodos sencillos el que menos se equivocó al «pronosticar» las últimas semanas, y con esos errores calcula el margen.
 * [history] va del día más antiguo a ayer, sin huecos. null = no hay historia suficiente.
 */
fun forecast(first: LocalDate, history: List<Double>, horizon: Int): Forecast? {
    if (history.size < FORECAST_MIN_DAYS || history.all { it == 0.0 }) return null
    val folds = (1..3).map { history.size - it * FOLD }.filter { it >= 28 }
    val best = ForecastMethod.entries.map { method ->
        val errors = folds.flatMap { cut -> predict(method, history.take(cut), FOLD).zip(history.subList(cut, cut + FOLD)) { guess, real -> guess - real } }
        method to errors
    }.minBy { (_, errors) -> errors.sumOf(::abs) }
    val real = folds.sumOf { cut -> history.subList(cut, cut + FOLD).sumOf(::abs) }
    val margin = quantile(best.second.map(::abs).sorted(), 0.8)
    val start = first.plusDays(history.size.toLong())
    val points = predict(best.first, history, horizon).mapIndexed { i, v -> ForecastPoint(start.plusDays(i.toLong()), v, (v - margin).coerceAtLeast(0.0), v + margin) }
    return Forecast(best.first, if (real == 0.0) 100.0 else 100 * best.second.sumOf(::abs) / real, points)
}

private fun predict(method: ForecastMethod, past: List<Double>, horizon: Int): List<Double> = when (method) {
    ForecastMethod.LAST_WEEK -> List(horizon) { past[past.size - 7 + it % 7] }
    ForecastMethod.WEEKDAY_AVERAGE -> List(horizon) { ahead -> (1..8).map { past.size - it * 7 + ahead % 7 }.filter { it >= 0 }.map { past[it] }.average() }
    ForecastMethod.TREND -> trend(past, horizon)
}.map { it.coerceAtLeast(0.0) }

/** Suavizado de Holt con tendencia, amortiguada hacia el futuro, sobre la serie sin el efecto del día de la semana. */
private fun trend(past: List<Double>, horizon: Int): List<Double> {
    val recent = past.takeLast(FORECAST_MIN_DAYS * 2)
    val mean = recent.average()
    if (mean == 0.0) return List(horizon) { 0.0 }
    // La posición se cuenta desde el final: 0 = mismo día de la semana que mañana.
    fun slot(i: Int) = Math.floorMod(i - recent.size, 7)
    val factors = List(7) { s -> recent.indices.filter { slot(it) == s }.map { recent[it] }.average() / mean }
    // Se parte de la tendencia de fondo: la segunda mitad frente a la primera.
    val half = recent.size / 2
    var slope = (recent.takeLast(half).average() - recent.take(half).average()) / (recent.size - half)
    var level = mean - slope * half
    for (i in recent.indices) {
        val factor = factors[slot(i)]
        val before = level
        // Un día que siempre está cerrado no dice nada, pero el tiempo pasa igual.
        level = if (factor == 0.0) level + slope else 0.2 * recent[i] / factor + 0.8 * (level + slope)
        slope = 0.05 * (level - before) + 0.95 * slope
    }
    var added = 0.0
    var damp = 1.0
    return List(horizon) { i ->
        damp *= DAMPING
        added += damp * slope
        (level + added) * factors[i % 7]
    }
}
private const val DAMPING = 0.95

/** [sorted] de menor a mayor. */
internal fun quantile(sorted: List<Double>, q: Double): Double = if (sorted.isEmpty()) 0.0 else sorted[((sorted.size - 1) * q).roundToInt()]
internal fun median(values: List<Double>): Double = values.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

// ---- personal necesario ----

/**
 * Personas atendiendo a la vez para que [target] % de las llamadas espere como mucho [withinSeconds] (Erlang C).
 * Supone llegadas independientes y que nadie cuelga: con mucho abandono, pide algo más de lo justo.
 */
fun agentsNeeded(callsPerHour: Double, handleSeconds: Double, target: Int, withinSeconds: Int): Int {
    if (callsPerHour <= 0 || handleSeconds <= 0) return 0
    val load = callsPerHour * handleSeconds / 3600
    var agents = load.toInt() + 1
    // Probabilidad de que todas las líneas estén ocupadas (Erlang B), calculada paso a paso para no desbordar.
    var blocked = 1.0
    for (n in 1..agents) blocked = load * blocked / (n + load * blocked)
    while (agents < 10_000) {
        val waits = blocked / (1 - load / agents * (1 - blocked))
        if (1 - waits * kotlin.math.exp(-(agents - load) * withinSeconds / handleSeconds) >= target / 100.0) return agents
        agents++
        blocked = load * blocked / (agents + load * blocked)
    }
    return agents
}

/** Personas en turno, contando con que [shrinkage] % del tiempo no atienden (pausas, formación, ausencias). */
fun rostered(agents: Int, shrinkage: Int): Int = ceil(agents * 100.0 / (100 - shrinkage)).toInt()
