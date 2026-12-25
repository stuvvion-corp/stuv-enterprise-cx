package org.stuvvion.cx.revenue.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.backoffice.api.OperationFact
import org.stuvvion.cx.backoffice.api.OperationHistory
import org.stuvvion.cx.backoffice.api.SaleLink

/** Por qué una operación no se cobra, o no del todo. OUT_OF_TERM: llegó al hito cuando ningún contrato regía. */
enum class Obstacle(val text: String) {
    NO_CONTRACT("Ningún contrato la cubre"), NO_PRODUCT("El banco no dice qué producto es"), OUT_OF_TERM("Llegó al hito fuera de la vigencia del contrato"), WAITING("Aún no llega a un hito que se cobre"),
    NO_SALE("No está unida a una venta vigente"), NO_AMOUNT("El banco no dice el monto"),
}

/** Lo que corresponde cobrar hoy por un concepto. [amount] negativo = se descuenta. [reversedOn] = se cobró y después se anuló: ya no corresponde nada. */
data class Target(
    val contractId: UUID, val version: Int, val rule: BillingRule, val amount: BigDecimal, val on: LocalDate, val knownAt: Instant, val requiresReconciliation: Boolean, val reversedOn: LocalDate?,
)

data class Rating(val targets: List<Target>, val obstacle: Obstacle?)

/**
 * Aplica los contratos a una operación. Depende solo de lo que ocurrió y de las condiciones que regían ese día, así que repetirlo da siempre lo mismo.
 * Cada concepto se cobra la primera vez que se cumple.
 */
fun rate(operation: OperationHistory, contracts: List<ContractTerms>): Rating {
    val own = contracts.filter { it.institutionId == operation.institutionId }
    val problems = sortedSetOf<Obstacle>()
    val targets = own.flatMap { terms -> terms.versions.flatMap { it.plan.rules }.filter { it.kind != RuleKind.BONUS }.map { it.key }.distinct().mapNotNull { target(operation, terms, it, problems) } }
    if (targets.isNotEmpty() || problems.isNotEmpty()) return Rating(targets, problems.firstOrNull())
    val plans = own.flatMap { it.versions }.map { it.plan }
    val covering = plans.filter { it.covers(operation.product) }
    val reached = covering.any { plan -> plan.rules.any { rule -> covers(rule.products, operation.product) && operation.facts.any(rule::metBy) } }
    return Rating(emptyList(), when {
        covering.isEmpty() -> if (plans.isNotEmpty() && operation.product == null) Obstacle.NO_PRODUCT else Obstacle.NO_CONTRACT
        reached -> Obstacle.OUT_OF_TERM
        else -> Obstacle.WAITING
    })
}

private fun target(operation: OperationHistory, terms: ContractTerms, key: String, problems: MutableSet<Obstacle>): Target? {
    for ((i, fact) in operation.facts.withIndex()) {
        val version = terms.on(fact.on)?.takeIf { it.plan.covers(operation.product) } ?: continue
        val rule = version.plan.rules.find { it.key == key && it.metBy(fact) && covers(it.products, operation.product) } ?: continue
        // Un descuento sigue valiendo aunque la venta se haya anulado: suele ser justo por eso.
        val sold = operation.sale == SaleLink.VALID || (rule.kind == RuleKind.PENALTY && operation.sale == SaleLink.CANCELLED)
        if (version.plan.requiresSale && !sold) return null.also { problems += Obstacle.NO_SALE }
        if (rule.needsAmount && operation.amount == null) return null.also { problems += Obstacle.NO_AMOUNT }
        val price = rule.price(operation.amount ?: BigDecimal.ZERO)
        return Target(
            terms.contractId, version.number, rule, if (rule.kind == RuleKind.PENALTY) price.negate() else price, fact.on, fact.knownAt, version.plan.requiresReconciliation,
            reversal(rule, fact.on, operation.facts.drop(i + 1)),
        )
    }
    return null
}

/** Cuenta lo último que pasó: si después de devolverse volvió a cumplirse, el cobro vuelve a valer. */
private fun reversal(rule: BillingRule, since: LocalDate, later: List<OperationFact>): LocalDate? {
    val limit = rule.reversalDays?.let { since.plusDays(it.toLong()) }
    val last = later.lastOrNull { rule.metBy(it) || (it.milestone in rule.reversedBy && (limit == null || it.on <= limit)) } ?: return null
    return if (rule.metBy(last)) null else last.on
}

