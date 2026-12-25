package org.stuvvion.cx.revenue.application

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.revenue.domain.Adjustment
import org.stuvvion.cx.revenue.domain.Batch
import org.stuvvion.cx.revenue.domain.BatchStatus
import org.stuvvion.cx.revenue.domain.Bonus
import org.stuvvion.cx.revenue.domain.Contract
import org.stuvvion.cx.revenue.domain.ContractTerms
import org.stuvvion.cx.revenue.domain.ContractVersion
import org.stuvvion.cx.revenue.domain.Dispute
import org.stuvvion.cx.revenue.domain.LineStatus
import org.stuvvion.cx.revenue.domain.NetCharge
import org.stuvvion.cx.revenue.domain.Obstacle
import org.stuvvion.cx.revenue.domain.Payment
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Lo que una persona alcanza a ver. Quien no es del equipo entra por el portal bancario: solo ve lo de su institución que ya se aprobó, y nunca quién lo hizo. */
data class Reach(val staff: Boolean, val scope: InstitutionScope) {
    fun sees(institutionId: UUID?) = if (institutionId == null) staff else scope.sees(institutionId)

    companion object {
        val STAFF = setOf(Permission.REVENUE_READ, Permission.REVENUE_CONTRACTS, Permission.REVENUE_BILL, Permission.REVENUE_APPROVE)
        val READERS = STAFF + Permission.BANK_BILLING
        fun of(actor: Actor, scope: InstitutionScope) = Reach(actor.permissions.any { it in STAFF }, scope)
    }
}

/** [current] = las condiciones que rigen hoy; [draft] = las que alguien prepara. */
data class ContractView(val contract: Contract, val institutionName: String?, val current: ContractVersion?, val draft: ContractVersion?)
data class ContractDetail(val view: ContractView, val versions: List<ContractVersion>)
/** Lo que cambiaría al publicar un borrador. [operations] = cuántas operaciones tendrían movimientos nuevos. [complete] false = la institución tiene más operaciones de las que se miraron. */
data class ContractPreview(val examined: Int, val operations: Int, val concepts: List<ConceptTotal>, val amount: BigDecimal, val complete: Boolean)
data class ConceptTotal(val concept: String, val count: Long, val amount: BigDecimal)

data class LineView(val line: RevenueLine, val status: LineStatus, val reference: String?, val product: String?, val contractCode: String, val batchNumber: Long?)
data class LineFilter(
    val status: LineStatus? = null, val contractId: UUID? = null, val batchId: UUID? = null, val operationId: UUID? = null, val search: String? = null, val from: LocalDate? = null, val to: LocalDate? = null,
)
data class UnbilledOperation(val operationId: UUID, val reference: String, val product: String?, val amount: BigDecimal?, val bankStatus: String?, val institutionName: String?, val obstacle: Obstacle)

data class BatchView(val batch: Batch, val contractCode: String, val contractName: String, val institutionName: String?, val lines: Long, val total: BigDecimal, val paid: BigDecimal, val openDisputes: Long)
/** [bonuses]: en borrador, las que se añadirían al aprobarlo. */
data class BatchDetail(val view: BatchView, val concepts: List<ConceptTotal>, val bonuses: List<Bonus>, val payments: List<Payment>)

data class AdjustmentView(val adjustment: Adjustment, val contractCode: String, val reference: String?)
data class DisputeView(val dispute: Dispute, val concept: String, val reference: String?, val batchNumber: Long?, val batchId: UUID?)

data class StatusSum(val status: LineStatus, val count: Long, val amount: BigDecimal)
data class ObstacleCount(val obstacle: Obstacle, val count: Long)
/** Por contrato, lo que ocurrió en el periodo: cobros, descuentos por anulaciones y correcciones, y el resto (bonificaciones, ajustes y créditos). */
data class ContractSum(val contractId: UUID, val code: String, val name: String, val institutionName: String?, val operations: Long, val charged: BigDecimal, val reversed: BigDecimal, val other: BigDecimal, val net: BigDecimal)
/** [pendingRating] = operaciones que CX todavía no evaluó. [overdue] = facturado, vencido y sin terminar de pagar. */
data class RevenueSummary(
    val statuses: List<StatusSum>, val obstacles: List<ObstacleCount>, val contracts: List<ContractSum>, val openDisputes: Long, val openAdjustments: Long, val overdue: BigDecimal, val pendingRating: Long,
)

