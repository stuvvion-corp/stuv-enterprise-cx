package org.stuvvion.cx.revenue.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.backoffice.api.Milestone
import org.stuvvion.cx.backoffice.api.OperationFact
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** CHARGE: lo que se cobra por una operación. PENALTY: lo que se descuenta por ella. BONUS: lo que se gana por volumen; se calcula al aprobar cada lote. */
enum class RuleKind { CHARGE, PENALTY, BONUS }

/** Lo que vale desde [from]: en dólares, en porcentaje o ambos. [from] se compara con el monto de la operación o, en una bonificación, con cuántas operaciones se cobran en el lote. */
data class PriceLevel(val from: BigDecimal = BigDecimal.ZERO, val fixed: BigDecimal? = null, val percent: BigDecimal? = null)

/**
 * [key] identifica el concepto dentro del contrato, en todas sus versiones: una operación lo paga una sola vez.
 * Se cumple con un hito ([milestone]) o con un estado propio del espacio ([statusId]). [products] vacío = todos los del contrato.
 * [reversedBy] = qué hitos posteriores anulan el cobro, dentro de [reversalDays] días (null = sin límite). [counts] = qué cobros suman para una bonificación; vacío = todos.
 */
data class BillingRule(
    val key: String, val name: String, val kind: RuleKind = RuleKind.CHARGE, val milestone: Milestone? = null, val statusId: UUID? = null, val products: List<String> = emptyList(), val levels: List<PriceLevel>,
    val minimum: BigDecimal? = null, val maximum: BigDecimal? = null, val reversedBy: Set<Milestone> = emptySet(), val reversalDays: Int? = null, val counts: Set<String> = emptySet(),
) {
    /** Sin el monto de la operación no se sabe cuánto vale. */
    val needsAmount get() = levels.size > 1 || levels.any { it.percent != null }

    fun metBy(fact: OperationFact) = if (statusId != null) fact.statusId == statusId else fact.milestone == milestone

    /** [base] elige el nivel; [over] es sobre lo que se aplica el porcentaje. */
    fun price(base: BigDecimal, over: BigDecimal = base): BigDecimal {
        val level = levels.lastOrNull { it.from <= base } ?: return ZERO
        val value = (level.fixed ?: BigDecimal.ZERO) + (level.percent ?: BigDecimal.ZERO) * over / HUNDRED
        return value.coerceAtLeast(minimum ?: value).let { it.coerceAtMost(maximum ?: it) }.setScale(2, RoundingMode.HALF_UP)
    }

    internal fun checked(statuses: Set<UUID>): BillingRule {
        val title = requiredText(name, "Nombre del cobro", 80)
        fun fail(message: String): Nothing = throw InvalidInputException("«$title»: $message")
        if (!KEY.matches(key)) fail("el identificador admite letras minúsculas y números, hasta 20.")
        if (kind == RuleKind.BONUS) {
            if (milestone != null || statusId != null || products.isNotEmpty()) fail("una bonificación depende del volumen de cobros, no de un hito ni de un producto.")
        } else {
            if ((milestone == null) == (statusId == null)) fail("elige qué lo hace cobrable: un hito o un estado.")
            if (milestone == Milestone.NONE) fail("elige un hito.")
            if (statusId != null && statusId !in statuses) fail("el estado no existe.")
        }
        if (kind != RuleKind.CHARGE && (reversedBy.isNotEmpty() || reversalDays != null)) fail("solo se anula un cobro.")
        if (kind != RuleKind.BONUS && counts.isNotEmpty()) fail("solo una bonificación cuenta otros cobros.")
        if (!REVERSALS.containsAll(reversedBy) || milestone in reversedBy) fail("un cobro lo anula una devolución, un rechazo o una cancelación.")
        if (reversalDays != null && (reversedBy.isEmpty() || reversalDays !in 0..3650)) fail("el plazo de anulación va de 0 a 3650 días y necesita decir qué lo anula.")
        if (levels.isEmpty() || levels.size > 20) fail("indica de 1 a 20 valores.")
        val sorted = levels.map { level(it, ::fail) }.sortedBy { it.from }
        if (sorted.zipWithNext().any { (a, b) -> a.from.compareTo(b.from) == 0 }) fail("hay dos valores desde la misma cantidad.")
        if (kind != RuleKind.BONUS && sorted.first().from.signum() != 0) fail("el primer valor va desde 0.")
        val low = minimum?.let { dollars(it, ::fail) }
        val high = maximum?.let { dollars(it, ::fail) }
        if (low != null && high != null && low > high) fail("el mínimo es mayor que el máximo.")
        return copy(name = title, products = products(products), levels = sorted, minimum = low, maximum = high)
    }

    private fun level(level: PriceLevel, fail: (String) -> Nothing): PriceLevel {
        if (level.fixed == null && level.percent == null) fail("cada valor lleva un monto, un porcentaje o ambos.")
        val from = dollars(level.from, fail)
        if (kind == RuleKind.BONUS && from.stripTrailingZeros().scale() > 0) fail("la cantidad de operaciones es un número entero.")
        val percent = level.percent?.also { if (it.signum() < 0 || it > HUNDRED || it.stripTrailingZeros().scale() > 4) fail("el porcentaje va de 0 a 100, con hasta cuatro decimales.") }
        return PriceLevel(from, level.fixed?.let { dollars(it, fail) }, percent)
    }

    private fun dollars(value: BigDecimal, fail: (String) -> Nothing): BigDecimal {
        if (value.signum() < 0 || value > MAX_VALUE || value.stripTrailingZeros().scale() > 2) fail("los valores van de 0 a ${MAX_VALUE.toPlainString()}, con hasta dos decimales.")
        return value.setScale(2)
    }

    private companion object {
        val KEY = Regex("[a-z0-9]{1,20}")
        val REVERSALS = setOf(Milestone.RETURNED, Milestone.REJECTED, Milestone.CANCELLED)
        val MAX_VALUE = BigDecimal("1000000000")
        val HUNDRED = BigDecimal(100)
    }
}

