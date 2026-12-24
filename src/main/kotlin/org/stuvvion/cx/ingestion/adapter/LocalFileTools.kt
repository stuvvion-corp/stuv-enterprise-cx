package org.stuvvion.cx.ingestion.adapter

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipException
import java.util.zip.ZipFile
import org.apache.poi.poifs.filesystem.FileMagic
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.stuvvion.cx.customer.api.documentType
import org.stuvvion.cx.ingestion.application.Detected
import org.stuvvion.cx.ingestion.application.FileKind
import org.stuvvion.cx.ingestion.application.FileTools
import org.stuvvion.cx.ingestion.application.Inspection
import org.stuvvion.cx.ingestion.application.IntakeService
import org.stuvvion.cx.ingestion.application.ReadOptions
import org.stuvvion.cx.ingestion.domain.ColumnPlan
import org.stuvvion.cx.ingestion.domain.FileFormat
import org.stuvvion.cx.ingestion.domain.RawRow
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.ingestion.domain.ValueType
import org.stuvvion.cx.ingestion.domain.columnNames
import org.stuvvion.cx.ingestion.domain.dateFormatter
import org.stuvvion.cx.ingestion.domain.normalizedHeader
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone

/** Reconoce archivos por su contenido y los lee por partes, con topes que impiden que uno pequeño se expanda hasta agotar la memoria. */
class LocalFileTools(private val maxBytes: Long) : FileTools {
    private val workbooks = Workbooks(maxBytes)

    // ---- detección ----
    override fun detect(file: Path, name: String): Detected {
        val head = Files.newInputStream(file).use { it.readNBytes(65_536) }
        val extension = name.substringAfterLast('.', "").lowercase()
        // Un texto puede empezar por casualidad con las letras de otro formato; un binario siempre lleva ceros.
        val binary = head.any { it == 0.toByte() }
        if ((binary && EXECUTABLES.any { head.startsWith(it) }) || extension in PROGRAMS) return Detected(FileKind.UNKNOWN, "El archivo es un programa, no datos")
        val (kind, macros) = when {
            binary && head.startsWith(ZIP) -> zipped(file)
            FileMagic.valueOf(head) == FileMagic.OLE2 -> oldOffice(file)
            else -> textual(head) to false
        }
        if (macros) return Detected(kind, "La hoja de cálculo contiene macros")
        if (extension in TEXTS && kind in setOf(FileKind.UNKNOWN, FileKind.ZIP, FileKind.XLSX, FileKind.XLS)) return Detected(kind, "El nombre termina en .$extension pero su contenido no es texto")
        return Detected(kind, null)
    }

    private fun zipped(file: Path): Pair<FileKind, Boolean> = try {
        ZipFile(file.toFile()).use { zip ->
            val names = zip.entries().asSequence().take(10_000).map { it.name }.toSet()
            when {
                "xl/workbook.xml" in names -> FileKind.XLSX to names.any { it.endsWith("vbaProject.bin") }
                "[Content_Types].xml" in names -> FileKind.UNKNOWN to false
                else -> FileKind.ZIP to false
            }
        }
    } catch (_: ZipException) { FileKind.UNKNOWN to false }

    private fun oldOffice(file: Path): Pair<FileKind, Boolean> = try {
        POIFSFileSystem(file.toFile(), true).use { fs ->
            val names = fs.root.entryNames
            if ("EncryptedPackage" in names) throw InvalidInputException("El archivo está protegido con contraseña.")
            (if ("Workbook" in names || "Book" in names) FileKind.XLS else FileKind.UNKNOWN) to ("_VBA_PROJECT_CUR" in names)
        }
    } catch (e: InvalidInputException) { throw e } catch (_: Exception) { FileKind.UNKNOWN to false }

