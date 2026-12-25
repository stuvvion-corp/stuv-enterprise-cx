package org.stuvvion.cx.events.adapter

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.application.EventDispatcher
import org.stuvvion.cx.events.application.EventRepository
import org.stuvvion.cx.events.application.FailedEvent
import org.stuvvion.cx.events.application.FailedEventService
import org.stuvvion.cx.events.application.Pending
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import tools.jackson.databind.json.JsonMapper

@Repository
class R2dbcEventRepository(private val db: DatabaseClient, private val search: TenantSearch, private val mapper: JsonMapper) : EventRepository {
    override suspend fun append(event: DomainEvent, at: Instant) = db.sql(
        """INSERT INTO outbox_event (id, tenant_id, type, schema_version, entity_id, payload, actor_email, correlation_id, causation_id, occurred_at, status, next_attempt_at)
           VALUES (:id, :tenant, :type, :schema, :entity, :payload, :actor, :correlation, :causation, :at, 'PENDING', :at)""",
    ).bind("id", event.id).bind("tenant", event.tenantId).bind("type", event.type).bind("schema", event.schemaVersion).bind("entity", event.entityId)
        .bind("payload", mapper.toJson(event.payload)).bind("actor", event.actorEmail).bind("correlation", event.correlationId)
        .bindOrNull("causation", event.causationId).bind("at", at.utc()).await()

    override suspend fun tenantsWithPending(): List<UUID> = search.withWork("tenants_with_pending_events()")

    override suspend fun lockNext(tenantId: UUID, now: Instant): Pending? = db.sql(
        """SELECT * FROM outbox_event WHERE tenant_id = :tenant AND status = 'PENDING' AND next_attempt_at <= :now
           ORDER BY next_attempt_at, seq LIMIT 1 FOR UPDATE SKIP LOCKED""",
    ).bind("tenant", tenantId).bind("now", now.utc()).map { r ->
        @Suppress("UNCHECKED_CAST") val payload = r.jsonOrNull("payload", mapper) as Map<String, Any?>
        Pending(
            DomainEvent(
                r.uuid("tenant_id"), r.text("type"), r.uuid("entity_id"), r.text("actor_email"), r.text("correlation_id"), payload,
                r.uuid("id"), r.uuidOrNull("causation_id"), r.int("schema_version"), r.instant("occurred_at"),
            ),
            r.int("attempts"),
        )
    }.awaitSingleOrNull()

    override suspend fun receive(tenantId: UUID, consumer: String, eventId: UUID, at: Instant): Boolean = db.sql(
        "INSERT INTO inbox_event (tenant_id, consumer, event_id, received_at) VALUES (:tenant, :consumer, :event, :at) ON CONFLICT DO NOTHING",
    ).bind("tenant", tenantId).bind("consumer", consumer).bind("event", eventId).bind("at", at.utc()).fetch().awaitRowsUpdated() == 1L

    override suspend fun published(tenantId: UUID, eventId: UUID, at: Instant) =
        db.sql("UPDATE outbox_event SET status = 'PUBLISHED', published_at = :at WHERE tenant_id = :tenant AND id = :id")
            .bind("at", at.utc()).bind("tenant", tenantId).bind("id", eventId).await()

    override suspend fun failed(tenantId: UUID, eventId: UUID, attempts: Int, nextAttempt: Instant?, error: String) = db.sql(
        """UPDATE outbox_event SET attempts = :attempts, last_error = :error, status = CASE WHEN :next::timestamptz IS NULL THEN 'DEAD' ELSE 'PENDING' END,
           next_attempt_at = coalesce(:next, next_attempt_at) WHERE tenant_id = :tenant AND id = :id AND status = 'PENDING'""",
    ).bind("attempts", attempts).bind("error", error).bindOrNull("next", nextAttempt?.utc()).bind("tenant", tenantId).bind("id", eventId).await()

    override suspend fun dead(tenantId: UUID, limit: Int): List<FailedEvent> =
        db.sql("SELECT * FROM outbox_event WHERE tenant_id = :tenant AND status = 'DEAD' ORDER BY seq DESC LIMIT :limit").bind("tenant", tenantId).bind("limit", limit)
            .map { r -> FailedEvent(r.uuid("id"), r.text("type"), r.uuid("entity_id"), r.instant("occurred_at"), r.int("attempts"), r.textOrNull("last_error")) }.flow().toList()

    override suspend fun revive(tenantId: UUID, eventId: UUID, at: Instant): Boolean =
        db.sql("UPDATE outbox_event SET status = 'PENDING', attempts = 0, next_attempt_at = :at WHERE tenant_id = :tenant AND id = :id AND status = 'DEAD'")
            .bind("at", at.utc()).bind("tenant", tenantId).bind("id", eventId).fetch().awaitRowsUpdated() == 1L
}

@Component
@RunsIn(ProcessRole.JOBS)
class EventSchedule(private val dispatcher: EventDispatcher) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.events.poll-interval}")
    suspend fun deliver() {
        try {
            dispatcher.drain()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("event delivery failed: {}", e.javaClass.name)
        }
    }
}

@RestController
@RequestMapping("/api/v1/failed-events")
class FailedEventController(private val events: FailedEventService) {
    @GetMapping
    suspend fun all(caller: Caller) = events.all(caller)

    @PostMapping("/{id}/retry") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun retry(caller: Caller, @PathVariable id: UUID) = events.retry(caller, id)
}
