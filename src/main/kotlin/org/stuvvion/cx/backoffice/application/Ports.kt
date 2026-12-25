package org.stuvvion.cx.backoffice.application

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.backoffice.domain.BankOperation
import org.stuvvion.cx.backoffice.domain.BankSide
import org.stuvvion.cx.backoffice.domain.BankStatus
import org.stuvvion.cx.backoffice.domain.CaseEntry
import org.stuvvion.cx.backoffice.domain.Delivery
import org.stuvvion.cx.backoffice.domain.ExceptionKind
import org.stuvvion.cx.backoffice.domain.MatchResult
import org.stuvvion.cx.backoffice.domain.OperationEvent
import org.stuvvion.cx.backoffice.domain.OperationException
import org.stuvvion.cx.backoffice.domain.OperationStatus
import org.stuvvion.cx.backoffice.domain.ReconciledItem
import org.stuvvion.cx.backoffice.domain.Reconciliation
import org.stuvvion.cx.backoffice.domain.ServiceCase
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.operations.api.TaskRef
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Lo que una persona alcanza a ver. [staff] = es del equipo: también ve lo propio del espacio y lo interno, que quien entra por el portal bancario nunca ve. */
data class Reach(val staff: Boolean, val scope: InstitutionScope) {
    fun sees(institutionId: UUID?) = if (institutionId == null) staff else scope.sees(institutionId)

    companion object {
        val STAFF = setOf(Permission.BACKOFFICE_READ, Permission.BACKOFFICE_OPERATE, Permission.BACKOFFICE_STATUSES, Permission.BACKOFFICE_RECONCILE)
        fun of(actor: Actor, scope: InstitutionScope) = Reach(actor.permissions.any { it in STAFF }, scope)
    }
}

data class OperationView(val operation: BankOperation, val status: String?, val customerName: String?, val institutionName: String?, val openExceptions: Int)
data class OperationFilter(val search: String? = null, val statusId: UUID? = null, val institutionId: UUID? = null, val customers: Set<UUID>? = null, val waiting: Boolean = false, val exceptions: Boolean = false)
/** [exceptions] y [tasks] van vacías para quien entra por el portal. */
data class OperationDetail(val view: OperationView, val events: List<EventView>, val deliveries: List<Delivery>, val exceptions: List<OperationException>, val tasks: List<TaskRef>)
data class EventView(val event: OperationEvent, val status: String?)

data class BankStatusView(val status: BankStatus, val institutionName: String?, val waiting: Long)
data class ExceptionView(val exception: OperationException, val reference: String, val customerName: String?, val institutionName: String?)
data class DeliveryView(val delivery: Delivery, val reference: String, val product: String?, val customerName: String?)
data class CaseView(val case: ServiceCase, val customerName: String, val operationReference: String?)
data class CaseDetail(val view: CaseView, val entries: List<CaseEntry>, val tasks: List<TaskRef>)

data class ResultTotals(val result: MatchResult, val count: Long, val sold: BigDecimal, val reported: BigDecimal, val unexplained: Long)
data class ReconciliationView(val reconciliation: Reconciliation, val institutionName: String?, val totals: List<ResultTotals>)

data class StatusTotal(val statusId: UUID?, val name: String?, val count: Long)
data class BackofficeSummary(val statuses: List<StatusTotal>, val waiting: Long, val exceptions: Long, val deliveriesToday: Long, val deliveriesLate: Long, val openCases: Long)

interface StatusRepository {
    suspend fun all(tenantId: UUID): List<OperationStatus>
    suspend fun insert(tenantId: UUID, status: OperationStatus)
    suspend fun update(tenantId: UUID, status: OperationStatus): Boolean
    suspend fun bankStatuses(tenantId: UUID, scope: InstitutionScope): List<BankStatusView>
    suspend fun bankStatus(tenantId: UUID, id: UUID): BankStatus?
    suspend fun bankStatus(tenantId: UUID, institutionId: UUID?, code: String): BankStatus?
    /** false si otro archivo la registró a la vez. */
    suspend fun insert(tenantId: UUID, status: BankStatus): Boolean
    suspend fun update(tenantId: UUID, status: BankStatus): Boolean
}

