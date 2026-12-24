package org.stuvvion.cx.audit.adapter

import io.r2dbc.postgresql.codec.Json
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditOutcome
import org.stuvvion.cx.audit.application.AuditEvent
import org.stuvvion.cx.audit.application.AuditRepository
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import tools.jackson.databind.json.JsonMapper

@Repository
class R2dbcAuditRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : AuditRepository {
    override suspend fun append(entry: AuditEntry, at: Instant) = db.sql(
        """INSERT INTO audit_event (tenant_id, occurred_at, actor_id, actor_email, action, outcome, entity_type, entity_id, before, after, correlation_id)
           VALUES (:tenant, :at, :actor, :email, :action, :outcome, :type, :entity, :before, :after, :correlation)""",
    ).bind("tenant", entry.tenantId).bind("at", at.utc()).bind("actor", entry.actorId).bind("email", entry.actorEmail)
        .bind("action", entry.action).bind("outcome", entry.outcome.name).bind("type", entry.entityType).bind("entity", entry.entityId)
        .bindOrNull<Json>("before", entry.before?.let(mapper::toJson)).bindOrNull<Json>("after", entry.after?.let(mapper::toJson))
        .bind("correlation", entry.correlationId).await()

    override suspend fun page(tenantId: UUID, before: Long?, action: String?, limit: Int): List<AuditEvent> = db.sql(
        """SELECT * FROM audit_event WHERE tenant_id = :tenant AND (:before::bigint IS NULL OR seq < :before)
           AND (:action::text IS NULL OR action = :action) ORDER BY seq DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindOrNull("before", before).bindOrNull("action", action).bind("limit", limit).map { r ->
        AuditEvent(
            r.long("seq"), r.instant("occurred_at"), r.uuid("actor_id"), r.text("actor_email"), r.text("action"), AuditOutcome.valueOf(r.text("outcome")),
            r.text("entity_type"), r.text("entity_id"), r.jsonOrNull("before", mapper), r.jsonOrNull("after", mapper), r.text("correlation_id"),
        )
    }.flow().toList()
}
