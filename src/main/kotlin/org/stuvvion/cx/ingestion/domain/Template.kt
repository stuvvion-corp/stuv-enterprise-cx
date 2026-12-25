package org.stuvvion.cx.ingestion.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** CUSTOMERS crea o completa fichas de clientes. OPERATIONS lleva al back office lo que un banco dice de cada operación. RECORDS solo guarda los registros validados. */
enum class ImportTarget { CUSTOMERS, OPERATIONS, RECORDS }

/** DELIMITED cubre CSV y TXT con separador; FIXED_WIDTH, los TXT de posiciones fijas. */
enum class FileFormat(val spreadsheet: Boolean = false, val nested: Boolean = false) { XLSX(true), XLS(true), DELIMITED, FIXED_WIDTH, JSON(nested = true), XML(nested = true) }

/** DOCUMENT admite cédula, RUC o pasaporte. Nada se guarda como número: los ceros iniciales se conservan. */
enum class ValueType(val identifiesPerson: Boolean = false) {
    TEXT, INTEGER, DECIMAL, DATE, YES_NO, EMAIL(true), PHONE(true), CEDULA(true), RUC(true), DOCUMENT(true)
}

enum class Transform { UPPERCASE, LOWERCASE, REMOVE_SPACES, ONLY_DIGITS, REMOVE_ACCENTS }

/** De dónde sale un dato y qué se le exige. Se busca por [header], por [position] (desde 1) o, en posiciones fijas, por [start] y [length]. */
data class ColumnPlan(
    val field: String, val label: String, val header: String? = null, val position: Int? = null, val start: Int? = null, val length: Int? = null,
    val type: ValueType = ValueType.TEXT, val required: Boolean = false, val key: Boolean = false, val sensitive: Boolean = false,
    val transforms: List<Transform> = emptyList(), val padTo: Int? = null, val dateFormat: String? = null, val allowed: List<String> = emptyList(),
    val minLength: Int? = null, val maxLength: Int? = null, val min: BigDecimal? = null, val max: BigDecimal? = null, val mask: String? = null, val defaultValue: String? = null,
) {
    internal fun checked(format: FileFormat): ColumnPlan {
        val name = requiredText(label, "Nombre de la columna", 80)
        fun fail(message: String): Nothing = throw InvalidInputException("Columna «$name»: $message")
        if (!FIELD.matches(field)) fail("el identificador empieza por una letra y admite letras minúsculas, números y guion bajo, hasta 40.")
        val source = optionalText(header, "Encabezado", 200)
        if (format == FileFormat.FIXED_WIDTH) {
            if (start == null || length == null || start !in 1..100_000 || length !in 1..10_000) fail("indica en qué posición empieza y cuántos caracteres ocupa.")
        } else {
            if (start != null || length != null) fail("la posición inicial y el largo solo valen en archivos de posiciones fijas.")
            if ((source == null) == (position == null)) fail("indica su encabezado o su número de columna, uno de los dos.")
            if (format.nested && source == null) fail("en JSON y XML se indica el nombre del campo.")
            if (position != null && position !in 1..MAX_COLUMNS) fail("el número de columna va de 1 a $MAX_COLUMNS.")
        }
        val pattern = dateFormat?.trim()?.takeIf { it.isNotEmpty() }
        if ((type == ValueType.DATE) != (pattern != null)) fail("el formato de fecha, por ejemplo dd/MM/yyyy, se indica solo en las fechas.")
        if (pattern != null && dateFormatter(pattern) == null) fail("el formato de fecha no es válido. Ejemplos: dd/MM/yyyy, yyyyMMdd.")
        if (padTo != null && padTo !in 1..40) fail("se completa con ceros hasta 40 caracteres.")
        if (listOfNotNull(minLength, maxLength).any { it !in 1..4000 } || (minLength != null && maxLength != null && minLength > maxLength)) fail("el largo mínimo y el máximo no son válidos.")
        if ((min != null || max != null) && type != ValueType.INTEGER && type != ValueType.DECIMAL) fail("el valor mínimo y el máximo solo valen en números.")
        if (min != null && max != null && min > max) fail("el valor mínimo es mayor que el máximo.")
        if (allowed.size > 200) fail("admite hasta 200 valores permitidos.")
        val shape = optionalText(mask, "Forma", 60)
        val filler = optionalText(defaultValue, "Valor por defecto", 200)
        if (key && filler != null) fail("una columna que identifica el registro no puede tener valor por defecto.")
        return copy(label = name, header = source, dateFormat = pattern, allowed = allowed.map { requiredText(it, "Valor permitido", 200) }.distinct(), mask = shape, defaultValue = filler, transforms = transforms.distinct())
    }

    companion object {
        const val MAX_COLUMNS = 500
        private val FIELD = Regex("[a-z][a-z0-9_]{0,39}")
    }
}

