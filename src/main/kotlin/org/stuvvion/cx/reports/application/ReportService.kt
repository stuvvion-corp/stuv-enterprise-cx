package org.stuvvion.cx.reports.application

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.reports.domain.ReportField
import org.stuvvion.cx.reports.domain.ReportPlan
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.csvLine
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Fuente de un reporte. [permission] es el mismo que hace falta para ver esos datos en su pantalla. */
data class Dataset(val key: String, val label: String, val permission: Permission, val fields: List<ReportField>)
data class SavedReport(val id: UUID, val ownerId: UUID, val owner: String, val name: String, val shared: Boolean, val plan: ReportPlan, val createdAt: Instant, val version: Long)
data class ReportDraft(val name: String, val shared: Boolean = false, val plan: ReportPlan)
/** [more] = había más filas que el límite. */
data class ReportResult(val columns: List<ReportField>, val rows: List<List<Any?>>, val more: Boolean)

interface ReportRepository {
    val datasets: List<Dataset>
    /** Propios y compartidos. */
    suspend fun visible(tenantId: UUID, memberId: UUID): List<SavedReport>
    suspend fun insert(tenantId: UUID, report: SavedReport)
    suspend fun update(tenantId: UUID, report: SavedReport): Boolean
    suspend fun delete(tenantId: UUID, id: UUID)
    /** [plan] ya comprobado. */
    suspend fun run(tenantId: UUID, plan: ReportPlan, scope: InstitutionScope, zone: ZoneId, today: LocalDate, limit: Int): List<List<Any?>>
}

/** Reportes que arma cada persona con los datos que ya puede ver. No incluyen documentos de identidad, cuentas ni datos de contacto. */
class ReportService(private val reports: ReportRepository, private val institutions: Institutions, private val region: RegionalPolicy, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock) {
    private val sources = reports.datasets.associateBy { it.key }
    private val readers = reports.datasets.map { it.permission }.toSet()

    suspend fun datasets(caller: Caller): List<Dataset> = gate.allowAny(caller, readers) { actor -> reports.datasets.filter { it.permission in actor.permissions } }

    suspend fun all(caller: Caller): List<SavedReport> = gate.allowAny(caller, readers) { actor -> reports.visible(caller.tenantId, actor.memberId).filter { sources[it.plan.dataset]?.permission in actor.permissions } }

    suspend fun create(caller: Caller, draft: ReportDraft): SavedReport = gate.allowAny(caller, readers) { actor ->
        val report = SavedReport(UUID.randomUUID(), actor.memberId, actor.displayName, requiredText(draft.name, "Nombre", 80), draft.shared, checked(actor, draft.plan), clock.instant(), 1)
        reports.insert(caller.tenantId, report)
        record(caller, actor, "report.created", report)
        report
    }

    suspend fun update(caller: Caller, id: UUID, draft: ReportDraft, version: Long): SavedReport = gate.allowAny(caller, readers) { actor ->
        val report = mine(caller, actor, id).copy(name = requiredText(draft.name, "Nombre", 80), shared = draft.shared, plan = checked(actor, draft.plan), version = version)
        if (!reports.update(caller.tenantId, report)) throw staleVersion()
        record(caller, actor, "report.updated", report)
        report.copy(version = version + 1)
    }

    suspend fun delete(caller: Caller, id: UUID) = gate.allowAny(caller, readers) { actor ->
        val report = mine(caller, actor, id)
        reports.delete(caller.tenantId, id)
        record(caller, actor, "report.deleted", report)
    }

    suspend fun run(caller: Caller, plan: ReportPlan): ReportResult = gate.allowAny(caller, readers) { actor -> run(caller, actor, plan, SCREEN) }

    /** Queda en la auditoría: saca datos de CX. */
    suspend fun export(caller: Caller, plan: ReportPlan): String = gate.allowAny(caller, readers) { actor ->
        val result = run(caller, actor, plan, EXPORT)
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "report.exported", "report", plan.dataset, null, mapOf("columns" to result.columns.map { it.label }, "rows" to result.rows.size)))
        buildString {
            append('\uFEFF').append(csvLine(result.columns.map { it.label }))
            result.rows.forEach { append(csvLine(it)) }
            if (result.more) append(csvLine(listOf("Hay más filas. El archivo admite $EXPORT.")))
        }
    }

    private suspend fun run(caller: Caller, actor: Actor, plan: ReportPlan, limit: Int): ReportResult {
        val valid = checked(actor, plan)
        val zone = ZoneId.of(region.timezone())
        val rows = reports.run(caller.tenantId, valid, institutions.scope(caller, actor), zone, LocalDate.ofInstant(clock.instant(), zone), limit + 1)
        return ReportResult(valid.headers(sources.getValue(valid.dataset).fields), rows.take(limit), rows.size > limit)
    }

    private fun checked(actor: Actor, plan: ReportPlan): ReportPlan {
        val source = sources[plan.dataset] ?: throw InvalidInputException("No existen esos datos.")
        if (source.permission !in actor.permissions) throw ForbiddenOperationException("Te falta el permiso «${source.permission.description}».")
        return plan.checked(source.fields)
    }

    private suspend fun mine(caller: Caller, actor: Actor, id: UUID): SavedReport {
        val report = reports.visible(caller.tenantId, actor.memberId).find { it.id == id } ?: throw NotFoundException("No existe ese reporte.")
        if (report.ownerId != actor.memberId) throw ForbiddenOperationException("Solo lo cambia quien lo creó. Guárdalo con otro nombre.")
        return report
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, report: SavedReport) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "report", report.id.toString(), null, mapOf("name" to report.name, "dataset" to report.plan.dataset, "shared" to report.shared)))

    private companion object {
        const val SCREEN = 500
        const val EXPORT = 50_000
    }
}
