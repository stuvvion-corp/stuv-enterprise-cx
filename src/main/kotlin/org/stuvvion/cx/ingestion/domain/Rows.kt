package org.stuvvion.cx.ingestion.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import org.stuvvion.cx.customer.api.documentType
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone

/** Una fila tal como venía. [number] es su línea en el archivo; [values], columna → texto, en su orden; [problems], columna → lo que el lector no pudo leer bien. */
data class RawRow(val number: Int, val values: Map<String, String?>, val problems: Map<String, String> = emptyMap())

/** [field] null = el problema es de toda la fila. El mensaje nunca repite el valor: podría ser un dato personal. */
data class Issue(val field: String?, val message: String)

data class CheckedRow(val values: Map<String, String?>, val key: String?, val issues: List<Issue>) { val valid get() = issues.isEmpty() }

/** Un encabezado vacío o repetido se conserva con un nombre distinguible, pero no se puede usar por nombre. */
fun columnNames(headers: List<String?>): List<String> {
    val seen = HashMap<String, Int>()
    return headers.mapIndexed { i, raw ->
        val name = raw?.trim().orEmpty()
        if (name.isEmpty()) return@mapIndexed "(columna ${i + 1})"
        val times = seen.merge(normalizedHeader(name), 1, Int::plus)!!
        if (times == 1) name else "$name ($times)"
    }
}

/** Valida filas con una versión concreta de la plantilla. No consulta nada: la misma fila da siempre el mismo resultado. */
class RowValidator(private val plan: TemplatePlan) {
    private val dates: Map<String, DateTimeFormatter> = plan.columns.mapNotNull { c -> c.dateFormat?.let { it to dateFormatter(it)!! } }.toMap()
    private val names = HashMap<String, String>()

    /** Lo que impide leer el archivo con esta plantilla, a partir de sus encabezados. */
    fun headerProblems(headers: List<String?>): List<String> {
        val present = headers.filterNotNull().map(::normalizedHeader).filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        return plan.columns.mapNotNull { c ->
            val wanted = c.header?.let(::normalizedHeader)
            when {
                wanted != null && (present[wanted] ?: 0) > 1 -> "El encabezado «${c.header}» está repetido."
                wanted != null && wanted !in present && (c.required || c.key) && c.defaultValue == null -> "Falta la columna obligatoria «${c.header}»."
                c.position != null && c.position > headers.size && (c.required || c.key) && c.defaultValue == null -> "Falta la columna obligatoria número ${c.position}."
                else -> null
            }
        }
    }

    /** Columnas del archivo que la plantilla no usa, y las opcionales que no llegaron. */
    fun headerNotices(headers: List<String?>): List<String> {
        val known = plan.columns.mapNotNull { it.header?.let(::normalizedHeader) }.toSet()
        val used = plan.columns.mapNotNull { it.position }.toSet()
        val extra = columnNames(headers).filterIndexed { i, n -> i + 1 !in used && normalizedHeader(n) !in known }
        val present = headers.filterNotNull().map(::normalizedHeader).toSet()
        val missing = plan.columns.filter { it.header != null && normalizedHeader(it.header) !in present }.map { it.header!! }
        return listOfNotNull(
            extra.takeIf { it.isNotEmpty() }?.let { "Columnas que la plantilla no usa: ${it.take(20).joinToString()}." },
            missing.takeIf { it.isNotEmpty() }?.let { "Columnas opcionales que no llegaron: ${it.take(20).joinToString()}." },
        )
    }

    /** Lo que venía en el archivo para cada campo de la plantilla. */
    fun originals(raw: Map<String, String?>): Map<String, String?> = sources(raw).mapValues { (_, column) -> column?.let(raw::get) }

    /** Campo → columna del archivo de la que sale, o null si no llegó. */
    private fun sources(raw: Map<String, String?>): Map<String, String?> {
        val byHeader = HashMap<String, String>(raw.size * 2)
        raw.keys.forEach { name -> byHeader.putIfAbsent(names.getOrPut(name) { normalizedHeader(name) }, name) }
        val ordered = if (plan.columns.any { it.position != null }) raw.keys.toList() else emptyList()
        return plan.columns.associate { c ->
            c.field to when {
                c.start != null -> c.field
                c.position != null -> ordered.getOrNull(c.position - 1)
                else -> byHeader[names.getOrPut(c.header!!) { normalizedHeader(c.header) }]
            }
        }
    }

    /** Columnas del archivo que no alimentan ningún campo. */
    fun extras(raw: Map<String, String?>): Map<String, String?> {
        if (plan.format == FileFormat.FIXED_WIDTH) return emptyMap()
        val known = plan.columns.mapNotNull { it.header?.let(::normalizedHeader) }.toSet()
        val used = plan.columns.mapNotNull { it.position }.toSet()
        return raw.entries.filterIndexed { i, e -> i + 1 !in used && normalizedHeader(e.key) !in known }.associate { it.toPair() }
    }