// ---- libro de cobros ----
/** CHARGE y PENALTY: la primera vez. REVERSAL: se anula. CORRECTION: cambió lo que correspondía. CREDIT: se aceptó una objeción. BONUS: volumen de un lote. ADJUSTMENT: lo decidió una persona. */
enum class LineKind(val automatic: Boolean) { CHARGE(true), PENALTY(true), REVERSAL(true), CORRECTION(true), CREDIT(false), BONUS(false), ADJUSTMENT(false) }

/**
 * Un movimiento del libro. No cambia nunca: lo que varía después se anota como otro movimiento. Solo cambia en qué lote está.
 * [waitsSince] = hace falta una conciliación cerrada que haya visto lo que CX supo en ese momento; null = no espera ninguna. [parentId] = el cobro objetado al que corresponde un CREDIT.
 */
data class RevenueLine(
    val id: UUID, val contractId: UUID, val contractVersion: Int, val ruleKey: String?, val operationId: UUID?, val kind: LineKind, val concept: String, val amount: BigDecimal, val on: LocalDate, val waitsSince: Instant?,
    val postedAt: Instant, val by: String, val batchId: UUID? = null, val parentId: UUID? = null, val seq: Long = 0,
)

/** Los movimientos que faltan para que el libro diga lo que corresponde. Vacío = ya lo dice. */
fun postings(operationId: UUID, rating: Rating, posted: List<RevenueLine>, today: LocalDate, now: Instant, by: String): List<RevenueLine> {
    val before = posted.filter { it.ruleKey != null && (it.kind.automatic || it.kind == LineKind.CREDIT) }.groupBy { it.contractId to it.ruleKey!! }
    val due = rating.targets.associateBy { it.contractId to it.rule.key }
    return (due.keys + before.keys).mapNotNull { key ->
        val target = due[key]
        val lines = before[key].orEmpty()
        val credited = lines.filter { it.kind == LineKind.CREDIT }.sumOf { it.amount }
        val balance = lines.sumOf { it.amount }
        val wanted = if (target == null || target.reversedOn != null) BigDecimal.ZERO else if (target.amount.signum() > 0) (target.amount + credited).max(BigDecimal.ZERO) else target.amount
        val first = lines.firstOrNull()
        // Lo que se cumplió y se anuló antes de anotarse no deja nada que cobrar.
        val difference = wanted - balance
        if (difference.signum() == 0) return@mapNotNull null
        val name = target?.rule?.name ?: first!!.concept
        when {
            first == null -> RevenueLine(
                UUID.randomUUID(), target!!.contractId, target.version, key.second, operationId, if (target.rule.kind == RuleKind.PENALTY) LineKind.PENALTY else LineKind.CHARGE, name, difference.setScale(2), target.on,
                target.knownAt.takeIf { target.requiresReconciliation }, now, by,
            )
            else -> RevenueLine(
                UUID.randomUUID(), first.contractId, target?.version ?: first.contractVersion, key.second, operationId, if (wanted.signum() == 0) LineKind.REVERSAL else LineKind.CORRECTION, name, difference.setScale(2),
                target?.reversedOn ?: today, first.waitsSince, now, by,
            )
        }
    }
}

/** Lo que una operación suma por un concepto en un lote, ya descontado lo anulado. */
data class NetCharge(val operationId: UUID, val ruleKey: String, val amount: BigDecimal)
data class Bonus(val rule: BillingRule, val operations: Int, val amount: BigDecimal)

/** Las bonificaciones que gana un lote. Una operación cuenta una vez, y solo si le queda algo por cobrar. */
fun bonuses(plan: ContractPlan, charges: List<NetCharge>): List<Bonus> {
    val kept = plan.rules.filter { it.kind == RuleKind.CHARGE }.map { it.key }.toSet()
    return plan.rules.filter { it.kind == RuleKind.BONUS }.mapNotNull { rule ->
        val counted = charges.filter { it.ruleKey in rule.counts.ifEmpty { kept } }.groupBy { it.operationId }.mapValues { (_, own) -> own.sumOf { it.amount } }.filterValues { it.signum() > 0 }
        val amount = rule.price(BigDecimal(counted.size), counted.values.sumOf { it })
        if (counted.isEmpty() || amount.signum() == 0) null else Bonus(rule, counted.size, amount)
    }
}
