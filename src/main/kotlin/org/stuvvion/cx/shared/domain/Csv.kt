package org.stuvvion.cx.shared.domain

/** Una línea separada por punto y coma. El texto que una hoja de cálculo tomaría por fórmula se neutraliza con un apóstrofo; un número negativo no lo es. */
fun csvLine(cells: List<Any?>) = cells.joinToString(";", postfix = "\r\n") { value ->
    val text = value?.toString().orEmpty()
    "\"" + (if (value !is Number && text.isNotEmpty() && text[0] in "=+-@\t\r") "'$text" else text).replace("\"", "\"\"") + "\""
}
