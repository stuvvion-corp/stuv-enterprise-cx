package org.stuvvion.cx.ingestion.adapter

import java.io.Closeable
import java.io.Reader
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader
import org.stuvvion.cx.ingestion.application.ReadOptions
import org.stuvvion.cx.ingestion.domain.ColumnPlan
import org.stuvvion.cx.ingestion.domain.RawRow
import org.stuvvion.cx.shared.domain.InvalidInputException
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.json.JsonMapper

/** Lo que había en una celda, como texto. [problem] = no se pudo leer bien. */
internal data class Cell(val text: String?, val problem: String? = null)

private const val MAX_CELL = 32_768

// ---- texto ----
/** UTF-8 si el archivo entero lo es; si no, la codificación habitual de Windows en español. */
internal fun charsetOf(file: Path): String {
    val head = Files.newInputStream(file).use { it.readNBytes(3) }
    if (head.startsWith(byteArrayOf(-1, -2)) || head.startsWith(byteArrayOf(-2, -1))) return "UTF-16"
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
    val out = CharBuffer.allocate(65_536)
    Files.newByteChannel(file).use { channel ->
        val buffer = ByteBuffer.allocate(65_536)
        while (true) {
            val end = channel.read(buffer) < 0
            buffer.flip()
            out.clear()
            if (decoder.decode(buffer, out, end).isError) return "windows-1252"
            buffer.compact()
            if (end) return "UTF-8"
        }
    }
}

/** Lector con marcha atrás de un carácter. */
internal class TextSource(private val reader: Reader) : Closeable by reader {
    private val buffer = CharArray(65_536)
    private var size = 0
    private var next = 0
    fun peek(): Int { if (next == size) { size = reader.read(buffer).coerceAtLeast(0); next = 0; if (size == 0) return -1 }; return buffer[next].code }
    fun read(): Int = peek().also { if (it >= 0) next++ }
    fun line(): String? {
        if (peek() < 0) return null
        val text = StringBuilder()
        while (true) when (val c = read()) {
            -1, '\n'.code -> return text.toString()
            '\r'.code -> { if (peek() == '\n'.code) read(); return text.toString() }
            else -> { if (text.length >= 200_000) throw InvalidInputException("Hay una línea demasiado larga."); text.append(c.toChar()) }
        }
    }
}

internal fun openText(file: Path, charset: String) = TextSource(Files.newInputStream(file).reader(Charset.forName(charset))).also { if (it.peek() == 0xFEFF) it.read() }

/** El separador que aparece siempre el mismo número de veces en las primeras líneas; null si ninguno. */
internal fun delimiterOf(file: Path, charset: String): Char? {
    val lines = openText(file, charset).use { r -> generateSequence { r.line() }.filter { it.isNotBlank() }.take(30).toList() }
    fun count(line: String, d: Char): Int { var quoted = false; return line.count { c -> if (c == '"') quoted = !quoted; c == d && !quoted } }
    return listOf(';', '\t', '|', ',').map { d -> d to lines.map { count(it, d) }.filter { it > 0 } }.filter { it.second.size * 2 > lines.size }
        .maxByOrNull { (_, counts) -> val usual = counts.groupingBy { it }.eachCount().maxBy { it.value }; usual.value * 1000 + usual.key }?.first
}

/** CSV según RFC 4180: comillas dobles, con saltos de línea dentro si van entre comillas. */
internal suspend fun readDelimited(file: Path, charset: String, delimiter: Char, quoted: Boolean, onRow: suspend (Int, List<Cell>) -> Boolean) = openText(file, charset).use { source ->
    var number = 0
    while (source.peek() >= 0) {
        number++
        val cells = ArrayList<Cell>()
        val text = StringBuilder()
        var inside = false
        var opened = false
        while (true) {
            val c = source.read()
            if (c < 0 && inside) throw InvalidInputException("Hay unas comillas sin cerrar que empiezan en la fila $number.")
            if (inside) {
                if (c != '"'.code) text.append(c.toChar()) else if (source.peek() == '"'.code) { source.read(); text.append('"') } else inside = false
            } else when {
                c == delimiter.code -> { cells += Cell(text.toString()); text.clear(); opened = false }
                c < 0 || c == '\n'.code || c == '\r'.code -> { if (c == '\r'.code && source.peek() == '\n'.code) source.read(); break }
                quoted && c == '"'.code && !opened && text.isBlank() -> { text.clear(); inside = true; opened = true }
                else -> text.append(c.toChar())
            }
            if (text.length > MAX_CELL) throw InvalidInputException("La fila $number tiene una celda demasiado larga.")
        }
        cells += Cell(text.toString())
        if (!onRow(number, cells)) return@use
    }
}

/** Un número tal como estaba, con el separador decimal de la plantilla para que se lea igual que el texto. */
internal fun plainNumber(value: BigDecimal, decimalComma: Boolean): String = value.toPlainString().let { if (decimalComma) it.replace('.', ',') else it }

// ---- JSON ----
private val JSON = JsonMapper.builder().build()

/** Cada elemento de la lista es un registro; lo anidado se aplana: cliente.nombre, telefonos.1. */
internal suspend fun readJson(file: Path, options: ReadOptions, onRow: suspend (RawRow) -> Boolean) = try {
    Files.newInputStream(file).use { input ->
        JSON.createParser(input).use { p ->
            p.nextToken()
            options.recordPath?.split('.')?.forEach { step -> if (!enter(p, step)) throw InvalidInputException("El archivo no tiene la lista «${options.recordPath}».") }
            if (p.currentToken() != JsonToken.START_ARRAY) throw InvalidInputException(if (options.recordPath == null) "El JSON no es una lista. Indica en la plantilla qué campo la contiene." else "«${options.recordPath}» no es una lista.")
            var number = 0
            while (p.nextToken() != JsonToken.END_ARRAY) {
                number++
                if (p.currentToken() != JsonToken.START_OBJECT) throw InvalidInputException("El elemento $number de la lista no es un registro.")
                val values = LinkedHashMap<String, String?>()
                flatten(p, "", values, options.decimalComma, 0)
                if (!onRow(RawRow(number, values))) return@use
            }
        }
    }
} catch (_: JacksonException) { throw InvalidInputException("El JSON está mal formado.") }

