package org.stuvvion.cx.backoffice.application

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.backoffice.domain.MatchResult
import org.stuvvion.cx.backoffice.domain.ReconciledItem
import org.stuvvion.cx.backoffice.domain.Reconciliation
import org.stuvvion.cx.backoffice.domain.SoldSide
import org.stuvvion.cx.backoffice.domain.reconcile
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.growth.api.Sales
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.csvLine
import org.stuvvion.cx.shared.domain.requiredText

/** Ventas de un periodo frente a lo que reportó el banco. Nadie corrige aquí una venta ni una operación: se explica cada diferencia y se cierra. */
class ReconciliationService(
    private val repository: ReconciliationRepository, private val sales: Sales, private val institutions: Institutions, private val region: RegionalPolicy, private val locks: Locks, private val gate: AccessGate, private val journal: BackofficeJournal,
    private val tx: TenantTransaction, private val clock: Clock,
) : LockTarget {
    /** El banco ve solo las cerradas. */
    suspend fun all(caller: Caller): List<ReconciliationView> = viewing(caller) { reach -> repository.all(caller.tenantId, reach, 200).map { it.shownTo(reach) } }

    suspend fun items(caller: Caller, id: UUID, result: MatchResult?, after: UUID?, limit: Int): List<ReconciledItem> = viewing(caller) { reach ->
        visible(caller, reach, id)
        repository.items(caller.tenantId, id, result, after, limit.coerceIn(1, 200)).map { it.shownTo(reach) }
    }

    suspend fun create(caller: Caller, institutionId: UUID?, first: LocalDate, last: LocalDate): ReconciliationView = gate.allow(caller, Permission.BACKOFFICE_RECONCILE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        if (last < first || ChronoUnit.DAYS.between(first, last) > 366) throw InvalidInputException("El periodo va de un día a un año.")
        if (last > clock.instant().atZone(zone()).toLocalDate()) throw InvalidInputException("El periodo no puede terminar en el futuro.")
        val reconciliation = Reconciliation(UUID.randomUUID(), institutionId, first, last, clock.instant(), actor.email, null, null, null, 1)
        repository.insert(caller.tenantId, reconciliation)
        calculate(caller, reconciliation)
        journal.record(caller, actor, "reconciliation.created", TYPE, reconciliation.id, null, mapOf("institutionId" to institutionId, "firstDay" to first.toString(), "lastDay" to last.toString()))
        repository.find(caller.tenantId, reconciliation.id)!!
    }

    /** Vuelve a comparar con lo que hay ahora. Lo ya explicado se conserva si el resultado es el mismo. */
    suspend fun recalculate(caller: Caller, id: UUID): ReconciliationView = open(caller, id) { _, reconciliation ->
        calculate(caller, reconciliation)
        repository.update(caller.tenantId, reconciliation.copy(calculatedAt = clock.instant()))
    }

    /** Quita una conciliación abierta por error. Las cerradas se conservan siempre. */
    suspend fun discard(caller: Caller, id: UUID) = gate.allow(caller, Permission.BACKOFFICE_RECONCILE) { actor ->
        val r = lockedOpen(caller, actor, id)
        repository.delete(caller.tenantId, id)
        journal.record(caller, actor, "reconciliation.discarded", TYPE, id, mapOf("institutionId" to r.institutionId, "firstDay" to r.firstDay.toString(), "lastDay" to r.lastDay.toString()), null)
    }

    suspend fun explain(caller: Caller, id: UUID, key: UUID, text: String): ReconciliationView = open(caller, id) { actor, _ ->
        val why = requiredText(text, "Explicación", 300)
        if (!repository.explain(caller.tenantId, id, key, why, actor.email, clock.instant())) throw NotFoundException("No existe esa diferencia.")
        journal.record(caller, actor, "reconciliation.explained", TYPE, id, null, mapOf("item" to key, "explanation" to why))
    }

    /** Desde aquí no cambia: ni la comparación ni sus explicaciones. */
    suspend fun close(caller: Caller, id: UUID, note: String, version: Long): ReconciliationView = open(caller, id) { actor, reconciliation ->
        if (reconciliation.version != version) throw ConflictException("La conciliación se volvió a calcular. Revísala antes de cerrarla.")
        val totals = repository.find(caller.tenantId, id)!!.totals
        val left = totals.sumOf { it.unexplained }
        if (left > 0) throw ConflictException("Faltan $left diferencia(s) por explicar.")
        val why = requiredText(note, "Observación", 300)
        repository.update(caller.tenantId, reconciliation.copy(note = why, closedAt = clock.instant(), closedBy = actor.email))
        journal.record(caller, actor, "reconciliation.closed", TYPE, id, null, mapOf("note" to why, "totals" to totals.associate { it.result.name to it.count }))
    }

    /** El detalle completo, en CSV. */
    suspend fun report(caller: Caller, id: UUID): Pair<String, Flow<String>> {
        val (view, reach) = viewing(caller) { reach -> visible(caller, reach, id) to reach }
        val r = view.reconciliation
        return "conciliacion-${r.firstDay}-${r.lastDay}.csv" to flow {
            emit("\uFEFF" + csvLine(listOf("Operación", "Resultado", "Vendido", "Reportado por el banco", "Detalle", "Explicación")))
            var last: UUID? = null
            while (true) {
                val page = tx.inTenant(caller.tenantId) { repository.items(caller.tenantId, id, null, last, 1000) }
                if (page.isEmpty()) break
                emit(page.map { it.shownTo(reach) }.joinToString("") { csvLine(listOf(it.reference, it.result.label(), it.saleAmount?.toPlainString(), it.bankAmount?.toPlainString(), it.detail, it.explanation)) })
                last = page.last().key
            }
        }
    }

    // ---- interno ----
    private suspend fun calculate(caller: Caller, r: Reconciliation) {
        val zone = zone()
        val sold = sales.between(caller.tenantId, r.institutionId, r.firstDay.atStartOfDay(zone).toInstant(), r.lastDay.plusDays(1).atStartOfDay(zone).toInstant(), MAX + 1)
        val bank = repository.bankSide(caller.tenantId, r.institutionId, sold.map { it.id }.toSet(), sold.mapNotNull { it.reference }.toSet(), r.firstDay, r.lastDay, MAX + 1)
        if (sold.size > MAX || bank.size > MAX) throw InvalidInputException("El periodo tiene más de $MAX ventas u operaciones. Elige uno más corto.")
        repository.replaceItems(caller.tenantId, r.id, reconcile(sold.map { SoldSide(it.id, it.reference, it.amount, it.cancelled) }, bank))
    }

    private suspend fun open(caller: Caller, id: UUID, change: suspend (Actor, Reconciliation) -> Unit): ReconciliationView = gate.allow(caller, Permission.BACKOFFICE_RECONCILE) { actor ->
        change(actor, lockedOpen(caller, actor, id))
        repository.find(caller.tenantId, id)!!
    }

    private suspend fun lockedOpen(caller: Caller, actor: Actor, id: UUID): Reconciliation {
        locks.requireFree(caller, actor, TYPE, id)
        val reconciliation = repository.lock(caller.tenantId, id)?.takeIf { Reach.of(actor, institutions.scope(caller, actor)).sees(it.institutionId) } ?: throw notFound()
        if (reconciliation.closedAt != null) throw ConflictException("La conciliación ya está cerrada.")
        return reconciliation
    }

    override val lockKind get() = LockKind.RECONCILIATION
    override val lockType get() = TYPE
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.BACKOFFICE_RECONCILE)
        return visible(caller, Reach.of(actor, institutions.scope(caller, actor)), lockId(id)).reconciliation.let { Lockable(it.id.toString(), "Conciliación del ${it.firstDay} al ${it.lastDay}") }
    }

    private suspend fun visible(caller: Caller, reach: Reach, id: UUID): ReconciliationView =
        repository.find(caller.tenantId, id)?.takeIf { reach.sees(it.reconciliation.institutionId) && (reach.staff || it.reconciliation.closedAt != null) } ?: throw notFound()

    private suspend fun <T> viewing(caller: Caller, action: suspend (Reach) -> T): T =
        gate.allowAny(caller, Reach.STAFF + Permission.BANK_PORTAL) { actor -> action(Reach.of(actor, institutions.scope(caller, actor))) }

    private suspend fun zone() = ZoneId.of(region.timezone())

    private companion object {
        const val TYPE = "reconciliation"
        const val MAX = 50_000
        fun notFound() = NotFoundException("No existe esa conciliación.")
        /** El banco lee las explicaciones y la observación; quién del equipo las escribió, no. */
        fun ReconciliationView.shownTo(reach: Reach) = if (reach.staff) this else copy(reconciliation = reconciliation.copy(createdBy = "", closedBy = null))
        fun ReconciledItem.shownTo(reach: Reach) = if (reach.staff) this else copy(explainedBy = null)
    }
}

private fun MatchResult.label() = when (this) {
    MatchResult.MATCHED -> "Coincide"; MatchResult.PENDING -> "En curso"; MatchResult.NOT_REPORTED -> "El banco no la reportó"; MatchResult.NOT_SOLD -> "Sin venta"
    MatchResult.AMOUNT_DIFFERS -> "Monto distinto"; MatchResult.STATUS_DIFFERS -> "Estado contradictorio"
}
