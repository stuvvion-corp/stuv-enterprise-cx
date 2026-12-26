package org.stuvvion.cx.audit.adapter

import io.r2dbc.postgresql.codec.Json
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditOutcome
import org.stuvvion.cx.audit.api.AuditSignals
import org.stuvvion.cx.audit.api.Denials
import org.stuvvion.cx.audit.application.AuditEvent
import org.stuvvion.cx.audit.application.AuditFilter
import org.stuvvion.cx.audit.application.AuditRepository
import org.stuvvion.cx.shared.adapter.Databases
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import tools.jackson.databind.json.JsonMapper

@Repository
class R2dbcAuditRepository(private val db: DatabaseClient, private val databases: Databases, private val mapper: JsonMapper) : AuditRepository, AuditSignals {
    override suspend fun append(entry: AuditEntry, at: Instant) = db.sql(
        """INSERT INTO audit_event (tenant_id, occurred_at, actor_id, actor_email, action, outcome, entity_type, entity_id, before, after, correlation_id)
           VALUES (:tenant, :at, :actor, :email, :action, :outcome, :type, :entity, :before, :after, :correlation)""",
    ).bind("tenant", entry.tenantId).bind("at", at.utc()).bind("actor", entry.actorId).bind("email", entry.actorEmail)
        .bind("action", entry.action).bind("outcome", entry.outcome.name).bind("type", entry.entityType).bind("entity", entry.entityId)
        .bindOrNull<Json>("before", entry.before?.let(mapper::toJson)).bindOrNull<Json>("after", entry.after?.let(mapper::toJson))
        .bind("correlation", entry.correlationId).await()

    override suspend fun frequentDenials(since: Instant, threshold: Int): List<Denials> = databases.everywhere({ it.tenantId }, complete = false) {
        db.sql("SELECT * FROM frequent_denials(:since, :threshold) d WHERE tenant_open(d.tenant_id)").bind("since", since.utc()).bind("threshold", threshold)
            .map { r -> Denials(r.uuid("tenant_id"), r.uuid("actor_id"), r.text("actor_email"), r.int("times")) }.flow().toList()
    }

    override suspend fun page(tenantId: UUID, filter: AuditFilter, before: Long?, limit: Int): List<AuditEvent> = db.sql(
        """SELECT * FROM audit_event WHERE tenant_id = :tenant AND (:before::bigint IS NULL OR seq < :before)
           AND (:action::text IS NULL OR action = :action) AND (:actor::text IS NULL OR position(:actor in actor_email) > 0)
           AND (:type::text IS NULL OR entity_type = :type) AND (:from::timestamptz IS NULL OR occurred_at >= :from)
           AND (:to::timestamptz IS NULL OR occurred_at < :to) ORDER BY seq DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindOrNull("before", before).bindOrNull("action", filter.action).bindOrNull("actor", filter.actor)
        .bindOrNull("type", filter.entityType).bindOrNull<OffsetDateTime>("from", filter.from?.utc()).bindOrNull<OffsetDateTime>("to", filter.to?.utc()).bind("limit", limit).map { r ->
        AuditEvent(
            r.long("seq"), r.instant("occurred_at"), r.uuid("actor_id"), r.text("actor_email"), r.text("action"), AuditOutcome.valueOf(r.text("outcome")),
            r.text("entity_type"), r.text("entity_id"), r.jsonOrNull("before", mapper), r.jsonOrNull("after", mapper), r.text("correlation_id"),
        )
    }.flow().toList()
}