private fun enter(p: JsonParser, field: String): Boolean {
    if (p.currentToken() != JsonToken.START_OBJECT) return false
    while (p.nextToken() != JsonToken.END_OBJECT) {
        val name = p.currentName()
        p.nextToken()
        if (name == field) return true
        p.skipChildren()
    }
    return false
}

private fun flatten(p: JsonParser, prefix: String, into: MutableMap<String, String?>, comma: Boolean, depth: Int) {
    if (depth > 10 || into.size > ColumnPlan.MAX_COLUMNS) throw InvalidInputException("Hay un registro con demasiados campos o niveles.")
    when (p.currentToken()) {
        JsonToken.START_OBJECT -> while (p.nextToken() != JsonToken.END_OBJECT) { val name = p.currentName(); p.nextToken(); flatten(p, if (prefix.isEmpty()) name else "$prefix.$name", into, comma, depth + 1) }
        JsonToken.START_ARRAY -> { var i = 0; while (p.nextToken() != JsonToken.END_ARRAY) flatten(p, "$prefix.${++i}", into, comma, depth + 1) }
        JsonToken.VALUE_NULL -> into[prefix] = null
        JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT -> into[prefix] = p.string.let { raw -> if (raw.length > 60 || raw.any { it == 'e' || it == 'E' }) raw else plainNumber(BigDecimal(raw), comma) }
        else -> into[prefix] = p.string.also { if (it.length > MAX_CELL) throw InvalidInputException("Hay un campo demasiado largo.") }
    }
}

/** Dónde está la primera lista de un JSON cuya raíz es un objeto. null si la raíz ya es la lista. */
internal fun jsonListIn(file: Path): String? {
    try {
        Files.newInputStream(file).use { input ->
            JSON.createParser(input).use { p ->
                if (p.nextToken() == JsonToken.START_ARRAY) return null
                val path = ArrayList<String>()
                while (true) when (p.nextToken()) {
                    null -> throw InvalidInputException("El JSON no contiene ninguna lista de registros.")
                    JsonToken.START_OBJECT -> path += p.currentName() ?: ""
                    JsonToken.END_OBJECT -> path.removeLastOrNull()
                    JsonToken.START_ARRAY -> return (path + p.currentName()).joinToString(".")
                    else -> Unit
                }
            }
        }
    } catch (_: JacksonException) { throw InvalidInputException("El JSON está mal formado.") }
}

// ---- XML ----
/** Sin DTD ni entidades externas: un XML no puede leer archivos del servidor ni expandirse sin fin. */
private val XML: XMLInputFactory = XMLInputFactory.newDefaultFactory().apply {
    setProperty(XMLInputFactory.SUPPORT_DTD, false)
    setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
    setProperty(XMLInputFactory.IS_COALESCING, true)
}
internal fun xml(input: java.io.InputStream): XMLStreamReader = XML.createXMLStreamReader(input)

/** Sin etiqueta indicada, cada hijo de la raíz es un registro. Los atributos llevan @: @id, titular.@tipo. */
internal suspend fun readXml(file: Path, options: ReadOptions, onRow: suspend (RawRow) -> Boolean) = try {
    Files.newInputStream(file).use { input ->
        val x = xml(input)
        var depth = 0
        var number = 0
        while (x.hasNext()) when (x.next()) {
            XMLStreamConstants.DTD -> throw InvalidInputException("El XML declara un DTD y no se admite.")
            XMLStreamConstants.END_ELEMENT -> depth--
            XMLStreamConstants.START_ELEMENT -> {
                depth++
                if (if (options.recordPath == null) depth == 2 else x.localName == options.recordPath) {
                    val values = LinkedHashMap<String, String?>()
                    element(x, "", values, 0)
                    depth--
                    if (!onRow(RawRow(++number, values))) return@use
                }
            }
        }
    }
} catch (_: XMLStreamException) { throw InvalidInputException("El XML está mal formado.") }

private fun element(x: XMLStreamReader, prefix: String, into: MutableMap<String, String?>, depth: Int) {
    if (depth > 10 || into.size > ColumnPlan.MAX_COLUMNS) throw InvalidInputException("Hay un registro con demasiados campos o niveles.")
    fun under(name: String) = if (prefix.isEmpty()) name else "$prefix.$name"
    repeat(x.attributeCount) { into[under("@" + x.getAttributeLocalName(it))] = x.getAttributeValue(it) }
    val text = StringBuilder()
    val times = HashMap<String, Int>()
    while (true) when (x.next()) {
        XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> { text.append(x.text); if (text.length > MAX_CELL) throw InvalidInputException("Hay un campo demasiado largo.") }
        XMLStreamConstants.START_ELEMENT -> { val name = x.localName; val n = times.merge(name, 1, Int::plus)!!; element(x, under(if (n == 1) name else "$name.$n"), into, depth + 1) }
        XMLStreamConstants.END_ELEMENT -> {
            if (times.isEmpty() && prefix.isNotEmpty()) into[prefix] = text.toString().ifBlank { null }
            return
        }
    }
}
