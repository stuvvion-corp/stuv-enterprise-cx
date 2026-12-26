package org.stuvvion.cx.reports.domain

import java.time.LocalDate
import org.stuvvion.cx.shared.domain.InvalidInputException

enum class FieldType { TEXT, NUMBER, DATE }

/** [options] = valores posibles, si son una lista cerrada. */
data class ReportField(val key: String, val label: String, val type: FieldType, val options: List<String> = emptyList())
enum class Calculation(val label: String) { COUNT("Cantidad"), SUM("Suma"), AVERAGE("Promedio"), MIN("Mínimo"), MAX("Máximo") }
enum class Compare(val needsValue: Boolean = true) { EQUALS, NOT_EQUALS, CONTAINS, AT_LEAST, AT_MOST, PRESENT(false), ABSENT(false) }
enum class DateGroup { DAY, WEEK, MONTH, YEAR }

data class ReportFilter(val field: String, val compare: Compare, val value: String = "")
/** Con COUNT, [field] sobra. */
data class Measure(val calculation: Calculation, val field: String? = null)
/** [dates] solo vale para una fecha. */
data class Group(val field: String, val dates: DateGroup? = null)

/**
 * Con [groups] o [measures] es un resumen; sin ellos, una lista con [columns]. El periodo va sobre [dateField]: de [from] a [to], o los últimos [lastDays] días.
 * [descending] ordena por la columna número [sortBy] del resultado.
 */
data class ReportPlan(
    val dataset: String, val columns: List<String> = emptyList(), val groups: List<Group> = emptyList(), val measures: List<Measure> = emptyList(), val filters: List<ReportFilter> = emptyList(),
    val dateField: String? = null, val from: LocalDate? = null, val to: LocalDate? = null, val lastDays: Int? = null, val sortBy: Int? = null, val descending: Boolean = false,
) {
    val summary get() = groups.isNotEmpty() || measures.isNotEmpty()

    fun checked(fields: List<ReportField>): ReportPlan {
        val byKey = fields.associateBy { it.key }
        fun field(key: String) = byKey[key] ?: throw InvalidInputException("No existe el campo «${key.take(60)}».")
        if (summary && columns.isNotEmpty()) throw InvalidInputException("Un resumen usa grupos y cálculos, no columnas.")
        if (!summary && columns.size !in 1..20) throw InvalidInputException("Elige de 1 a 20 columnas.")
        if (groups.size > 4 || measures.size > 6 || filters.size > 15) throw InvalidInputException("Hay demasiados grupos, cálculos o filtros.")
        columns.forEach(::field)
        groups.forEach { if ((field(it.field).type == FieldType.DATE) != (it.dates != null)) throw InvalidInputException("«${field(it.field).label}»: solo las fechas se agrupan por día, semana, mes o año.") }
        measures.forEach { m ->
            if (m.calculation == Calculation.COUNT) return@forEach
            if (field(m.field ?: throw InvalidInputException("Elige el campo de «${m.calculation.label}».")).type != FieldType.NUMBER) throw InvalidInputException("«${m.calculation.label}» necesita un número.")
        }
        filters.forEach { f ->
            val known = field(f.field)
            if (!f.compare.needsValue) return@forEach
            if (f.value.isBlank() || f.value.length > 200) throw InvalidInputException("Escribe el valor de «${known.label}».")
            if (f.compare == Compare.CONTAINS && known.type != FieldType.TEXT) throw InvalidInputException("«${known.label}» no es un texto.")
            if (known.type == FieldType.NUMBER && f.value.trim().toBigDecimalOrNull() == null) throw InvalidInputException("«${known.label}» se compara con un número.")
            if (known.type == FieldType.DATE && runCatching { LocalDate.parse(f.value.trim()) }.isFailure) throw InvalidInputException("«${known.label}» se compara con una fecha, por ejemplo 2026-12-31.")
        }
        val timed = from != null || to != null || lastDays != null
        if (timed && (dateField == null || field(dateField).type != FieldType.DATE)) throw InvalidInputException("Elige la fecha del periodo.")
        if (lastDays != null && (lastDays !in 1..3660 || from != null || to != null)) throw InvalidInputException("El periodo es de 1 a 3660 días, o entre dos fechas.")
        if (from != null && to != null && to < from) throw InvalidInputException("El periodo termina antes de empezar.")
        val width = if (summary) groups.size + maxOf(1, measures.size) else columns.size
        if (sortBy != null && sortBy !in 1..width) throw InvalidInputException("No existe la columna por la que ordenar.")
        return if (summary && measures.isEmpty()) copy(measures = listOf(Measure(Calculation.COUNT))) else this
    }

    fun headers(fields: List<ReportField>): List<ReportField> {
        val byKey = fields.associateBy { it.key }
        if (!summary) return columns.map(byKey::getValue)
        return groups.map { byKey.getValue(it.field) } + measures.map { m -> ReportField(m.field ?: "count", if (m.field == null || m.calculation == Calculation.COUNT) Calculation.COUNT.label else "${m.calculation.label} de ${byKey.getValue(m.field).label.lowercase()}", FieldType.NUMBER) }
    }
}
