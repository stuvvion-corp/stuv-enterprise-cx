package org.stuvvion.cx.revenue.application

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.stuvvion.cx.backoffice.api.OperationHistories
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.revenue.domain.ContractTerms
import org.stuvvion.cx.revenue.domain.LineKind
import org.stuvvion.cx.revenue.domain.Obstacle
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.revenue.domain.postings
import org.stuvvion.cx.revenue.domain.rate
import org.stuvvion.cx.shared.application.TenantTransaction

/** Evalúa cada operación que cambió y anota en el libro lo que falte. Repetirlo no añade nada. */
class RatingService(
    private val ledger: LedgerRepository, private val contracts: ContractRepository, private val histories: OperationHistories, private val region: RegionalPolicy, private val journal: RevenueJournal,
    private val tx: TenantTransaction, private val clock: Clock,
) : EventConsumer {
    /** Cada grupo en su transacción: el fallo de un espacio no detiene a los demás. */
    suspend fun drain() {
        var failure: Exception? = null
        for (tenant in ledger.tenantsWithUnrated()) try {
            var rounds = 0
            while (rounds++ < MAX_ROUNDS && tx.inTenant(tenant) { rateNext(tenant) } == BATCH) Unit
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        failure?.let { throw it }
    }

    private suspend fun rateNext(tenantId: UUID): Int {
        if (!ledger.tryLock(tenantId)) return 0
        val ids = ledger.takeUnrated(tenantId, BATCH)
        if (ids.isEmpty()) return 0
        val terms = contracts.published(tenantId)
        val results = compare(tenantId, ids, terms)
        ledger.append(tenantId, results.flatMap { it.lines })
        ledger.saveRatings(tenantId, results.associate { it.operationId to it.obstacle }, clock.instant())
        for (r in results) {
            tell(tenantId, r, "BillingEligibilityGranted", r.lines.filter { it.kind == LineKind.CHARGE })
            tell(tenantId, r, "RevenueReversed", r.lines.filter { it.kind == LineKind.REVERSAL })
        }
        return ids.size
    }

    private suspend fun tell(tenantId: UUID, result: Compared, type: String, lines: List<RevenueLine>) {
        if (lines.isEmpty()) return
        journal.publish(
            tenantId, type, result.operationId, result.institutionId, result.customerId, SYSTEM, "evaluacion-${result.operationId}",
            mapOf("reference" to result.reference, "product" to result.product, "concept" to lines.joinToString { it.concept }, "amount" to lines.sumOf { it.amount }.toPlainString()),
        )
    }

    internal class Compared(val operationId: UUID, val institutionId: UUID?, val customerId: UUID?, val reference: String, val product: String?, val obstacle: Obstacle?, val lines: List<RevenueLine>)

    /** Lo que falta anotar con esas condiciones. No escribe nada. */
    internal suspend fun compare(tenantId: UUID, ids: Set<UUID>, terms: List<ContractTerms>): List<Compared> {
        val posted = ledger.posted(tenantId, ids).groupBy { it.operationId }
        val today = today()
        return histories.of(tenantId, ids).map { operation ->
            val rating = rate(operation, terms)
            Compared(operation.id, operation.institutionId, operation.customerId, operation.reference, operation.product, rating.obstacle, postings(operation.id, rating, posted[operation.id].orEmpty(), today, clock.instant(), SYSTEM))
        }
    }

    internal suspend fun today(): LocalDate = clock.instant().atZone(ZoneId.of(region.timezone())).toLocalDate()

    // ---- ventas ----
    override val name = "revenue.sales"
    override val types = setOf("SaleCancelled")

    /** Anular una venta no cambia la operación, pero sí lo que se puede cobrar. */
    override suspend fun handle(event: DomainEvent) = ledger.queueSale(event.tenantId, event.entityId)

    private companion object {
        const val BATCH = 100
        const val MAX_ROUNDS = 50
    }
}
