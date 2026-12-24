package org.stuvvion.cx

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.stuvvion.cx.ingestion.adapter.LocalFileTools
import org.stuvvion.cx.ingestion.adapter.SshKeyCheck
import org.stuvvion.cx.ingestion.adapter.distrust
import org.stuvvion.cx.ingestion.application.FileKind
import org.stuvvion.cx.ingestion.application.ReadOptions
import org.stuvvion.cx.ingestion.application.Slice
import org.stuvvion.cx.ingestion.application.csvLine
import org.stuvvion.cx.ingestion.domain.ChannelPlan
import org.stuvvion.cx.ingestion.domain.ColumnPlan
import org.stuvvion.cx.ingestion.domain.FileFormat
import org.stuvvion.cx.ingestion.domain.ImportTarget
import org.stuvvion.cx.ingestion.domain.RawRow
import org.stuvvion.cx.ingestion.domain.RowValidator
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.ingestion.domain.Transform
import org.stuvvion.cx.ingestion.domain.ValueType
import org.stuvvion.cx.shared.domain.InvalidInputException

class IngestionFilesTest {
    private val folder: Path = Files.createTempDirectory("ingesta")
    private val tools = LocalFileTools(5_000_000)
    @AfterTest fun clean() { folder.toFile().deleteRecursively() }

