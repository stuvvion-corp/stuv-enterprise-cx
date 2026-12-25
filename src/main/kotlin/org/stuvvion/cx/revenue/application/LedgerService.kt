package org.stuvvion.cx.revenue.application

import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.revenue.domain.LineKind
import org.stuvvion.cx.revenue.domain.LineStatus
import org.stuvvion.cx.revenue.domain.Obstacle
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.csvLine
import org.stuvvion.cx.shared.domain.optionalText

/** Consulta del libro de cobros. */
class LedgerService(private val ledger: LedgerRepository, private val rating: RatingService, private val institutions: Institutions, private val gate: AccessGate, private val tx: TenantTransaction) {
    suspend fun page(caller: Caller, filter: LineFilter, before: Long?, limit: Int): List<LineView> = viewing(caller) { reach ->
        ledger.page(caller.tenantId, reach, checked(filter), before, limit.coerceIn(1, 200)).map { it.shownTo(reach) }
    }

    suspend fun unbilled(caller: Caller, obstacle: Obstacle?, after: UUID?, limit: Int): List<UnbilledOperation> =
        gate.allowAny(caller, Reach.STAFF) { actor -> ledger.unbilled(caller.tenantId, institutions.scope(caller, actor), obstacle, after, limit.coerceIn(1, 200)) }

    /** El periodo limita lo que se suma por contrato; lo demás es lo que hay ahora. */
    suspend fun summary(caller: Caller, from: LocalDate?, to: LocalDate?): RevenueSummary = gate.allowAny(caller, Reach.STAFF) { actor ->
        if (from != null && to != null && to < from) throw InvalidInputException("El periodo termina antes de empezar.")
        ledger.summary(caller.tenantId, institutions.scope(caller, actor), from, to, rating.today())
    }

    /** Lo mismo que [page], entero y en CSV: sirve para llevarlo al sistema contable. */
    suspend fun report(caller: Caller, filter: LineFilter): Pair<String, Flow<String>> {
        val (reach, full) = viewing(caller) { it to checked(filter) }
        return "cobros-${today(caller)}.csv" to flow {
            emit("\uFEFF" + csvLine(listOf("Contrato", "Operación", "Producto", "Fecha", "Concepto", "Tipo", "Monto", "Estado", "Lote")))
            var last: Long? = null
            while (true) {
                val page = tx.inTenant(caller.tenantId) { ledger.page(caller.tenantId, reach, full, last, 1000) }
                if (page.isEmpty()) break
                emit(page.joinToString("") { (l, status, reference, product, code, batch) -> csvLine(listOf(code, reference, product, l.on, l.concept, l.kind.label(), l.amount, status.label(), batch)) })
                last = page.last().line.seq
            }
        }
    }

    private suspend fun today(caller: Caller) = tx.inTenant(caller.tenantId) { rating.today() }
    private fun checked(filter: LineFilter) = filter.copy(search = optionalText(filter.search, "Búsqueda", 200))
    private suspend fun <T> viewing(caller: Caller, action: suspend (Reach) -> T): T = gate.allowAny(caller, Reach.READERS) { actor -> action(Reach.of(actor, institutions.scope(caller, actor))) }
}

internal fun LineView.shownTo(reach: Reach) = if (reach.staff) this else copy(line = line.copy(by = ""))

private fun LineKind.label() = when (this) {
    LineKind.CHARGE -> "Cobro"; LineKind.PENALTY -> "Penalización"; LineKind.REVERSAL -> "Anulación"; LineKind.CORRECTION -> "Corrección"; LineKind.CREDIT -> "Crédito"; LineKind.BONUS -> "Bonificación"; LineKind.ADJUSTMENT -> "Ajuste"
}
private fun LineStatus.label() = when (this) {
    LineStatus.PENDING_RECONCILIATION -> "Falta conciliar"; LineStatus.ELIGIBLE -> "Por facturar"; LineStatus.IN_DRAFT -> "En un lote sin aprobar"; LineStatus.APPROVED -> "Aprobado"; LineStatus.INVOICED -> "Facturado"
    LineStatus.PAID -> "Pagado"; LineStatus.DISPUTED -> "Objetado"; LineStatus.VOID -> "Sin efecto"
}
