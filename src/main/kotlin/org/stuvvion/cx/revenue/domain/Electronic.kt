package org.stuvvion.cx.revenue.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.customer.api.documentType
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** Tarifas de IVA del SRI. */
enum class VatRate(val percent: BigDecimal) { ZERO(BigDecimal.ZERO), FIVE(BigDecimal(5)), FIFTEEN(BigDecimal(15)), NOT_SUBJECT(BigDecimal.ZERO), EXEMPT(BigDecimal.ZERO) }

/** Tipos de identificación del comprador, según el SRI. */
enum class BuyerId(val code: String) { RUC("04"), CEDULA("05"), PASSPORT("06"), FOREIGN("08") }

/** A nombre de quién se factura un contrato y con qué impuesto. [paymentMethod] es el código de la tabla del SRI: 20 = con utilización del sistema financiero. */
data class BillingData(val idType: BuyerId, val number: String, val name: String, val address: String? = null, val email: String? = null, val vat: VatRate = VatRate.FIFTEEN, val paymentMethod: String = "20") {
    fun checked(): BillingData {
        val id = number.trim()
        val valid = when (idType) { BuyerId.RUC -> documentType(id) == "RUC"; BuyerId.CEDULA -> documentType(id) == "CEDULA"; else -> id.length in 3..20 && id.all { it.isLetterOrDigit() || it == '-' } }
        if (!valid) throw InvalidInputException("El número de identificación no es válido.")
        if (!METHOD.matches(paymentMethod)) throw InvalidInputException("La forma de pago son dos cifras, según la tabla del SRI.")
        return copy(number = id, name = requiredText(name, "Razón social", 300), address = optionalText(address, "Dirección", 300), email = email?.takeIf { it.isNotBlank() }?.let(::normalizedEmail))
    }
    private companion object { val METHOD = Regex("[0-9]{2}") }
}

/** Cuentas del plan contable con que se exportan los asientos. */
data class LedgerAccounts(val receivable: String = "", val income: String = "", val vat: String = "", val bank: String = "", val withholding: String = "") {
    fun checked() = LedgerAccounts(code(receivable), code(income), code(vat), code(bank), code(withholding))
    val complete get() = listOf(receivable, income, vat, bank, withholding).all { it.isNotEmpty() }
    private fun code(value: String) = value.trim().also { if (it.length > 40 || it.any { c -> !c.isLetterOrDigit() && c !in ".-" }) throw InvalidInputException("El código de una cuenta lleva letras, números, puntos y guiones.") }
}

enum class DocumentKind { INVOICE, CREDIT_NOTE }
/** PENDING: por enviar. SENT: lo tiene el facturador, que espera al SRI. REJECTED: no vale; hay que corregir y emitir otro. */
enum class ElectronicStatus { PENDING, SENT, AUTHORIZED, REJECTED; val underway get() = this == PENDING || this == SENT }

data class DocumentLine(val code: String, val description: String, val price: BigDecimal, val discount: BigDecimal) { val net: BigDecimal get() = price - discount }
/** La factura que corrige una nota de crédito. */
data class SupportDocument(val number: String, val issuedOn: LocalDate)

/** Todo lo que se envía a autorizar. Se guarda tal cual: repetir el envío manda siempre lo mismo. */
data class Emission(
    val emissionPointId: UUID, val issuedOn: LocalDate, val buyer: BillingData, val lines: List<DocumentLine>, val termDays: Int, val info: Map<String, String>, val support: SupportDocument? = null, val reason: String? = null,
) {
    /** El SRI calcula el impuesto línea por línea, redondeado a centavos. */
    val vat: BigDecimal get() = lines.sumOf { (it.net * buyer.vat.percent).divide(BigDecimal(100)).setScale(2, RoundingMode.HALF_UP) }.setScale(2)
    val total: BigDecimal get() = (lines.sumOf { it.net } + vat).setScale(2)
}

data class ElectronicDocument(
    val id: UUID, val batchId: UUID, val kind: DocumentKind, val status: ElectronicStatus, val emission: Emission, val createdById: UUID, val createdBy: String, val createdAt: Instant, val externalId: UUID? = null, val number: String? = null, val accessKey: String? = null,
    val authorizedAt: Instant? = null, val total: BigDecimal? = null, val test: Boolean = false, val error: String? = null, val attempts: Int = 0, val nextAttemptAt: Instant? = null,
)

/**
 * Un comprobante no admite líneas negativas: lo que resta (penalizaciones, anulaciones) se reparte como descuento entre lo que suma.
 * [credit] = el lote es a favor del cliente y se documenta con una nota de crédito: los signos se invierten.
 */
