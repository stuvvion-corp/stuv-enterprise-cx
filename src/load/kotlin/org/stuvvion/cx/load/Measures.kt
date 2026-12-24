package org.stuvvion.cx.load

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.LongAdder

/** Tiempos y errores de una ventana. Fuera de ella ([open] = false) no se apunta nada: el arranque de cada escalón no cuenta. */
class Measures {
    private val open = AtomicBoolean(false)
    private val times = ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>()
    private val counts = ConcurrentHashMap<String, LongAdder>()

    fun start() { times.clear(); counts.clear(); open.set(true) }
    fun stop() { open.set(false) }

    fun time(name: String, micros: Long) { if (open.get()) times.computeIfAbsent(name) { ConcurrentLinkedQueue() } += micros }
    fun count(name: String) { if (open.get()) counts.computeIfAbsent(name) { LongAdder() }.increment() }

    fun counted(name: String): Long = counts[name]?.sum() ?: 0
    fun countedWith(prefix: String): Map<String, Long> = counts.filterKeys { it.startsWith(prefix) }.mapValues { it.value.sum() }.toSortedMap()
    fun samples(): Int = times.values.sumOf { it.size }
    fun of(name: String): Spread = Spread.of(times[name].orEmpty())
}

/** En milisegundos. */
data class Spread(val samples: Int, val p50: Double, val p95: Double, val p99: Double, val max: Double) {
    companion object {
        fun of(micros: Collection<Long>): Spread {
            val sorted = micros.sorted()
            fun at(share: Double) = if (sorted.isEmpty()) Double.NaN else sorted[(Math.ceil(share * sorted.size).toInt() - 1).coerceIn(sorted.indices)] / 1000.0
            return Spread(sorted.size, at(0.50), at(0.95), at(0.99), at(1.0))
        }
    }
}

/** Tabla en pantalla y en CSV, una fila por escalón. */
class Table(private vararg val columns: String) {
    private val rows = mutableListOf<List<String>>()

    fun add(vararg values: Any) {
        require(values.size == columns.size) { "Faltan columnas" }
        rows += values.map { if (it is Double) if (it.isNaN()) "-" else String.format(java.util.Locale.ROOT, if (it < 10) "%.2f" else "%.1f", it) else it.toString() }
        println(rows.last().zip(columns) { v, c -> "$c=$v" }.joinToString("  "))
    }

    fun markdown() = (listOf(columns.toList(), columns.map { "---" }) + rows).joinToString("\n") { it.joinToString(" | ", "| ", " |") }
    fun csv() = (listOf(columns.toList()) + rows).joinToString("\n", postfix = "\n") { it.joinToString(",") }
}