interface OperationRepository {
    suspend fun page(tenantId: UUID, reach: Reach, filter: OperationFilter, after: UUID?, limit: Int): List<OperationView>
    suspend fun find(tenantId: UUID, id: UUID): OperationView?
    suspend fun lock(tenantId: UUID, id: UUID): BankOperation?
    suspend fun lock(tenantId: UUID, institutionId: UUID?, reference: String): BankOperation?
    /** false si otro archivo la registró a la vez. */
    suspend fun insert(tenantId: UUID, operation: BankOperation): Boolean
    /** Se llama con la fila bloqueada. */
    suspend fun update(tenantId: UUID, operation: BankOperation, at: Instant)
    suspend fun saleTaken(tenantId: UUID, saleId: UUID): Boolean
    suspend fun append(tenantId: UUID, operationId: UUID, event: OperationEvent)
    suspend fun events(tenantId: UUID, operationId: UUID): List<EventView>
    /** Las que esperaban una equivalencia que ya se decidió, con el estado que les toca. Bloquea las que devuelve. */
    suspend fun lockDecided(tenantId: UUID, limit: Int): List<Pair<BankOperation, BankStatus>>
    /** Se consulta fuera de un tenant. */
    suspend fun tenantsWithDecided(): List<UUID>

    suspend fun exceptions(tenantId: UUID, scope: InstitutionScope, limit: Int): List<ExceptionView>
    suspend fun exceptionsOf(tenantId: UUID, operationId: UUID): List<OperationException>
    suspend fun exception(tenantId: UUID, id: UUID): OperationException?
    /** La última de ese tipo, abierta o no. */
    suspend fun lastException(tenantId: UUID, operationId: UUID, kind: ExceptionKind): OperationException?
    suspend fun insert(tenantId: UUID, exception: OperationException)
    suspend fun update(tenantId: UUID, exception: OperationException)

    suspend fun summary(tenantId: UUID, scope: InstitutionScope, today: LocalDate): BackofficeSummary
}

interface DeliveryRepository {
    /** Las abiertas y las previstas desde [from], por fecha. */
    suspend fun agenda(tenantId: UUID, scope: InstitutionScope, open: Boolean, from: LocalDate?, to: LocalDate?, limit: Int): List<DeliveryView>
    suspend fun of(tenantId: UUID, operationId: UUID): List<Delivery>
    suspend fun find(tenantId: UUID, id: UUID): Delivery?
    suspend fun insert(tenantId: UUID, delivery: Delivery)
    suspend fun update(tenantId: UUID, delivery: Delivery): Boolean
}

data class CaseFilter(val open: Boolean? = null, val customers: Set<UUID>? = null, val operationId: UUID? = null, val search: String? = null)

interface CaseRepository {
    suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: CaseFilter, after: UUID?, limit: Int): List<CaseView>
    suspend fun find(tenantId: UUID, id: UUID): CaseView?
    suspend fun lock(tenantId: UUID, id: UUID): ServiceCase?
    /** El siguiente número de caso del espacio. Lo reserva hasta el final de la transacción. */
    suspend fun nextNumber(tenantId: UUID): Long
    suspend fun insert(tenantId: UUID, case: ServiceCase)
    suspend fun update(tenantId: UUID, case: ServiceCase)
    suspend fun append(tenantId: UUID, caseId: UUID, text: String, at: Instant, actor: String)
    suspend fun entries(tenantId: UUID, caseId: UUID): List<CaseEntry>
}

interface ReconciliationRepository {
    suspend fun all(tenantId: UUID, reach: Reach, limit: Int): List<ReconciliationView>
    suspend fun find(tenantId: UUID, id: UUID): ReconciliationView?
    suspend fun lock(tenantId: UUID, id: UUID): Reconciliation?
    /** Con su detalle. La base lo impide si está cerrada. */
    suspend fun delete(tenantId: UUID, id: UUID)
    suspend fun insert(tenantId: UUID, reconciliation: Reconciliation)
    suspend fun update(tenantId: UUID, reconciliation: Reconciliation)
    /** Sustituye el detalle; conserva las explicaciones de lo que sigue dando el mismo resultado. */
    suspend fun replaceItems(tenantId: UUID, id: UUID, items: List<ReconciledItem>)
    /** [after] es la clave de la última ya vista. */
    suspend fun items(tenantId: UUID, id: UUID, result: MatchResult?, after: UUID?, limit: Int): List<ReconciledItem>
    suspend fun explain(tenantId: UUID, id: UUID, key: UUID, text: String, by: String, at: Instant): Boolean
    /** Las operaciones de esas ventas y las que llegaron en el periodo sin venta; como mucho [limit]. */
    suspend fun bankSide(tenantId: UUID, institutionId: UUID?, saleIds: Set<UUID>, references: Set<String>, first: LocalDate, last: LocalDate, limit: Int): List<BankSide>
}