interface ContractRepository {
    /** Los del portal solo tienen condiciones publicadas. */
    suspend fun all(tenantId: UUID, reach: Reach, today: LocalDate): List<ContractView>
    suspend fun find(tenantId: UUID, id: UUID): Contract?
    suspend fun versions(tenantId: UUID, id: UUID): List<ContractVersion>
    suspend fun insert(tenantId: UUID, contract: Contract)
    suspend fun update(tenantId: UUID, contract: Contract): Boolean
    suspend fun insert(tenantId: UUID, contractId: UUID, version: ContractVersion)
    /** Solo cambia un borrador. */
    suspend fun update(tenantId: UUID, contractId: UUID, version: ContractVersion)
    /** Los contratos con condiciones publicadas; null = de todas las instituciones. */
    suspend fun published(tenantId: UUID): List<ContractTerms>
}

interface LedgerRepository {
    /** Pone en fila lo que cambia el libro de un espacio, hasta el final de la transacción. */
    suspend fun lock(tenantId: UUID)
    /** false si otro lo está cambiando. */
    suspend fun tryLock(tenantId: UUID): Boolean

    /** Se consulta fuera de un tenant. */
    suspend fun tenantsWithUnrated(): List<UUID>
    /** Las saca de la cola: si la transacción falla, vuelven. */
    suspend fun takeUnrated(tenantId: UUID, limit: Int): Set<UUID>
    suspend fun queueInstitution(tenantId: UUID, institutionId: UUID?)
    suspend fun queueSale(tenantId: UUID, saleId: UUID)
    suspend fun saveRatings(tenantId: UUID, obstacles: Map<UUID, Obstacle?>, at: Instant)
    suspend fun operationsOf(tenantId: UUID, institutionId: UUID?, after: UUID?, limit: Int): List<UUID>
    /** ¿La operación es de esa institución? */
    suspend fun belongs(tenantId: UUID, operationId: UUID, institutionId: UUID?): Boolean

    suspend fun posted(tenantId: UUID, operationIds: Set<UUID>): List<RevenueLine>
    suspend fun append(tenantId: UUID, lines: List<RevenueLine>)
    suspend fun find(tenantId: UUID, id: UUID): LineView?
    suspend fun page(tenantId: UUID, reach: Reach, filter: LineFilter, before: Long?, limit: Int): List<LineView>
    suspend fun unbilled(tenantId: UUID, scope: InstitutionScope, obstacle: Obstacle?, after: UUID?, limit: Int): List<UnbilledOperation>
    suspend fun summary(tenantId: UUID, scope: InstitutionScope, from: LocalDate?, to: LocalDate?, today: LocalDate): RevenueSummary

    /** Pone en el lote lo que se puede cobrar hasta [lastDay]. Devuelve cuántos movimientos. */
    suspend fun claim(tenantId: UUID, contractId: UUID, batchId: UUID, lastDay: LocalDate): Long
    /** Devuelve al libro lo del lote: todo ([lineId] null), o ese movimiento con los demás de su operación. Las bonificaciones no vuelven. */
    suspend fun release(tenantId: UUID, batchId: UUID, lineId: UUID?): Long
    suspend fun netCharges(tenantId: UUID, batchId: UUID): List<NetCharge>
    /** Lo ya reconocido sobre ese movimiento, en negativo. */
    suspend fun credited(tenantId: UUID, lineId: UUID): BigDecimal
}

interface BillingRepository {
    suspend fun page(tenantId: UUID, reach: Reach, contractId: UUID?, status: BatchStatus?, before: Long?, limit: Int): List<BatchView>
    suspend fun find(tenantId: UUID, id: UUID): BatchView?
    suspend fun institutionOf(tenantId: UUID, contractId: UUID): UUID?
    suspend fun concepts(tenantId: UUID, id: UUID): List<ConceptTotal>
    suspend fun nextNumber(tenantId: UUID): Long
    suspend fun hasDraft(tenantId: UUID, contractId: UUID): Boolean
    suspend fun insert(tenantId: UUID, batch: Batch)
    suspend fun update(tenantId: UUID, batch: Batch): Boolean
    suspend fun invoiceTaken(tenantId: UUID, number: String): Boolean

    suspend fun payments(tenantId: UUID, batchId: UUID): List<Payment>
    suspend fun insert(tenantId: UUID, payment: Payment)
    suspend fun void(tenantId: UUID, payment: Payment)

    suspend fun adjustments(tenantId: UUID, scope: InstitutionScope, open: Boolean?, limit: Int): List<AdjustmentView>
    suspend fun adjustment(tenantId: UUID, id: UUID): Adjustment?
    suspend fun insert(tenantId: UUID, adjustment: Adjustment)
    suspend fun close(tenantId: UUID, adjustment: Adjustment)

    suspend fun disputes(tenantId: UUID, reach: Reach, open: Boolean?, batchId: UUID?, limit: Int): List<DisputeView>
    suspend fun dispute(tenantId: UUID, id: UUID): Dispute?
    suspend fun insert(tenantId: UUID, dispute: Dispute)
    suspend fun close(tenantId: UUID, dispute: Dispute)
}