    private fun textual(head: ByteArray): FileKind {
        val wide = head.startsWith(byteArrayOf(-1, -2)) || head.startsWith(byteArrayOf(-2, -1))
        if (!wide && head.any { it == 0.toByte() }) return FileKind.UNKNOWN
        val text = String(head, 0, minOf(head.size, 4096), if (wide) Charsets.UTF_16 else Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        return when {
            text.startsWith("{") || text.startsWith("[") -> FileKind.JSON
            text.startsWith("<!DOCTYPE html", ignoreCase = true) || text.startsWith("<html", ignoreCase = true) || text.startsWith("%PDF") || text.startsWith("{\\rtf") -> FileKind.UNKNOWN
            text.startsWith("<") -> FileKind.XML
            else -> FileKind.TEXT
        }
    }

    // ---- lectura ----
    override suspend fun read(file: Path, kind: FileKind, options: ReadOptions, onHeader: suspend (List<String?>) -> Unit, onRow: suspend (RawRow) -> Boolean) {
        when (options.format) {
            FileFormat.XLSX, FileFormat.XLS -> table(options, onHeader, onRow) { sink -> workbooks.read(file, kind, options, sink) }
            FileFormat.DELIMITED -> {
                val charset = options.charset ?: charsetOf(file)
                val delimiter = options.delimiter?.single() ?: delimiterOf(file, charset) ?: throw InvalidInputException("No se reconoce el separador de columnas. Indícalo en la plantilla.")
                table(options, onHeader, onRow) { sink -> readDelimited(file, charset, delimiter, options.quoted, sink) }
            }
            FileFormat.FIXED_WIDTH -> openText(file, options.charset ?: charsetOf(file)).use { reader ->
                var number = 0
                while (true) {
                    val line = reader.line() ?: break
                    if (++number < options.firstRow || line.isBlank() || ignored(line, options)) continue
                    if (!onRow(RawRow(number, options.slices.associate { s -> s.name to if (s.start > line.length) null else line.substring(s.start - 1, minOf(line.length, s.start - 1 + s.length)) }))) return
                }
            }
            FileFormat.JSON -> readJson(file, options, onRow)
            FileFormat.XML -> readXml(file, options, onRow)
        }
    }

    /** Encabezados y filas de una tabla, sea hoja o texto. Las filas vacías no cuentan. */
    private suspend fun table(options: ReadOptions, onHeader: suspend (List<String?>) -> Unit, onRow: suspend (RawRow) -> Boolean, source: suspend (suspend (Int, List<Cell>) -> Boolean) -> Unit) {
        var headers: List<String?>? = null
        var names: List<String> = emptyList()
        source { number, cells ->
            if (cells.size > ColumnPlan.MAX_COLUMNS) throw InvalidInputException("La fila $number tiene más de ${ColumnPlan.MAX_COLUMNS} columnas.")
            when {
                options.headerRow != null && number < options.headerRow -> true
                number == options.headerRow -> { headers = cells.map { it.text }; names = columnNames(headers!!); onHeader(headers!!); true }
                number < options.firstRow || cells.all { it.text.isNullOrBlank() && it.problem == null } || ignored(cells.firstOrNull { !it.text.isNullOrBlank() }?.text.orEmpty(), options) -> true
                else -> {
                    if (options.headerRow != null && headers == null) throw InvalidInputException("La fila de encabezados está vacía.")
                    if (cells.size > names.size) names = names + columnNames(List(cells.size) { null }).drop(names.size)
                    val values = LinkedHashMap<String, String?>()
                    val problems = HashMap<String, String>()
                    names.forEachIndexed { i, name -> val cell = cells.getOrNull(i); values[name] = cell?.text; cell?.problem?.let { problems[name] = it } }
                    onRow(RawRow(number, values, problems))
                }
            }
        }
        if (options.headerRow != null && headers == null) throw InvalidInputException("El archivo no llega a la fila de encabezados.")
    }

    private fun ignored(text: String, options: ReadOptions) = options.ignorePrefix?.let { text.trimStart().startsWith(it, ignoreCase = true) } ?: false

    // ---- archivo desconocido ----
    override suspend fun inspect(file: Path, name: String): Inspection {
        val detected = detect(file, name)
        val kind = detected.kind
        val warnings = listOfNotNull(detected.suspicion).toMutableList()
        fun nothing(message: String) = Inspection(kind, null, null, null, emptyList(), null, null, emptyList(), warnings + message, emptyList(), emptyList())
        if (kind == FileKind.UNKNOWN) return nothing("El archivo no es de un tipo que se pueda leer.")
        if (kind == FileKind.ZIP) return nothing("Es un ZIP. Extrae uno de sus archivos y analízalo por separado; al recibirlo, CX lo abre solo.")
        if (kind == FileKind.JSON || kind == FileKind.XML) {
            val format = if (kind == FileKind.JSON) FileFormat.JSON else FileFormat.XML
            val path = if (kind == FileKind.JSON) jsonListIn(file) else null
            val rows = ArrayList<RawRow>()
            read(file, kind, ReadOptions(format, recordPath = path), {}) { rows += it; rows.size < SAMPLE }
            val headers = rows.flatMap { it.values.keys }.distinct()
            val sample = rows.map { r -> headers.map { r.values[it] } }
            return Inspection(kind, format, null, null, emptyList(), null, path, headers, warnings, sample, suggest(headers, sample))
        }
        val sheet = kind != FileKind.TEXT
        val charset = if (sheet) null else charsetOf(file)
        val delimiter = if (sheet) null else delimiterOf(file, charset!!)
        val format = when { kind == FileKind.XLSX -> FileFormat.XLSX; kind == FileKind.XLS -> FileFormat.XLS; delimiter == null -> FileFormat.FIXED_WIDTH; else -> FileFormat.DELIMITED }
        val rows = ArrayList<Pair<Int, List<String?>>>()
        // Sin separador, cada línea se enseña entera para ver en qué posición está cada dato.
        val collect: suspend (Int, List<Cell>) -> Boolean = { n, cells -> if (cells.any { !it.text.isNullOrBlank() }) rows += n to cells.map { it.text }; rows.size < SAMPLE + 10 }
        if (sheet) workbooks.read(file, kind, ReadOptions(format), collect) else readDelimited(file, charset!!, delimiter ?: '\u0001', delimiter != null, collect)
        if (format == FileFormat.FIXED_WIDTH) warnings += "No se reconoce un separador. Si es un archivo de posiciones fijas, indica dónde empieza y cuánto ocupa cada dato."
        val width = rows.maxOfOrNull { it.second.size } ?: return nothing("El archivo no tiene datos.")
        val header = if (format == FileFormat.FIXED_WIDTH) null else rows.take(10).firstOrNull { (_, cells) -> cells.count { !it.isNullOrBlank() } * 2 > width && cells.all { c -> c == null || c.none { it in '0'..'9' } || c.any { it.isLetter() } && '@' !in c } }
        val headers = header?.second ?: List(width) { null }
        val sample = rows.filter { header == null || it.first > header.first }.take(SAMPLE).map { it.second }
        if (header == null && format != FileFormat.FIXED_WIDTH) warnings += "No parece tener encabezados: pon nombre a cada columna."
        if (header != null && headers.any { it.isNullOrBlank() }) warnings += "Hay encabezados vacíos."
        if (header != null && headers.filterNot { it.isNullOrBlank() }.map { normalizedHeader(it!!) }.let { it.toSet().size < it.size }) warnings += "Hay encabezados repetidos."
        val columns = if (format == FileFormat.FIXED_WIDTH) emptyList() else suggest(headers, sample)
        return Inspection(kind, format, charset, delimiter?.toString(), if (sheet) workbooks.sheets(file, kind) else emptyList(), header?.first, null, columnNames(headers), warnings, sample, columns)
    }

    private fun suggest(headers: List<String?>, sample: List<List<String?>>): List<ColumnPlan> {
        val used = HashSet<String>()
        val repeated = headers.filterNotNull().groupingBy { normalizedHeader(it) }.eachCount()
        return headers.mapIndexed { i, header ->
            val clean = header?.let(::normalizedHeader).orEmpty()
            val words = clean.split(' ')
            val values = sample.mapNotNull { it.getOrNull(i)?.trim()?.takeIf(String::isNotEmpty) }
            fun all(test: (String) -> Boolean) = values.isNotEmpty() && values.all(test)
            fun about(vararg roots: String) = words.any { w -> roots.any(w::startsWith) }
            val format = DATES.firstOrNull { p -> (about("fecha", "fec", "date") || p.contains('/')) && dateFormatter(p)!!.let { f -> all { v -> runCatching { java.time.LocalDate.parse(v, f) }.isSuccess } } }
            val type = when {
                all { v -> '@' in v && runCatching { normalizedEmail(v) }.isSuccess } -> ValueType.EMAIL
                about("tel", "cel", "movil", "phone") && all { v -> runCatching { normalizedPhone(v) }.isSuccess } -> ValueType.PHONE
                about("ced", "doc", "ident", "ruc", "dni") && all { documentType(it.uppercase()) != null } -> ValueType.DOCUMENT
                format != null -> ValueType.DATE
                else -> ValueType.TEXT
            }
            val wanted = when (type) {
                ValueType.EMAIL -> TemplatePlan.EMAIL
                ValueType.PHONE -> TemplatePlan.PHONE
                ValueType.DOCUMENT -> TemplatePlan.DOCUMENT
                else -> if (about("nombre", "cliente", "name")) TemplatePlan.NAME else ""
            }
            val slug = clean.replace(' ', '_').let { if (it.isEmpty() || !it[0].isLetter()) "columna_${i + 1}" else it }.take(36)
            val base = wanted.takeIf { it.isNotEmpty() && it !in used } ?: slug
            val field = generateSequence(1) { it + 1 }.map { if (it == 1) base else "${base}_$it" }.first(used::add)
            val byName = !header.isNullOrBlank() && repeated[clean] == 1 && clean.isNotEmpty()
            ColumnPlan(field, header?.trim()?.take(80)?.ifEmpty { null } ?: "Columna ${i + 1}", if (byName) header!!.trim() else null, if (byName) null else i + 1, type = type, sensitive = type == ValueType.DOCUMENT, dateFormat = format.takeIf { type == ValueType.DATE })
        }
    }

    // ---- ZIP ----
    override fun extract(file: Path, directory: Path): List<Pair<String, Path>> = try {
        ZipFile(file.toFile()).use { zip ->
            val entries = zip.entries().asSequence().take(10_000).filter { !it.isDirectory && !it.name.startsWith("__MACOSX/") && !it.name.endsWith(".DS_Store") }.toList()
            if (entries.isEmpty()) throw InvalidInputException("El ZIP está vacío.")
            if (entries.size > MAX_FILES) throw InvalidInputException("El ZIP tiene más de $MAX_FILES archivos.")
            var total = 0L
            entries.mapIndexed { i, entry ->
                // El nombre de dentro nunca decide dónde se escribe.
                val target = directory.resolve("$i")
                val size = zip.getInputStream(entry).use { copy(it, target, minOf(maxBytes, maxBytes * 4 - total)) }
                if (size == 0L) throw InvalidInputException("El ZIP contiene un archivo vacío.")
                total += size
                if (detect(target, "").kind == FileKind.ZIP) throw InvalidInputException("El ZIP contiene otro ZIP. Envía los archivos en uno solo.")
                IntakeService.safeName(entry.name) to target
            }
        }
    } catch (e: ZipException) {
        throw InvalidInputException(if (e.message.orEmpty().contains("encrypt", ignoreCase = true)) "El ZIP está protegido con contraseña." else "El ZIP está dañado.")
    }

    private fun copy(input: InputStream, target: Path, limit: Long): Long {
        var size = 0L
        Files.newOutputStream(target).use { out ->
            val buffer = ByteArray(65_536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                size += n
                if (size > limit) throw InvalidInputException("El contenido del ZIP supera el tamaño máximo.")
                out.write(buffer, 0, n)
            }
        }
        return size
    }

    private companion object {
        const val SAMPLE = 10
        const val MAX_FILES = 50
        val ZIP = byteArrayOf(0x50, 0x4B)
        val EXECUTABLES = listOf("MZ".toByteArray(), byteArrayOf(0x7F, 0x45, 0x4C, 0x46), byteArrayOf(-0x36, -2, -0x46, -0x42))
        val PROGRAMS = setOf("exe", "dll", "com", "scr", "bat", "cmd", "ps1", "vbs", "js", "jar", "msi", "sh", "lnk", "hta")
        val TEXTS = setOf("csv", "txt", "json", "xml", "dat", "tsv")
        val DATES = listOf("dd/MM/yyyy", "yyyy-MM-dd", "dd-MM-yyyy", "yyyy/MM/dd", "yyyyMMdd", "ddMMyyyy")
    }
}

internal fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
