package org.stuvvion.cx.security.adapter

import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.security.api.AlertSeverity
import org.stuvvion.cx.security.application.SecurityDesk
import org.stuvvion.cx.security.application.SecurityRepository
import org.stuvvion.cx.security.application.SecurityWatch
import org.stuvvion.cx.security.domain.Incident
import org.stuvvion.cx.security.domain.IncidentEntry
import org.stuvvion.cx.security.domain.IncidentPlan
import org.stuvvion.cx.security.domain.IncidentSeverity
import org.stuvvion.cx.security.domain.IncidentStatus
import org.stuvvion.cx.security.domain.SecurityAlert
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller

@Repository
class R2dbcSecurityOperationsRepository(private val db: DatabaseClient) : SecurityRepository {
    override suspend fun raise(tenantId: UUID, alert: SecurityAlert) = db.sql(
        """INSERT INTO security_alert (id, tenant_id, kind, subject, severity, title, detail, first_at, last_at) VALUES (:id, :tenant, :kind, :subject, :severity, :title, :detail, :at, :at)
           ON CONFLICT (tenant_id, kind, subject) WHERE closed_at IS NULL DO UPDATE SET times = security_alert.times + 1, last_at = excluded.last_at, detail = excluded.detail, severity = excluded.severity""",
    ).bind("id", alert.id).bind("tenant", tenantId).bind("kind", alert.kind).bind("subject", alert.subject).bind("severity", alert.severity.name).bind("title", alert.title).bindOrNull("detail", alert.detail).bind("at", alert.firstAt.utc()).await()

    override suspend fun alerts(tenantId: UUID, open: Boolean, limit: Int): List<SecurityAlert> =
        db.sql("SELECT * FROM security_alert WHERE tenant_id = :tenant AND (NOT :open OR closed_at IS NULL) ORDER BY last_at DESC, id LIMIT :limit").bind("tenant", tenantId).bind("open", open).bind("limit", limit).map { r -> r.toAlert() }.flow().toList()

