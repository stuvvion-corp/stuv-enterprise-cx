package org.stuvvion.cx.backoffice.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** PENDING: coinciden, pero el banco todavía no la resuelve. [differs] = alguien tiene que explicarlo antes de cerrar. */
enum class MatchResult(val differs: Boolean) { MATCHED(false), PENDING(false), NOT_REPORTED(true), NOT_SOLD(true), AMOUNT_DIFFERS(true), STATUS_DIFFERS(true) }

data class Reconciliation(
    val id: UUID, val institutionId: UUID?, val firstDay: LocalDate, val lastDay: LocalDate, val calculatedAt: Instant, val createdBy: String, val note: String?, val closedAt: Instant?, val closedBy: String?, val version: Long,
)

data class SoldSide(val id: UUID, val reference: String?, val amount: BigDecimal, val cancelled: Boolean)
/** [commercial] null = el banco no dijo ningún estado que se reconozca. */
data class BankSide(val id: UUID, val saleId: UUID?, val reference: String, val amount: BigDecimal?, val status: String?, val commercial: Commercial?)

data class ReconciledItem(
    val key: UUID, val result: MatchResult, val reference: String?, val saleId: UUID?, val operationId: UUID?, val saleAmount: BigDecimal?, val bankAmount: BigDecimal?, val detail: String?,
    val explanation: String? = null, val explainedBy: String? = null, val explainedAt: Instant? = null,
)

/** Compara cada venta con su operación. Una venta anulada que el banco nunca reportó no tiene nada que conciliar. */
fun reconcile(sales: List<SoldSide>, bank: List<BankSide>): List<ReconciledItem> {
    val bySale = bank.filter { it.saleId != null }.associateBy { it.saleId }
    val byReference = bank.filter { it.saleId == null }.associateBy { it.reference }
    val used = HashSet<UUID>()
    val sold = sales.mapNotNull { sale ->
        val operation = bySale[sale.id] ?: sale.reference?.let(byReference::get)
        if (operation == null) {
            return@mapNotNull if (sale.cancelled) null else ReconciledItem(sale.id, MatchResult.NOT_REPORTED, sale.reference, sale.id, null, sale.amount, null, if (sale.reference == null) "La venta no tiene número de operación" else "El banco no la ha reportado")
        }
        used += operation.id
        compare(sale, operation)
    }
    val unsold = bank.filter { it.saleId == null && it.id !in used }.map { ReconciledItem(it.id, MatchResult.NOT_SOLD, it.reference, null, it.id, null, it.amount, "No hay una venta con ese número de operación") }
    return sold + unsold
}

private fun compare(sale: SoldSide, bank: BankSide): ReconciledItem {
    val status = bank.status ?: "sin estado"
    val conflict = when {
        sale.cancelled && bank.commercial != Commercial.LOST -> "La venta está anulada y el banco la tiene en «$status»"
        !sale.cancelled && bank.commercial == Commercial.LOST -> "La venta sigue vigente y el banco la tiene en «$status»"
        else -> null
    }
    val amounts = if (bank.amount != null && bank.amount.compareTo(sale.amount) != 0) "Se vendió por ${sale.amount.toPlainString()} y el banco reporta ${bank.amount.toPlainString()}" else null
    val result = when {
        conflict != null -> MatchResult.STATUS_DIFFERS
        amounts != null -> MatchResult.AMOUNT_DIFFERS
        bank.commercial == Commercial.WON || sale.cancelled -> MatchResult.MATCHED
        else -> MatchResult.PENDING
    }
    val detail = listOfNotNull(conflict, amounts).joinToString(". ").ifEmpty { if (result == MatchResult.PENDING) "En el banco: $status" else null }
    return ReconciledItem(sale.id, result, sale.reference ?: bank.reference, sale.id, bank.id, sale.amount, bank.amount, detail)
}
