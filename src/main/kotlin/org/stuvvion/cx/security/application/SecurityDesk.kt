package org.stuvvion.cx.security.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditSignals
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.operations.api.WorkCalendar
import org.stuvvion.cx.security.api.AlertSeverity
import org.stuvvion.cx.security.api.Alerts
import org.stuvvion.cx.security.domain.Incident
import org.stuvvion.cx.security.domain.IncidentEntry
import org.stuvvion.cx.security.domain.IncidentPlan
import org.stuvvion.cx.security.domain.IncidentStatus
import org.stuvvion.cx.security.domain.NoticeDeadlines
import org.stuvvion.cx.security.domain.SecurityAlert
import org.stuvvion.cx.security.domain.closingNote
import org.stuvvion.cx.security.domain.incidentNote
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

interface SecurityRepository {
    suspend fun raise(tenantId: UUID, alert: SecurityAlert)
    suspend fun alerts(tenantId: UUID, open: Boolean, limit: Int): List<SecurityAlert>
    suspend fun alert(tenantId: UUID, id: UUID): SecurityAlert?
    /** false si ya estaba cerrada. */
    suspend fun close(tenantId: UUID, id: UUID, by: String, at: Instant, note: String?, incidentId: UUID?): Boolean

    /** Asigna el número siguiente del espacio. */
    suspend fun insert(tenantId: UUID, incident: Incident): Incident
    suspend fun incident(tenantId: UUID, id: UUID): Incident?
    suspend fun incidents(tenantId: UUID, limit: Int): List<Incident>
    suspend fun update(tenantId: UUID, incident: Incident): Boolean
    suspend fun append(tenantId: UUID, incidentId: UUID, entry: IncidentEntry)
    suspend fun entries(tenantId: UUID, incidentId: UUID): List<IncidentEntry>
}

class AlertRecorder(private val repository: SecurityRepository, private val clock: Clock) : Alerts {
    override suspend fun raise(tenantId: UUID, kind: String, subject: String, severity: AlertSeverity, title: String, detail: String?) {
        val now = clock.instant()
        repository.raise(tenantId, SecurityAlert(UUID.randomUUID(), kind, subject, severity, title, detail, now, now, 1))
    }
}

/** Busca señales en la auditoría de todos los espacios. */
class SecurityWatch(private val signals: AuditSignals, private val alerts: Alerts, private val tx: TenantTransaction, private val clock: Clock) {
    suspend fun look() {
        for (d in signals.frequentDenials(clock.instant() - WINDOW, THRESHOLD)) tx.inTenant(d.tenantId) {
            alerts.raise(d.tenantId, "access.probing", d.actorId.toString(), AlertSeverity.WARNING, "Muchos intentos sin permiso", "${d.actorEmail} acumuló ${d.times} rechazos en ${WINDOW.toMinutes()} minutos.")
        }
    }

    private companion object {
        val WINDOW: Duration = Duration.ofMinutes(10)
        const val THRESHOLD = 20
    }
}

data class IncidentView(val incident: Incident, val deadlines: NoticeDeadlines)
data class IncidentDetail(val incident: Incident, val deadlines: NoticeDeadlines, val entries: List<IncidentEntry>)