data class ConsentGrant(val channel: ContactChannel, val purpose: Purpose)

/**
 * Cómo se lee y se valida un tipo de archivo. [headerRow] null = el archivo no trae encabezados: nunca se inventan.
 * [recordPath]: en JSON, el campo que contiene la lista; en XML, la etiqueta de cada registro. [ignorePrefix] descarta líneas de totales.
 * [consents] son los permisos que la institución certifica haber obtenido, con [consentEvidence] como prueba.
 */
data class TemplatePlan(
    val target: ImportTarget, val format: FileFormat, val fileName: String? = null, val charset: String? = null, val delimiter: String? = null, val quoted: Boolean = true,
    val sheet: String? = null, val headerRow: Int? = null, val firstRow: Int = 1, val recordPath: String? = null, val ignorePrefix: String? = null, val decimalComma: Boolean = false,
    val columns: List<ColumnPlan>, val customerKind: CustomerKind = CustomerKind.PERSON, val consents: List<ConsentGrant> = emptyList(), val consentEvidence: String? = null, val autoApprove: Boolean = false,
) {
    fun checked(): TemplatePlan {
        if (columns.isEmpty() || columns.size > ColumnPlan.MAX_COLUMNS) throw InvalidInputException("La plantilla necesita entre 1 y ${ColumnPlan.MAX_COLUMNS} columnas.")
        if (charset != null && charset !in CHARSETS) throw InvalidInputException("Codificaciones admitidas: ${CHARSETS.joinToString()}.")
        if (delimiter != null && (format != FileFormat.DELIMITED || delimiter.length != 1 || delimiter[0].let { it == '"' || it == '\n' || it == '\r' || it.isLetterOrDigit() })) throw InvalidInputException("El separador es un solo carácter, como ; , | o tabulador.")
        if (firstRow !in 1..10_000) throw InvalidInputException("La primera fila de datos va de 1 a 10000.")
        val tabular = format.spreadsheet || format == FileFormat.DELIMITED
        if (headerRow != null && (!tabular || headerRow !in 1 until firstRow)) throw InvalidInputException("La fila de encabezados va antes de la primera fila de datos.")
        val checked = columns.map { it.checked(format) }
        if (tabular && headerRow == null && checked.any { it.header != null }) throw InvalidInputException("Sin fila de encabezados, cada columna se indica por su número.")
        fun <T> unique(what: String, values: List<T>) { if (values.toSet().size != values.size) throw InvalidInputException("Hay $what repetidos en la plantilla.") }
        unique("identificadores", checked.map { it.field })
        unique("encabezados", checked.mapNotNull { it.header?.let(::normalizedHeader) })
        unique("números de columna", checked.mapNotNull { it.position })
        when (target) {
            ImportTarget.CUSTOMERS -> checkCustomers(checked)
            ImportTarget.OPERATIONS, ImportTarget.RECORDS -> {
                val keys = checked.filter { it.key }
                if (keys.isEmpty()) throw InvalidInputException("Marca la columna que identifica cada registro, como el número de solicitud.")
                if (keys.all { it.type.identifiesPerson }) throw InvalidInputException("Un registro no se identifica solo por los datos de la persona: marca también su número de operación.")
                if (consents.isNotEmpty()) throw InvalidInputException("Los consentimientos solo se registran al importar clientes.")
                if (target == ImportTarget.OPERATIONS) checkOperations(checked)
            }
        }
        val evidence = optionalText(consentEvidence, "Prueba del consentimiento", 300)
        if (consents.isNotEmpty() && evidence == null) throw InvalidInputException("Escribe con qué prueba la institución los consentimientos.")
        return copy(
            fileName = optionalText(fileName, "Nombre del archivo", 120), sheet = optionalText(sheet, "Hoja", 80), recordPath = optionalText(recordPath, "Ubicación de los registros", 200),
            ignorePrefix = optionalText(ignorePrefix, "Comienzo de las líneas que se ignoran", 60), columns = checked, consents = consents.distinct(), consentEvidence = evidence,
        )
    }

    private fun checkCustomers(columns: List<ColumnPlan>) {
        val byField = columns.associateBy { it.field }
        fun expect(field: String, vararg types: ValueType) = byField.expect(field, *types)
        if (byField[NAME]?.required != true) throw InvalidInputException("Para importar clientes hace falta una columna «$NAME» obligatoria.")
        if (listOf(DOCUMENT, EMAIL, PHONE).none { it in byField }) throw InvalidInputException("Para importar clientes hace falta al menos una columna «$DOCUMENT», «$EMAIL» o «$PHONE».")
        expect(DOCUMENT, ValueType.DOCUMENT, ValueType.CEDULA, ValueType.RUC)
        expect(EMAIL, ValueType.EMAIL)
        expect(PHONE, ValueType.PHONE)
    }

    /** Las columnas con estos nombres tienen un significado; las demás se guardan con la operación, salvo las sensibles. */
    private fun checkOperations(columns: List<ColumnPlan>) {
        val byField = columns.associateBy { it.field }
        byField.expect(STATUS, ValueType.TEXT)
        byField.expect(STATUS_DATE, ValueType.DATE)
        byField.expect(REASON, ValueType.TEXT)
        byField.expect(PRODUCT, ValueType.TEXT)
        byField.expect(AMOUNT, ValueType.DECIMAL, ValueType.INTEGER)
        byField.expect(NAME, ValueType.TEXT)
        byField.expect(DOCUMENT, ValueType.DOCUMENT, ValueType.CEDULA, ValueType.RUC)
        if (STATUS_DATE in byField && STATUS !in byField) throw InvalidInputException("La columna «$STATUS_DATE» solo sirve junto a «$STATUS».")
    }

    private fun Map<String, ColumnPlan>.expect(field: String, vararg types: ValueType) =
        this[field]?.let { if (it.type !in types) throw InvalidInputException("La columna «${it.label}» debe ser de tipo ${types.joinToString(" o ") { t -> t.name }}.") }

    /** Por el nombre del archivo; `*` equivale a cualquier texto. Sin patrón, vale cualquiera. */
    fun acceptsName(name: String): Boolean {
        val pattern = fileName ?: return true
        return Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) }, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).matches(name)
    }

    companion object {
        const val NAME = "nombre"
        const val DOCUMENT = "documento"
        const val EMAIL = "correo"
        const val PHONE = "telefono"
        const val STATUS = "estado"
        const val STATUS_DATE = "fecha_estado"
        const val REASON = "motivo"
        const val PRODUCT = "producto"
        const val AMOUNT = "monto"
        /** Lo que el back office entiende de un archivo de operaciones. */
        val OPERATION_FIELDS = setOf(STATUS, STATUS_DATE, REASON, PRODUCT, AMOUNT, NAME, DOCUMENT)
        val CHARSETS = setOf("UTF-8", "ISO-8859-1", "windows-1252", "UTF-16")
    }
}