    override suspend fun alert(tenantId: UUID, id: UUID): SecurityAlert? = db.sql("SELECT * FROM security_alert WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toAlert() }.awaitSingleOrNull()

    override suspend fun close(tenantId: UUID, id: UUID, by: String, at: Instant, note: String?, incidentId: UUID?): Boolean =
        db.sql("UPDATE security_alert SET closed_at = :at, closed_by = :by, note = :note, incident_id = :incident WHERE tenant_id = :tenant AND id = :id AND closed_at IS NULL")
            .bind("at", at.utc()).bind("by", by).bindOrNull("note", note).bindOrNull("incident", incidentId).bind("tenant", tenantId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun insert(tenantId: UUID, incident: Incident): Incident {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "incident:$tenantId").fetch().awaitRowsUpdated()
        val number = db.sql(
            """INSERT INTO security_incident (id, tenant_id, number, title, description, severity, status, occurred_at, known_at, personal_data, risk_to_people, affected, owner_id, opened_by, opened_at)
               SELECT :id, :tenant, coalesce(max(number), 0) + 1, :title, :description, :severity, :status, :occurred, :known, :personal, :risk, :affected, :owner, :by, :opened FROM security_incident WHERE tenant_id = :tenant RETURNING number""",
        ).bind("id", incident.id).bind("tenant", tenantId).plan(incident.plan).bind("status", incident.status.name).bind("by", incident.openedBy).bind("opened", incident.openedAt.utc()).map { r -> r.int("number") }.awaitOne()
        return incident.copy(number = number)
    }

    override suspend fun incident(tenantId: UUID, id: UUID): Incident? = db.sql("SELECT * FROM security_incident WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toIncident() }.awaitSingleOrNull()

    override suspend fun incidents(tenantId: UUID, limit: Int): List<Incident> =
        db.sql("SELECT * FROM security_incident WHERE tenant_id = :tenant ORDER BY (status = 'CLOSED'), number DESC LIMIT :limit").bind("tenant", tenantId).bind("limit", limit).map { r -> r.toIncident() }.flow().toList()

    override suspend fun update(tenantId: UUID, incident: Incident): Boolean = db.sql(
        """UPDATE security_incident SET title = :title, description = :description, severity = :severity, status = :status, occurred_at = :occurred, known_at = :known, personal_data = :personal, risk_to_people = :risk, affected = :affected,
               owner_id = :owner, authority_notified_at = :authority, people_notified_at = :people, closed_at = :closed, root_cause = :cause, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).plan(incident.plan).bind("status", incident.status.name).bindOrNull("authority", incident.authorityNotifiedAt?.utc()).bindOrNull("people", incident.peopleNotifiedAt?.utc()).bindOrNull("closed", incident.closedAt?.utc())
        .bindOrNull("cause", incident.rootCause).bind("tenant", tenantId).bind("id", incident.id).bind("version", incident.version).fetch().awaitRowsUpdated() == 1L

    private fun DatabaseClient.GenericExecuteSpec.plan(p: IncidentPlan) = bind("title", p.title).bind("description", p.description).bind("severity", p.severity.name).bindOrNull("occurred", p.occurredAt?.utc()).bind("known", p.knownAt.utc())
        .bind("personal", p.personalData).bind("risk", p.riskToPeople).bindOrNull("affected", p.affected).bindOrNull("owner", p.ownerId)

    override suspend fun append(tenantId: UUID, incidentId: UUID, entry: IncidentEntry) = db.sql("INSERT INTO security_incident_entry (tenant_id, incident_id, at, by, text) VALUES (:tenant, :incident, :at, :by, :text)")
        .bind("tenant", tenantId).bind("incident", incidentId).bind("at", entry.at.utc()).bind("by", entry.by).bind("text", entry.text).await()

    override suspend fun entries(tenantId: UUID, incidentId: UUID): List<IncidentEntry> = db.sql("SELECT * FROM security_incident_entry WHERE tenant_id = :tenant AND incident_id = :incident ORDER BY id")
        .bind("tenant", tenantId).bind("incident", incidentId).map { r -> IncidentEntry(r.instant("at"), r.text("by"), r.text("text")) }.flow().toList()

    private fun Readable.toAlert() = SecurityAlert(
        uuid("id"), text("kind"), text("subject"), AlertSeverity.valueOf(text("severity")), text("title"), textOrNull("detail"), instant("first_at"), instant("last_at"), int("times"), instantOrNull("closed_at"), textOrNull("closed_by"), textOrNull("note"), uuidOrNull("incident_id"),
    )
    private fun Readable.toIncident() = Incident(
        uuid("id"), int("number"),
        IncidentPlan(text("title"), text("description"), IncidentSeverity.valueOf(text("severity")), instantOrNull("occurred_at"), instant("known_at"), bool("personal_data"), bool("risk_to_people"), intOrNull("affected"), uuidOrNull("owner_id")),
        IncidentStatus.valueOf(text("status")), instantOrNull("authority_notified_at"), instantOrNull("people_notified_at"), text("opened_by"), instant("opened_at"), instantOrNull("closed_at"), textOrNull("root_cause"), long("version"),
    )
}

data class CloseAlertRequest(val note: String? = null)
data class OpenIncidentRequest(val plan: IncidentPlan, val alertIds: Set<UUID> = emptySet())
data class UpdateIncidentRequest(val plan: IncidentPlan, val version: Long)
data class IncidentTextRequest(val text: String, val version: Long = 0)
data class IncidentNoticeRequest(val authorityAt: Instant? = null, val peopleAt: Instant? = null, val version: Long)

@RestController
@RequestMapping("/api/v1/security")
class SecurityDeskController(private val desk: SecurityDesk) {
    @GetMapping("/alerts") suspend fun alerts(caller: Caller, @RequestParam(defaultValue = "true") open: Boolean, @RequestParam(defaultValue = "100") limit: Int) = desk.alerts(caller, open, limit)
    @PostMapping("/alerts/{id}/closing") suspend fun closeAlert(caller: Caller, @PathVariable id: UUID, @RequestBody b: CloseAlertRequest) = desk.closeAlert(caller, id, b.note)

    @GetMapping("/incidents") suspend fun incidents(caller: Caller, @RequestParam(defaultValue = "100") limit: Int) = desk.incidents(caller, limit)
    @GetMapping("/incidents/{id}") suspend fun incident(caller: Caller, @PathVariable id: UUID) = desk.incident(caller, id)
    @PostMapping("/incidents") @ResponseStatus(HttpStatus.CREATED) suspend fun open(caller: Caller, @RequestBody b: OpenIncidentRequest) = desk.open(caller, b.plan, b.alertIds)
    @PutMapping("/incidents/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateIncidentRequest) = desk.update(caller, id, b.plan, b.version)
    @PostMapping("/incidents/{id}/containment") suspend fun contain(caller: Caller, @PathVariable id: UUID, @RequestBody b: IncidentTextRequest) = desk.contain(caller, id, b.text, b.version)
    @PostMapping("/incidents/{id}/notices") suspend fun notified(caller: Caller, @PathVariable id: UUID, @RequestBody b: IncidentNoticeRequest) = desk.notified(caller, id, b.authorityAt, b.peopleAt, b.version)
    /** [IncidentTextRequest.text]: la causa. */
    @PostMapping("/incidents/{id}/closing") suspend fun close(caller: Caller, @PathVariable id: UUID, @RequestBody b: IncidentTextRequest) = desk.close(caller, id, b.text, b.version)
    @PostMapping("/incidents/{id}/entries") suspend fun annotate(caller: Caller, @PathVariable id: UUID, @RequestBody b: IncidentTextRequest) = desk.annotate(caller, id, b.text)
}

@Component
@RunsIn(ProcessRole.JOBS)
class SecurityWatchSchedule(private val watch: SecurityWatch) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.security.watch-interval}")
    suspend fun look() {
        try { watch.look() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("security watch failed: {}", e.javaClass.name) }
    }
}