/** Alertas e incidentes: qué pasó, qué se hizo, a quién hay que avisar y hasta cuándo. */
class SecurityDesk(
    private val repository: SecurityRepository, private val directory: Directory, private val calendar: WorkCalendar, private val region: RegionalPolicy, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun alerts(caller: Caller, open: Boolean, limit: Int): List<SecurityAlert> = gate.allow(caller, Permission.SECURITY_READ) { repository.alerts(caller.tenantId, open, limit.coerceIn(1, 200)) }

    suspend fun closeAlert(caller: Caller, id: UUID, note: String?): SecurityAlert = gate.allow(caller, Permission.INCIDENTS_MANAGE) { actor ->
        close(caller, actor, id, closingNote(note), null)
        repository.alert(caller.tenantId, id)!!
    }

    suspend fun incidents(caller: Caller, limit: Int): List<IncidentView> = gate.allow(caller, Permission.SECURITY_READ) {
        val zone = zone(); val holidays = calendar.closedDays(caller.tenantId)
        repository.incidents(caller.tenantId, limit.coerceIn(1, 200)).map { IncidentView(it, it.deadlines(zone, holidays)) }
    }

    suspend fun incident(caller: Caller, id: UUID): IncidentDetail = gate.allow(caller, Permission.SECURITY_READ) { detail(caller, id) }

    /** [alertIds]: las alertas que lo originaron; quedan cerradas y unidas a él. */
    suspend fun open(caller: Caller, plan: IncidentPlan, alertIds: Set<UUID>): IncidentDetail = gate.allow(caller, Permission.INCIDENTS_MANAGE) { actor ->
        val now = clock.instant()
        val incident = repository.insert(caller.tenantId, Incident(UUID.randomUUID(), 0, checked(caller, plan, now), IncidentStatus.OPEN, null, null, actor.email, now, null, null, 1))
        note(caller, actor, incident.id, "Se abrió el incidente.")
        alertIds.forEach { close(caller, actor, it, "Pasó al incidente ${incident.number}.", incident.id) }
        record(caller, actor, "incident.opened", incident, mapOf("severity" to incident.plan.severity.name, "personalData" to incident.plan.personalData, "alerts" to alertIds.map { it.toString() }))
        detail(caller, incident.id)
    }

    suspend fun update(caller: Caller, id: UUID, plan: IncidentPlan, version: Long): IncidentDetail = change(caller, id, version, "incident.updated", { "Se editaron los datos." }) { it.copy(plan = checked(caller, plan, clock.instant())) }

    /** Ya no sigue haciendo daño. */
    suspend fun contain(caller: Caller, id: UUID, text: String, version: Long): IncidentDetail = change(caller, id, version, "incident.contained", { "Contenido: ${incidentNote(text)}" }) {
        if (it.status != IncidentStatus.OPEN) throw ConflictException("El incidente ya estaba contenido.")
        it.copy(status = IncidentStatus.CONTAINED)
    }

    /** Deja constancia de un aviso hecho por fuera. CX no lo envía. */
    suspend fun notified(caller: Caller, id: UUID, authority: Instant?, people: Instant?, version: Long): IncidentDetail = change(caller, id, version, "incident.notified", { "Se registró ${listOfNotNull(authority?.let { "el aviso a la autoridad" }, people?.let { "el aviso a las personas" }).joinToString(" y ")}." }) {
        if (authority == null && people == null) throw InvalidInputException("Escribe la fecha de al menos un aviso.")
        if (!it.plan.personalData) throw ConflictException("El incidente no afectó datos personales.")
        for (at in listOfNotNull(authority, people)) if (at < it.plan.knownAt || at > clock.instant()) throw InvalidInputException("La fecha del aviso no puede ser anterior a cuando se supo, ni futura.")
        it.copy(authorityNotifiedAt = authority ?: it.authorityNotifiedAt, peopleNotifiedAt = people ?: it.peopleNotifiedAt)
    }

    suspend fun close(caller: Caller, id: UUID, rootCause: String, version: Long): IncidentDetail = change(caller, id, version, "incident.closed", { "Se cerró el incidente." }) { it.closing(rootCause, clock.instant()) }

    suspend fun annotate(caller: Caller, id: UUID, text: String): IncidentDetail = gate.allow(caller, Permission.INCIDENTS_MANAGE) { actor ->
        if (find(caller, id).status == IncidentStatus.CLOSED) throw ConflictException("El incidente ya está cerrado.")
        note(caller, actor, id, incidentNote(text))
        detail(caller, id)
    }

    private suspend fun change(caller: Caller, id: UUID, version: Long, action: String, text: () -> String, next: suspend (Incident) -> Incident): IncidentDetail = gate.allow(caller, Permission.INCIDENTS_MANAGE) { actor ->
        val before = find(caller, id)
        if (before.status == IncidentStatus.CLOSED) throw ConflictException("El incidente ya está cerrado.")
        val after = next(before)
        if (!repository.update(caller.tenantId, after.copy(version = version))) throw staleVersion()
        note(caller, actor, id, text())
        record(caller, actor, action, after, mapOf("status" to after.status.name, "severity" to after.plan.severity.name, "personalData" to after.plan.personalData, "riskToPeople" to after.plan.riskToPeople))
        detail(caller, id)
    }

    private suspend fun checked(caller: Caller, plan: IncidentPlan, now: Instant): IncidentPlan {
        if (plan.ownerId != null && !directory.canLead(caller.tenantId, plan.ownerId)) throw InvalidInputException("La persona responsable no existe o está suspendida.")
        return plan.checked(now)
    }

    private suspend fun close(caller: Caller, actor: Actor, id: UUID, note: String?, incidentId: UUID?) {
        val alert = repository.alert(caller.tenantId, id) ?: throw NotFoundException("No existe esa alerta.")
        if (!repository.close(caller.tenantId, id, actor.email, clock.instant(), note, incidentId)) throw ConflictException("La alerta ya estaba cerrada.")
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "security_alert.closed", "security_alert", id.toString(), after = mapOf("kind" to alert.kind, "note" to note)))
    }

    private suspend fun detail(caller: Caller, id: UUID): IncidentDetail = find(caller, id).let { IncidentDetail(it, it.deadlines(zone(), calendar.closedDays(caller.tenantId)), repository.entries(caller.tenantId, id)) }
    private suspend fun find(caller: Caller, id: UUID) = repository.incident(caller.tenantId, id) ?: throw NotFoundException("No existe ese incidente.")
    private suspend fun note(caller: Caller, actor: Actor, id: UUID, text: String) = repository.append(caller.tenantId, id, IncidentEntry(clock.instant(), actor.email, text))
    private suspend fun record(caller: Caller, actor: Actor, action: String, incident: Incident, after: Map<String, Any?>) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "security_incident", incident.id.toString(), after = mapOf("number" to incident.number) + after))
    private suspend fun zone() = ZoneId.of(region.timezone())
}