/** Fechas que existen de verdad: 31/02 se rechaza. null si el formato no sirve. */
fun dateFormatter(pattern: String): DateTimeFormatter? = pattern.takeIf { p -> p.length <= 20 && p.all { it in "dMy/-. " } && listOf('d', 'M', 'y').all { it in p } }
    ?.let { runCatching { DateTimeFormatter.ofPattern(it.replace('y', 'u'), Locale.ROOT).withResolverStyle(ResolverStyle.STRICT) }.getOrNull() }

private val ACCENTS = Regex("\\p{M}+")
internal fun withoutAccents(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(ACCENTS, "")
private val SEPARATORS = Regex("[^a-z0-9]+")

/** «Nº  Cédula », «n_cedula» y «N Cedula» son el mismo encabezado; los puntos separan niveles en JSON y XML. */
fun normalizedHeader(header: String) = withoutAccents(header).lowercase().replace(SEPARATORS, " ").trim()

enum class TemplateStatus { DRAFT, PUBLISHED, RETIRED, REJECTED }

data class Template(val id: UUID, val institutionId: UUID?, val name: String, val active: Boolean, val publishedVersion: Int?, val version: Long)

data class TemplateVersion(
    val number: Int, val plan: TemplatePlan, val status: TemplateStatus, val restoredFrom: Int?, val createdBy: UUID, val createdEmail: String, val createdAt: Instant,
    val decidedBy: UUID? = null, val decidedEmail: String? = null, val decidedAt: Instant? = null, val note: String? = null,
)
