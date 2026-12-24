package org.stuvvion.cx.events.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.NotFoundException

data class Pending(val event: DomainEvent, val attempts: Int)

data class FailedEvent(val id: UUID, val type: String, val entityId: UUID, val occurredAt: Instant, val attempts: Int, val lastError: String?)

interface EventRepository {
    suspend fun append(event: DomainEvent, at: Instant)
    /** Espacios con eventos por entregar. Es lo único que se consulta fuera de un tenant. */
    suspend fun tenantsWithPending(): List<UUID>
    /** Siguiente evento vencido, bloqueado para que otra instancia no lo tome a la vez. */
    suspend fun lockNext(tenantId: UUID, now: Instant): Pending?
    /** false si [consumer] ya lo había recibido. */
    suspend fun receive(tenantId: UUID, consumer: String, eventId: UUID, at: Instant): Boolean
    suspend fun published(tenantId: UUID, eventId: UUID, at: Instant)
    /** [nextAttempt] null = no se reintenta más. */
    suspend fun failed(tenantId: UUID, eventId: UUID, attempts: Int, nextAttempt: Instant?, error: String)
    suspend fun dead(tenantId: UUID, limit: Int): List<FailedEvent>
    suspend fun revive(tenantId: UUID, eventId: UUID, at: Instant): Boolean
}

class OutboxPublisher(private val repository: EventRepository, private val clock: Clock) : EventPublisher {
    override suspend fun publish(event: DomainEvent) = repository.append(event, event.occurredAt ?: clock.instant())
}

/** Entrega los eventos pendientes. Cada uno va en su propia transacción: un fallo no arrastra a los demás. */
class EventDispatcher(private val repository: EventRepository, private val consumers: List<EventConsumer>, private val tx: TenantTransaction, private val clock: Clock) {
    suspend fun drain() {
        for (tenant in repository.tenantsWithPending()) {
            // Con tope, para que un espacio con mucho trabajo no deje esperando a los demás.
            var delivered = 0
            while (delivered < BATCH && deliverNext(tenant)) delivered++
        }
    }

    private suspend fun deliverNext(tenantId: UUID): Boolean {
        var current: Pending? = null
        return try {
            tx.inTenant(tenantId) {
                val pending = repository.lockNext(tenantId, clock.instant())
                current = pending
                pending?.event?.let { event ->
                    for (consumer in consumers) if (event.type in consumer.types && repository.receive(tenantId, consumer.name, event.id, clock.instant())) consumer.handle(event)
                    repository.published(tenantId, event.id, clock.instant())
                }
                pending != null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failed = current ?: throw e
            val attempts = failed.attempts + 1
            val next = if (attempts >= MAX_ATTEMPTS) null else clock.instant() + Duration.ofSeconds(5L shl attempts)
            // Solo el tipo del error: su mensaje podría llevar datos personales.
            tx.inTenant(tenantId) { repository.failed(tenantId, failed.event.id, attempts, next, e.javaClass.simpleName) }
            true
        }
    }

    private companion object {
        const val BATCH = 100
        const val MAX_ATTEMPTS = 8
    }
}

/** Eventos que agotaron sus reintentos: no se pierden, esperan a que una persona los reintente. */
class FailedEventService(private val repository: EventRepository, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock) {
    suspend fun all(caller: Caller): List<FailedEvent> = gate.allow(caller, Permission.EVENTS_MANAGE) { repository.dead(caller.tenantId, 100) }

    suspend fun retry(caller: Caller, id: UUID) = gate.allow(caller, Permission.EVENTS_MANAGE) { actor ->
        if (!repository.revive(caller.tenantId, id, clock.instant())) throw NotFoundException("No existe ese evento fallido.")
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "event.retried", "event", id.toString()))
    }
}