    /** [fixes] son los valores que una persona corrigió, por campo. [known] son problemas de lectura ya detectados. */
    fun check(row: RawRow, fixes: Map<String, String?> = emptyMap(), known: List<Issue> = emptyList()): CheckedRow {
        val sources = sources(row.values)
        val originals = sources.mapValues { (_, column) -> column?.let(row.values::get) }
        val issues = known.toMutableList()
        sources.forEach { (field, column) -> if (field !in fixes) row.problems[column]?.let { issues += Issue(field, it) } }
        val values = LinkedHashMap<String, String?>()
        for (c in plan.columns) {
            val text = if (c.field in fixes) fixes[c.field] else originals[c.field]
            if (issues.any { it.field == c.field }) values[c.field] = null
            else try { values[c.field] = value(c, text) } catch (e: InvalidInputException) { values[c.field] = null; issues += Issue(c.field, e.message!!) }
        }
        if (plan.target == ImportTarget.CUSTOMERS && issues.isEmpty() && listOf(TemplatePlan.DOCUMENT, TemplatePlan.EMAIL, TemplatePlan.PHONE).all { values[it] == null }) issues += Issue(null, "Falta un documento, un correo o un teléfono.")
        val keys = plan.columns.filter { it.key }
        val key = keys.mapNotNull { values[it.field] }.takeIf { keys.isNotEmpty() && it.size == keys.size }?.joinToString(" · ")
        if (keys.isNotEmpty() && key == null && issues.none { i -> keys.any { it.field == i.field } }) issues += Issue(keys.first { values[it.field] == null }.field, "Este dato identifica el registro y no puede faltar.")
        return CheckedRow(values, key, issues)
    }

    private fun value(c: ColumnPlan, original: String?): String? {
        fun fail(message: String): Nothing = throw InvalidInputException(message)
        var text = original?.trim(::blank).orEmpty()
        for (t in c.transforms) text = when (t) {
            Transform.UPPERCASE -> text.uppercase()
            Transform.LOWERCASE -> text.lowercase()
            Transform.REMOVE_SPACES -> text.filterNot(::blank)
            Transform.ONLY_DIGITS -> text.filter { it in '0'..'9' }
            Transform.REMOVE_ACCENTS -> withoutAccents(text)
        }
        if (text.isEmpty()) text = c.defaultValue ?: if (c.required) fail("Es obligatorio y está vacío.") else return null
        if (c.padTo != null) text = text.padStart(c.padTo, '0')
        if (text.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) fail("Tiene caracteres que no se pueden leer.")
        val value = when (c.type) {
            ValueType.TEXT -> text
            ValueType.INTEGER -> number(text)?.takeIf { it.stripTrailingZeros().scale() <= 0 }?.toBigInteger()?.toString() ?: fail("No es un número entero.")
            ValueType.DECIMAL -> number(text)?.toPlainString() ?: fail("No es un número con el formato de la plantilla.")
            ValueType.DATE -> (parse(text, dates.getValue(c.dateFormat!!)) ?: if (plan.format.spreadsheet) parse(text.replace(CLOCK, ""), DateTimeFormatter.ISO_LOCAL_DATE) else null)?.toString() ?: fail("No es una fecha válida con el formato ${c.dateFormat}.")
            ValueType.YES_NO -> when (withoutAccents(text).lowercase()) { in YES -> "true"; in NO -> "false"; else -> fail("Debe ser sí o no.") }
            ValueType.EMAIL -> normalizedEmail(text)
            ValueType.PHONE -> normalizedPhone(text)
            ValueType.CEDULA, ValueType.RUC, ValueType.DOCUMENT -> text.uppercase().also { document ->
                val type = documentType(document)
                if (if (c.type == ValueType.DOCUMENT) type == null else type != c.type.name) fail("El número de documento no es válido.")
            }
        }
        if (c.minLength != null && value.length < c.minLength) fail("Debe tener al menos ${c.minLength} caracteres.")
        if (value.length > (c.maxLength ?: 4000)) fail("Tiene más de ${c.maxLength ?: 4000} caracteres.")
        if (c.min != null && BigDecimal(value) < c.min) fail("Es menor que ${c.min.toPlainString()}.")
        if (c.max != null && BigDecimal(value) > c.max) fail("Es mayor que ${c.max.toPlainString()}.")
        if (c.mask != null && !fits(value, c.mask)) fail("No tiene la forma ${c.mask}.")
        if (c.allowed.isNotEmpty() && c.allowed.none { it.equals(value, ignoreCase = true) }) fail("No está entre los valores permitidos.")
        return value
    }

    /** Un separador de miles mal puesto se rechaza: 1,5 leído como 15 sería peor que un error. */
    private fun number(text: String): BigDecimal? = (if (plan.decimalComma) COMMA else POINT).matchEntire(text)?.let {
        if (text.length > 60) null else BigDecimal(if (plan.decimalComma) text.replace(".", "").replace(',', '.') else text.replace(",", ""))
    }

    private fun parse(text: String, format: DateTimeFormatter) = runCatching { LocalDate.parse(text, format) }.getOrNull()

    /** 9 = un dígito, A = una letra, * = cualquier carácter; el resto, tal cual. */
    private fun fits(value: String, mask: String) = value.length == mask.length && value.indices.all { i ->
        when (mask[i]) { '9' -> value[i] in '0'..'9'; 'A' -> value[i].isLetter(); '*' -> true; else -> value[i] == mask[i] }
    }

    private companion object {
        val POINT = Regex("[+-]?([0-9]+|[0-9]{1,3}(,[0-9]{3})+)(\\.[0-9]+)?")
        val COMMA = Regex("[+-]?([0-9]+|[0-9]{1,3}(\\.[0-9]{3})+)(,[0-9]+)?")
        /** Excel guarda fecha y hora juntas. */
        val CLOCK = Regex("(?<=^[0-9]{4}-[0-9]{2}-[0-9]{2}) [0-9:]+$")
        val YES = setOf("si", "s", "1", "true", "x", "yes")
        val NO = setOf("no", "n", "0", "false")
        fun blank(c: Char) = c.isWhitespace() || c == '\u00a0' || c == '\ufeff' || c == '\u200b'
    }
}