/** Los importes no incluyen impuestos. [products] vacío = cualquiera de la institución. [endsOn] es el último día en que rige. */
data class ContractPlan(
    val rules: List<BillingRule>, val products: List<String> = emptyList(), val endsOn: LocalDate? = null, val requiresSale: Boolean = true, val requiresReconciliation: Boolean = true, val paymentDays: Int = 30, val notes: String? = null,
) {
    fun covers(product: String?) = covers(products, product)

    fun checked(statuses: Set<UUID>): ContractPlan {
        if (rules.isEmpty() || rules.size > 50) throw InvalidInputException("Un contrato lleva de 1 a 50 cobros.")
        if (paymentDays !in 0..365) throw InvalidInputException("El plazo de pago va de 0 a 365 días.")
        val checked = rules.map { it.checked(statuses) }
        if (checked.map { it.key }.toSet().size != checked.size) throw InvalidInputException("Hay dos cobros con el mismo identificador.")
        if (checked.map { it.name.lowercase() }.toSet().size != checked.size) throw InvalidInputException("Hay dos cobros con el mismo nombre.")
        val charges = checked.filter { it.kind == RuleKind.CHARGE }.map { it.key }.toSet()
        if (charges.isEmpty()) throw InvalidInputException("Falta al menos un cobro por operación.")
        checked.find { !charges.containsAll(it.counts) }?.let { throw InvalidInputException("«${it.name}»: cuenta un cobro que no existe.") }
        return copy(rules = checked, products = products(products), notes = optionalText(notes, "Notas", 1000))
    }
}

/** DRAFT se puede cambiar; PUBLISHED rige desde su fecha y ya no cambia; DISCARDED no llegó a regir. */
enum class VersionStatus { DRAFT, PUBLISHED, DISCARDED }

data class ContractVersion(
    val number: Int, val effectiveOn: LocalDate, val plan: ContractPlan, val status: VersionStatus, val createdBy: UUID?, val createdEmail: String, val createdAt: Instant, val decidedEmail: String? = null, val decidedAt: Instant? = null,
)

data class Contract(val id: UUID, val institutionId: UUID?, val code: String, val name: String, val version: Long)

/** Las condiciones publicadas de un contrato, de la más antigua a la más reciente. */
class ContractTerms(val contractId: UUID, val institutionId: UUID?, versions: List<ContractVersion>) {
    val versions = versions.sortedWith(compareBy({ it.effectiveOn }, { it.number }))

    /** Las que regían ese día, o null si el contrato no estaba vigente. */
    fun on(day: LocalDate): ContractVersion? = versions.lastOrNull { it.effectiveOn <= day }?.takeIf { it.plan.endsOn == null || day <= it.plan.endsOn }

    /** Tramos con condiciones propias: desde, hasta (null = sin fin) y productos. */
    private fun spans() = versions.mapIndexedNotNull { i, v ->
        val last = listOfNotNull(versions.getOrNull(i + 1)?.effectiveOn?.minusDays(1), v.plan.endsOn).minOrNull()
        if (last != null && last < v.effectiveOn) null else Triple(v.effectiveOn, last, v.plan.products)
    }

    /** ¿Habría operaciones que los dos contratos cobrarían? */
    fun overlaps(other: ContractTerms) = institutionId == other.institutionId && spans().any { (from, to, mine) ->
        other.spans().any { (start, end, theirs) -> (end == null || from <= end) && (to == null || start <= to) && (mine.isEmpty() || theirs.isEmpty() || mine.any { covers(theirs, it) }) }
    }
}

private val MARKS = Regex("\\p{M}+")
private val SPACES = Regex("[\\s\\u00a0]+")
private val ZERO: BigDecimal = BigDecimal.ZERO.setScale(2)

/** «Tarjeta Oro» y «TARJETA  ORO» son el mismo producto. No se adivina nada más. */
private fun productCode(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").uppercase().replace(SPACES, " ").trim()
internal fun covers(products: List<String>, product: String?) = products.isEmpty() || (product != null && products.any { productCode(it) == productCode(product) })
private fun products(list: List<String>): List<String> {
    if (list.size > 200) throw InvalidInputException("Máximo 200 productos.")
    return list.map { requiredText(it, "Producto", 160) }.distinctBy(::productCode)
}
