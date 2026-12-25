package org.stuvvion.cx.shared.domain

/** Una línea separada por punto y coma. Lo que una hoja de cálculo tomaría por fórmula se neutraliza con un apóstrofo. */
fun csvLine(cells: List<Any?>) = cells.joinToString(";", postfix = "\r\n") { value ->
    val text = value?.toString().orEmpty()
    "\"" + (if (text.isNotEmpty() && text[0] in "=+-@\t\r") "'$text" else text).replace("\"", "\"\"") + "\""
}
