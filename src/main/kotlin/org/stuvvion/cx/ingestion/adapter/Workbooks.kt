package org.stuvvion.cx.ingestion.adapter

import java.math.BigDecimal
import java.math.MathContext
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackageAccess
import org.apache.poi.openxml4j.util.ZipSecureFile
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.ss.util.CellReference
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable
import org.apache.poi.xssf.eventusermodel.XSSFReader
import org.apache.poi.xssf.model.StylesTable
import org.stuvvion.cx.ingestion.application.BROKEN_CELL
import org.stuvvion.cx.ingestion.application.FileKind
import org.stuvvion.cx.ingestion.application.LOSSY_NUMBER
import org.stuvvion.cx.ingestion.application.ReadOptions
import org.stuvvion.cx.ingestion.domain.ColumnPlan
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Hojas de Excel. XLSX se lee por partes; XLS entero, y por eso con un tope menor. Las fórmulas valen lo último que calculó Excel: aquí no se ejecuta nada. */
internal class Workbooks(maxBytes: Long) {
    init { ZipSecureFile.setMaxEntrySize(maxBytes * 10) }

    fun sheets(file: Path, kind: FileKind): List<String> = guarded {
        if (kind == FileKind.XLS) old(file) { book -> (0 until book.numberOfSheets).map(book::getSheetName) }
        else modern(file) { reader, _, _ -> reader.names() }
    }