    private fun file(bytes: ByteArray): Path = Files.createTempFile(folder, "a", ".tmp").also { Files.write(it, bytes) }
    private fun file(text: String, charset: Charset = Charsets.UTF_8) = file(text.toByteArray(charset))
    private fun book(workbook: Workbook, fill: Workbook.() -> Unit): Path = workbook.use { it.fill(); ByteArrayOutputStream().also(it::write).toByteArray() }.let(::file)
    private fun zip(vararg entries: Pair<String, ByteArray>) = file(ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { z -> entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } } }.toByteArray())
    private fun rows(path: Path, options: ReadOptions): Pair<List<String?>, List<RawRow>> = runBlocking {
        var headers = emptyList<String?>()
        val rows = ArrayList<RawRow>()
        tools.read(path, tools.detect(path, "").kind, options, { headers = it }) { rows += it; true }
        headers to rows
    }
    private val csv = ReadOptions(FileFormat.DELIMITED, headerRow = 1, firstRow = 2)

    @Test fun `delimited text keeps leading zeros, quotes and accents`() {
        val (headers, rows) = rows(file("cédula;nombre;monto\r\n0102030400;\"Peña; \"\"Ana\"\"\nMaría\";00012,50\r\n;;\r\n1710034065;Luis;7\r\n", Charset.forName("windows-1252")), csv)
        assertEquals(listOf<String?>("cédula", "nombre", "monto"), headers)
        assertEquals(mapOf<String, String?>("cédula" to "0102030400", "nombre" to "Peña; \"Ana\"\nMaría", "monto" to "00012,50"), rows[0].values)
        assertEquals(2, rows.size, "la fila vacía no cuenta")
        assertEquals(listOf("1", "2"), rows(file("\uFEFFa,b\n1,2\n"), csv).second.single().values.values.toList())
        assertEquals("x", rows(file("a|b\nx|y\n", Charsets.UTF_16), csv).second.single().values["a"])
        assertFailsWith<InvalidInputException> { rows(file("a;b\n\"sin cerrar;1\n"), csv) }
    }

    @Test fun `empty and repeated headers are kept apart and never usable by name`() {
        val path = file("Código;;Valor;VALOR\n1;2;3;4\n")
        val (headers, rows) = rows(path, csv)
        assertEquals(4, rows.single().values.size)
        assertEquals(listOf("1", "2", "3", "4"), rows.single().values.values.toList())
        val validator = RowValidator(records(ColumnPlan("codigo", "Código", "codigo", key = true), ColumnPlan("valor", "Valor", "valor")))
        assertTrue(validator.headerProblems(headers).isNotEmpty(), "«Valor» está repetido")
        val inspection = runBlocking { tools.inspect(path, "x.csv") }
        assertContains(inspection.warnings, "Hay encabezados vacíos.")
        assertContains(inspection.warnings, "Hay encabezados repetidos.")
        assertNull(inspection.columns[1].header)
        assertEquals(2, inspection.columns[1].position)
        assertTrue(RowValidator(records(ColumnPlan("falta", "Falta", "no está", key = true))).headerProblems(headers).isNotEmpty())
    }

    @Test fun `a file without headers gets none invented`() {
        val inspection = runBlocking { tools.inspect(file("0102030400;10\n1710034065;20\n"), "x.csv") }
        assertNull(inspection.headerRow)
        assertContains(inspection.warnings, "No parece tener encabezados: pon nombre a cada columna.")
        assertTrue(inspection.columns.all { it.header == null && it.position != null })
    }

    @Test fun `both Excel formats are read as text`() {
        for (workbook in listOf(XSSFWorkbook(), HSSFWorkbook())) {
            val path = book(workbook) {
                createSheet("Portada").createRow(0).createCell(0).setCellValue("nada")
                val sheet = createSheet("Datos")
                sheet.createRow(0).apply { listOf("cedula", "cuenta", "fecha", "monto").forEachIndexed { i, h -> createCell(i).setCellValue(h) } }
                val date = createCellStyle().apply { dataFormat = creationHelper.createDataFormat().getFormat("dd/mm/yyyy") }
                sheet.createRow(1).apply {
                    createCell(0).setCellValue("0102030400")
                    createCell(1).setCellValue(1234567890123456789.0)
                    createCell(2).apply { setCellValue(java.time.LocalDate.of(2026, 3, 9)); cellStyle = date }
                    createCell(3).setCellValue(1500.25)
                }
            }
            val row = rows(path, ReadOptions(FileFormat.XLSX, sheet = "Datos", headerRow = 1, firstRow = 2)).second.single()
            assertEquals("0102030400", row.values["cedula"])
            assertEquals("1500.25", row.values["monto"])
            assertTrue(row.values["fecha"]!!.startsWith("2026-03-09"), row.values["fecha"])
            assertNotNull(row.problems["cuenta"], "un número de más de 15 cifras ya llegó redondeado")
            assertFailsWith<InvalidInputException> { rows(path, ReadOptions(FileFormat.XLSX, sheet = "Otra", headerRow = 1, firstRow = 2)) }
        }
    }

    @Test fun `fixed width, JSON and XML`() {
        val fixed = rows(file("H2026\n0001Ana  \n0002Luis\nTOTAL 2\n"), ReadOptions(FileFormat.FIXED_WIDTH, firstRow = 2, ignorePrefix = "TOTAL", slices = listOf(Slice("id", 1, 4), Slice("nombre", 5, 5)))).second
        assertEquals(listOf<Map<String, String?>>(mapOf("id" to "0001", "nombre" to "Ana  "), mapOf("id" to "0002", "nombre" to "Luis")), fixed.map { it.values })
        val json = """{"lote":1,"datos":{"items":[{"id":"007","cliente":{"cedula":"0102030400"},"tel":["1","2"],"monto":10.50}]}}"""
        assertEquals(mapOf<String, String?>("id" to "007", "cliente.cedula" to "0102030400", "tel.1" to "1", "tel.2" to "2", "monto" to "10.50"), rows(file(json), ReadOptions(FileFormat.JSON, recordPath = "datos.items")).second.single().values)
        assertEquals("datos.items", runBlocking { tools.inspect(file(json), "x.json") }.recordPath)
        val xml = "<r><op id=\"01\"><titular tipo=\"C\">Ana</titular></op><op id=\"02\"/></r>"
        assertEquals(mapOf<String, String?>("@id" to "01", "titular.@tipo" to "C", "titular" to "Ana"), rows(file(xml), ReadOptions(FileFormat.XML)).second[0].values)
        for (bad in listOf("{\"a\":[1", "[1,2]")) assertFailsWith<InvalidInputException>(bad) { rows(file(bad), ReadOptions(FileFormat.JSON, recordPath = if (bad[0] == '{') "a" else null)) }
    }

    @Test fun `an XML cannot read files from the server`() {
        val secret = file("secreto")
        val path = file("<!DOCTYPE r [<!ENTITY x SYSTEM \"${secret.toUri()}\">]><r><op><a>&x;</a></op></r>")
        assertFailsWith<InvalidInputException> { rows(path, ReadOptions(FileFormat.XML)) }
    }

    @Test fun `content decides the type, not the name`() {
        assertNotNull(tools.detect(file(byteArrayOf(0x4D, 0x5A, 0, 1)), "datos.csv").suspicion)
        assertNotNull(tools.detect(file("hola"), "datos.exe").suspicion)
        assertNotNull(tools.detect(zip("a.csv" to "x".toByteArray()), "datos.csv").suspicion)
        assertEquals(FileKind.UNKNOWN, tools.detect(file("%PDF-1.7"), "a.csv").kind)
        for (text in listOf("MZ;PK\n1;2\n", "PK;b\n1;2\n")) assertEquals(FileKind.TEXT to null, tools.detect(file(text), "a.csv").let { it.kind to it.suspicion })
        val book = book(XSSFWorkbook()) { createSheet("a") }
        assertEquals(FileKind.XLSX to null, tools.detect(book, "a.xlsx").let { it.kind to it.suspicion })
    }

    @Test fun `a ZIP stays inside its folder and its limits`() {
        val target = Files.createDirectory(folder.resolve("dentro"))
        val out = tools.extract(zip("../../fuera.csv" to "a;b".toByteArray(), "carpeta/dos.csv" to "c".toByteArray()), target)
        assertEquals(listOf("fuera.csv", "dos.csv"), out.map { it.first })
        assertTrue(out.all { it.second.normalize().startsWith(target) })
        assertFailsWith<InvalidInputException> { tools.extract(zip("grande.csv" to ByteArray(6_000_000)), target) }
        assertFailsWith<InvalidInputException> { tools.extract(zip(*Array(51) { "$it.csv" to "x".toByteArray() }), target) }
        assertFailsWith<InvalidInputException> { tools.extract(zip("otro.zip" to Files.readAllBytes(zip("a" to "x".toByteArray()))), target) }
    }

    // ---- reglas ----
    private fun records(vararg columns: ColumnPlan, comma: Boolean = false) = TemplatePlan(ImportTarget.RECORDS, FileFormat.DELIMITED, headerRow = 1, firstRow = 2, decimalComma = comma, columns = columns.toList()).checked()
    private fun one(column: ColumnPlan, value: String?, comma: Boolean = false) = RowValidator(records(ColumnPlan("id", "Id", "id", key = true), column, comma = comma)).check(RawRow(2, mapOf("id" to "1", column.header!! to value)))
        .let { if (it.valid) it.values[column.field] else "✗" }

    @Test fun `values are validated and transformed as the template says`() {
        fun col(type: ValueType = ValueType.TEXT, change: ColumnPlan.() -> ColumnPlan = { this }) = ColumnPlan("x", "X", "x", type = type).change()
        assertEquals("0000123", one(col { copy(padTo = 7) }, " 123 "))
        assertEquals("ANA PENA", one(col { copy(transforms = listOf(Transform.REMOVE_ACCENTS, Transform.UPPERCASE)) }, "Ana Peña"))
        assertEquals("1234.50", one(col(ValueType.DECIMAL), "1.234,50", comma = true))
        assertEquals("✗", one(col(ValueType.DECIMAL), "1,5"))
        assertEquals("✗", one(col(ValueType.INTEGER), "10.5"))
        assertEquals("2024-02-29", one(col(ValueType.DATE) { copy(dateFormat = "dd/MM/yyyy") }, "29/02/2024"))
        assertEquals("✗", one(col(ValueType.DATE) { copy(dateFormat = "dd/MM/yyyy") }, "31/02/2024"))
        assertEquals("0102030400", one(col(ValueType.CEDULA), "0102030400"))
        assertEquals("✗", one(col(ValueType.CEDULA), "102030400"))
        assertEquals("true", one(col(ValueType.YES_NO), "Sí"))
        assertEquals("✗", one(col { copy(allowed = listOf("APROBADO")) }, "PENDIENTE"))
        assertEquals("✗", one(col { copy(mask = "AA-999") }, "AB-12"))
        assertEquals("✗", one(col { copy(required = true) }, "  "))
        assertNull(one(col(), ""))
    }

    @Test fun `a template that cannot work is refused`() {
        val id = ColumnPlan("id", "Id", "id", key = true)
        fun refused(plan: () -> TemplatePlan) = assertFailsWith<InvalidInputException> { plan().checked() }
        refused { TemplatePlan(ImportTarget.RECORDS, FileFormat.DELIMITED, headerRow = 1, firstRow = 2, columns = listOf(id.copy(key = false))) }
        refused { TemplatePlan(ImportTarget.RECORDS, FileFormat.DELIMITED, columns = listOf(id)) }
        refused { TemplatePlan(ImportTarget.RECORDS, FileFormat.DELIMITED, headerRow = 1, firstRow = 2, columns = listOf(id.copy(type = ValueType.CEDULA))) }
        refused { TemplatePlan(ImportTarget.CUSTOMERS, FileFormat.DELIMITED, headerRow = 1, firstRow = 2, columns = listOf(id)) }
        refused { TemplatePlan(ImportTarget.RECORDS, FileFormat.DELIMITED, headerRow = 1, firstRow = 2, columns = listOf(id, id.copy(field = "otro"))) }
    }

    @Test fun `a report cannot carry spreadsheet formulas`() {
        assertEquals("\"'=1+1\";\"a\"\"b\";\"\"\r\n", csvLine(listOf("=1+1", "a\"b", null)))
        assertTrue(listOf("+1", "-1", "@x").all { csvLine(listOf(it)).startsWith("\"'") })
    }

    @Test fun `mail is trusted only when the own server proved the sender`() {
        val plan = ChannelPlan("Banco", senders = listOf("@banco.com", "a@otro.ec"), authServer = "mx.cx.ec")
        val good = "mx.cx.ec; spf=pass smtp.mailfrom=banco.com; dkim=pass (ok) header.d=banco.com; dmarc=pass header.from=banco.com"
        assertNull(distrust(plan, listOf("Envios@Banco.com"), listOf(good)))
        assertNull(distrust(plan, listOf("x@banco.com"), listOf("mx.cx.ec 1; dkim=pass header.i=@banco.com")))
        assertNotNull(distrust(plan, listOf("x@malo.com"), listOf(good)))
        assertNotNull(distrust(plan, listOf("x@banco.com.malo.com"), listOf(good)))
        assertNotNull(distrust(plan, listOf("x@banco.com", "y@banco.com"), listOf(good)))
        assertNotNull(distrust(plan, listOf("x@banco.com"), emptyList()))
        assertNotNull(distrust(plan, listOf("x@banco.com"), listOf("mx.cx.ec; dmarc=fail header.from=banco.com", good)), "la de abajo la pudo escribir quien envía")
        assertNotNull(distrust(plan, listOf("x@banco.com"), listOf("malo.com; dmarc=pass header.from=banco.com")))
        assertNotNull(distrust(plan, listOf("x@banco.com"), listOf("mx.cx.ec; spf=pass smtp.mailfrom=banco.com")), "SPF no prueba el remitente que se ve")
        assertNotNull(distrust(plan, listOf("x@banco.com"), listOf("mx.cx.ec; dkim=pass header.d=malo.com")))
    }

    @Test fun `only strong SSH keys are accepted`() {
        fun rsa(bits: Int) = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair().public.let { org.apache.sshd.common.config.keys.PublicKeyEntry.toString(it) }
        val check = SshKeyCheck()
        assertTrue(check.valid(rsa(2048)))
        assertTrue(check.valid("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFhmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZm banco"))
        assertFalse(check.valid(rsa(1024)))
        assertFalse(check.valid("hola"))
    }
}