fun documentLines(concepts: List<Pair<String, BigDecimal>>, credit: Boolean): List<DocumentLine> {
    val signed = concepts.map { (name, amount) -> name to if (credit) amount.negate() else amount }
    val positive = signed.filter { it.second.signum() > 0 }
    val sum = positive.sumOf { it.second }
    val less = signed.filter { it.second.signum() < 0 }.sumOf { it.second }.negate()
    require(sum > less) { "Nothing to document" }
    val discounts = positive.map { (_, amount) -> (less * amount).divide(sum, 2, RoundingMode.DOWN) }.toMutableList()
    // Lo que se pierde al redondear va a la línea con más sitio.
    var left = less - discounts.sumOf { it }
    for (i in positive.indices.sortedByDescending { positive[it].second - discounts[it] }) {
        if (left.signum() == 0) break
        val part = left.min(positive[i].second - discounts[i])
        discounts[i] += part
        left -= part
    }
    return positive.mapIndexed { i, (name, amount) -> DocumentLine("CX-%02d".format(i + 1), name.take(300), amount.setScale(2), discounts[i].setScale(2)) }
}

// ---- liquidación del banco ----
data class SettledRow(val reference: String, val amount: BigDecimal)
enum class SettlementResult { MATCHED, AMOUNT_DIFFERS, NOT_PAID, NOT_CHARGED }
data class SettledOperation(val reference: String, val result: SettlementResult, val charged: BigDecimal?, val paid: BigDecimal?)
/** [other] = lo del lote que no es de una operación: bonificaciones y ajustes. */
data class SettlementComparison(val charged: BigDecimal, val other: BigDecimal, val paid: BigDecimal, val counts: Map<SettlementResult, Int>, val differences: List<SettledOperation>)

/** Compara lo que CX cobra por operación con lo que el banco dice que paga. */
fun compareSettlement(charged: Map<String, BigDecimal>, other: BigDecimal, bank: List<SettledRow>): SettlementComparison {
    val paid = bank.groupBy { it.reference }.mapValues { (_, rows) -> rows.sumOf { it.amount } }
    val all = (charged.keys + paid.keys).sorted().map { key ->
        val mine = charged[key]
        val theirs = paid[key]
        SettledOperation(key, when { theirs == null -> SettlementResult.NOT_PAID; mine == null -> SettlementResult.NOT_CHARGED; mine.compareTo(theirs) == 0 -> SettlementResult.MATCHED; else -> SettlementResult.AMOUNT_DIFFERS }, mine, theirs)
    }
    return SettlementComparison(charged.values.sumOf { it }, other, paid.values.sumOf { it }, all.groupingBy { it.result }.eachCount(), all.filter { it.result != SettlementResult.MATCHED })
}

/** Dos columnas, número de operación y monto, separadas por punto y coma, tabulador o coma. La primera línea puede ser el encabezado. */
fun settlementRows(text: String): List<SettledRow> {
    val lines = text.removePrefix("\uFEFF").lines().withIndex().filter { it.value.isNotBlank() }
    if (lines.isEmpty() || lines.size > 100_000) throw InvalidInputException("El archivo lleva entre 1 y 100.000 operaciones.")
    val separator = listOf(';', '\t', ',').firstOrNull { it in lines.first().value } ?: throw InvalidInputException("Separa el número de operación y el monto con punto y coma.")
    return lines.mapIndexedNotNull { i, (at, line) ->
        val cells = line.split(separator, limit = 2).map { it.trim().trim('"').trim() }
        val amount = cells.getOrNull(1)?.let(::plainAmount)
        if (amount == null && i == 0 && lines.size > 1) return@mapIndexedNotNull null
        if (amount == null || cells[0].isEmpty() || cells[0].length > 100) throw InvalidInputException("Línea ${at + 1}: escribe el número de operación y el monto, como OP-1;20.50.")
        SettledRow(cells[0], amount)
    }
}

/** 1234.56, 1234,56, 1.234,56 o 1,234.56. Un solo separador con tres cifras detrás es ambiguo y no se acepta. */
private fun plainAmount(text: String): BigDecimal? {
    val clean = text.removePrefix("$").replace(" ", "")
    val last = clean.lastIndexOfAny(charArrayOf('.', ','))
    if (last < 0) return clean.takeIf(WHOLE::matches)?.toBigDecimal()
    val whole = clean.take(last).filterNot { it == '.' || it == ',' }
    val cents = clean.drop(last + 1)
    return if (WHOLE.matches(whole) && cents.length in 1..2 && cents.all(Char::isDigit)) BigDecimal("$whole.$cents") else null
}
private val WHOLE = Regex("-?[0-9]{1,12}")