    suspend fun read(file: Path, kind: FileKind, options: ReadOptions, onRow: suspend (Int, List<Cell>) -> Boolean): Unit = guarded {
        if (kind == FileKind.XLS) old(file) { book -> readOld(book, options, onRow) }
        else modern(file) { reader, strings, styles -> readModern(reader, strings, styles, options, onRow) }
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: CxException) { throw e } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: EncryptedDocumentException) {
        throw InvalidInputException("La hoja de cálculo está protegida con contraseña.")
    } catch (e: Exception) {
        // POI usa muchos tipos de error para un libro dañado; lo que venga de guardar las filas sigue su camino.
        if (e is XMLStreamException || e is java.io.IOException || e.stackTrace.firstOrNull()?.className.orEmpty().startsWith("org.apache.poi")) throw InvalidInputException("La hoja de cálculo está dañada o no se puede leer.")
        throw e
    }

    // ---- XLSX ----
    private inline fun <T> modern(file: Path, block: (XSSFReader, ReadOnlySharedStringsTable, StylesTable) -> T): T {
        ZipFile(file.toFile()).use { zip -> if ((zip.getEntry("xl/sharedStrings.xml")?.size ?: 0) > MAX_STRINGS) throw InvalidInputException("La hoja de cálculo tiene demasiado texto. Envíala como CSV.") }
        return OPCPackage.open(file.toFile(), PackageAccess.READ).use { pkg -> val reader = XSSFReader(pkg); block(reader, ReadOnlySharedStringsTable(pkg), reader.stylesTable) }
    }

    private fun XSSFReader.names(): List<String> = (sheetsData as XSSFReader.SheetIterator).let { all -> buildList { while (all.hasNext()) { all.next().close(); add(all.sheetName) } } }

    private suspend fun readModern(reader: XSSFReader, strings: ReadOnlySharedStringsTable, styles: StylesTable, options: ReadOptions, onRow: suspend (Int, List<Cell>) -> Boolean) {
        val date1904 = reader.workbookData.use { input -> val x = xml(input); var found = false; while (x.hasNext()) if (x.next() == XMLStreamConstants.START_ELEMENT && x.localName == "workbookPr") found = x.getAttributeValue(null, "date1904") in setOf("1", "true"); found }
        val all = reader.sheetsData as XSSFReader.SheetIterator
        while (all.hasNext()) {
            val input = all.next()
            if (options.sheet != null && !all.sheetName.trim().equals(options.sheet, ignoreCase = true)) { input.close(); continue }
            input.use { sheet ->
                val x = xml(sheet)
                var number = 0
                while (x.hasNext()) if (x.next() == XMLStreamConstants.START_ELEMENT && x.localName == "row") {
                    number = x.getAttributeValue(null, "r")?.toIntOrNull() ?: (number + 1)
                    val cells = ArrayList<Cell>()
                    while (!(x.next() == XMLStreamConstants.END_ELEMENT && x.localName == "row")) if (x.isStartElement && x.localName == "c") {
                        val column = x.getAttributeValue(null, "r")?.let { CellReference(it).col.toInt() } ?: cells.size
                        val type = x.getAttributeValue(null, "t")
                        val style = x.getAttributeValue(null, "s")?.toIntOrNull()
                        val cell = cell(content(x), type, style, strings, styles, options.decimalComma, date1904)
                        if (column >= ColumnPlan.MAX_COLUMNS) { if (cell.text.isNullOrBlank()) continue else throw InvalidInputException("La fila $number tiene más de ${ColumnPlan.MAX_COLUMNS} columnas.") }
                        while (cells.size < column) cells += Cell(null)
                        cells += cell
                    }
                    if (!onRow(number, cells)) return
                }
            }
            return
        }
        throw InvalidInputException(if (options.sheet == null) "El libro no tiene hojas." else "El libro no tiene la hoja «${options.sheet}».")
    }

    /** Texto de `v` o de `is`, sin la fórmula ni las guías fonéticas. */
    private fun content(x: javax.xml.stream.XMLStreamReader): String? {
        val text = StringBuilder()
        var reading = false
        var phonetic = false
        while (true) when (x.next()) {
            XMLStreamConstants.START_ELEMENT -> if (x.localName == "rPh") phonetic = true else if ((x.localName == "v" || x.localName == "t") && !phonetic) reading = true
            XMLStreamConstants.CHARACTERS, XMLStreamConstants.SPACE, XMLStreamConstants.CDATA -> if (reading) text.append(x.text)
            XMLStreamConstants.END_ELEMENT -> when (x.localName) { "v", "t" -> reading = false; "rPh" -> phonetic = false; "c" -> return text.toString().ifEmpty { null } }
        }
    }

    private fun cell(raw: String?, type: String?, style: Int?, strings: ReadOnlySharedStringsTable, styles: StylesTable, comma: Boolean, date1904: Boolean): Cell = when {
        raw == null -> Cell(null)
        type == "s" -> Cell(strings.getItemAt(raw.trim().toInt()).string)
        type == "b" -> Cell(if (raw.trim() == "1") "true" else "false")
        type == "e" -> Cell(null, BROKEN_CELL)
        type == "str" || type == "inlineStr" -> Cell(raw)
        type == "d" -> Cell(raw.trim().replace('T', ' ').removeSuffix(" 00:00:00"))
        else -> { val format = style?.let(styles::getStyleAt); number(BigDecimal(raw.trim()), format?.dataFormat?.toInt() ?: 0, format?.dataFormatString, comma, date1904) }
    }

    // ---- XLS ----
    private inline fun <T> old(file: Path, block: (HSSFWorkbook) -> T): T {
        if (Files.size(file) > MAX_OLD) throw InvalidInputException("Un archivo .xls admite hasta ${MAX_OLD / 1_048_576} MB. Guárdalo como .xlsx o CSV.")
        return POIFSFileSystem(file.toFile(), true).use { fs -> HSSFWorkbook(fs, false).use(block) }
    }

    private suspend fun readOld(book: HSSFWorkbook, options: ReadOptions, onRow: suspend (Int, List<Cell>) -> Boolean) {
        val sheet = (if (options.sheet == null) book.getSheetAt(0) else (0 until book.numberOfSheets).firstOrNull { book.getSheetName(it).trim().equals(options.sheet, ignoreCase = true) }?.let(book::getSheetAt))
            ?: throw InvalidInputException("El libro no tiene la hoja «${options.sheet}».")
        val date1904 = book.internalWorkbook.isUsing1904DateWindowing
        for (index in sheet.firstRowNum..sheet.lastRowNum) {
            val row = sheet.getRow(index) ?: continue
            val cells = (0 until row.lastCellNum.toInt().coerceAtLeast(0)).map { i ->
                val c = row.getCell(i) ?: return@map Cell(null)
                when (if (c.cellType == CellType.FORMULA) c.cachedFormulaResultType else c.cellType) {
                    CellType.STRING -> Cell(c.richStringCellValue.string)
                    CellType.BOOLEAN -> Cell(c.booleanCellValue.toString())
                    CellType.NUMERIC -> number(BigDecimal(c.numericCellValue.toString()), c.cellStyle.dataFormat.toInt(), c.cellStyle.dataFormatString, options.decimalComma, date1904)
                    CellType.ERROR -> Cell(null, BROKEN_CELL)
                    else -> Cell(null)
                }
            }
            if (!onRow(index + 1, cells)) return
        }
    }

    /** Un número de Excel como lo ve la persona: con sus ceros iniciales si el formato los pone, y las fechas como fechas. */
    private fun number(value: BigDecimal, index: Int, format: String?, comma: Boolean, date1904: Boolean): Cell {
        if (DateUtil.isADateFormat(index, format) && DateUtil.isValidExcelDate(value.toDouble())) {
            val moment = DateUtil.getLocalDateTime(value.toDouble(), date1904)
            return Cell(if (moment.toLocalTime() == LocalTime.MIDNIGHT) moment.toLocalDate().toString() else moment.format(STAMP))
        }
        if (value.abs() >= LIMIT) return Cell(value.toPlainString(), LOSSY_NUMBER)
        val exact = value.round(MathContext(15)).let { if (it.signum() == 0) BigDecimal.ZERO else it.stripTrailingZeros() }
        if (format != null && ZEROS.matches(format) && exact.scale() <= 0 && exact.signum() >= 0) return Cell(exact.toPlainString().padStart(format.length, '0'))
        return Cell(plainNumber(exact, comma))
    }

    private companion object {
        const val MAX_OLD = 10L * 1_048_576
        const val MAX_STRINGS = 50L * 1_048_576
        val LIMIT: BigDecimal = BigDecimal.TEN.pow(15)
        val ZEROS = Regex("0{2,40}")
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
