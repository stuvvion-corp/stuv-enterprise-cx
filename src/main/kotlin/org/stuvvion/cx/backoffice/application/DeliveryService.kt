package org.stuvvion.cx.backoffice.application

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.backoffice.domain.BankOperation
import org.stuvvion.cx.backoffice.domain.Commercial
import org.stuvvion.cx.backoffice.domain.Delivery
import org.stuvvion.cx.backoffice.domain.DeliveryPlan
import org.stuvvion.cx.backoffice.domain.DeliveryStatus
import org.stuvvion.cx.backoffice.domain.OperationEvent
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Coordinación de entregas. El estado de la operación lo sigue diciendo el banco; de aquí solo sale cuándo se entregó. */
class DeliveryService(
    private val deliveries: DeliveryRepository, private val operations: OperationRepository, private val statuses: StatusRepository, private val service: OperationService, private val institutions: Institutions,
    private val region: RegionalPolicy, private val gate: AccessGate, private val journal: BackofficeJournal, private val clock: Clock,
) {
    suspend fun agenda(caller: Caller, open: Boolean, from: LocalDate?, to: LocalDate?): List<DeliveryView> =
        gate.allowAny(caller, Reach.STAFF) { actor -> deliveries.agenda(caller.tenantId, institutions.scope(caller, actor), open, from, to, 500) }

    /** Programa la visita. Si ya había una programada, la sustituye y hace falta [reason]; si la anterior falló, es una nueva coordinación. */
    suspend fun schedule(caller: Caller, operationId: UUID, plan: DeliveryPlan, reason: String?): OperationDetail = changing(caller, operationId) { actor, operation ->
        requireAlive(caller, operation)
        if (operation.deliveredOn != null) throw ConflictException("El producto ya se entregó.")
        val checked = plan.checked(today())
        val previous = deliveries.of(caller.tenantId, operationId)
        val open = previous.find { !it.status.closed }
        if (open?.status == DeliveryStatus.DISPATCHED) throw ConflictException("La entrega ya salió. Registra primero qué pasó.")
        if (open != null) save(caller, actor, open, open.closed(DeliveryStatus.CANCELLED, "Se coordinó de nuevo: ${requiredText(reason.orEmpty(), "Motivo", 300)}", actor))
        val next = Delivery(UUID.randomUUID(), operationId, (previous.maxOfOrNull { it.attempt } ?: 0) + 1, checked, DeliveryStatus.SCHEDULED, null, clock.instant(), actor.email, null, null, null, 1)
        deliveries.insert(caller.tenantId, next)
        journal.record(caller, actor, "delivery.scheduled", "delivery", next.id, null, mapOf("operationId" to operationId, "attempt" to next.attempt, "day" to checked.day.toString()))
        val text = (if (next.attempt == 1) "Entrega programada para el " else "Entrega coordinada de nuevo para el ") + checked.day + (checked.slot?.let { ", $it" } ?: "")
        tell(caller, actor, operation, text)
        journal.publish(caller.tenantId, "DeliveryScheduled", operation, actor.email, caller.correlationId, text, mapOf("attempt" to next.attempt))
        operation
    }

    suspend fun dispatch(caller: Caller, id: UUID, version: Long): OperationDetail = stepping(caller, id, version) { actor, operation, delivery ->
        requireAlive(caller, operation)
        if (delivery.status != DeliveryStatus.SCHEDULED) throw ConflictException("La entrega ya salió.")
        save(caller, actor, delivery, delivery.copy(status = DeliveryStatus.DISPATCHED, dispatchedAt = clock.instant()))
        tell(caller, actor, operation, "Salió la entrega" + (delivery.plan.courier?.let { " con $it" } ?: ""))
        operation
    }

    /** [result] dice quién recibió o el número de comprobante. */
    suspend fun complete(caller: Caller, id: UUID, result: String, version: Long): OperationDetail = stepping(caller, id, version) { actor, operation, delivery ->
        val text = requiredText(result, "Quién recibió", 300)
        save(caller, actor, delivery, delivery.closed(DeliveryStatus.DELIVERED, text, actor))
        tell(caller, actor, operation, "Se entregó. $text")
        journal.publish(caller.tenantId, "DeliveryCompleted", operation, actor.email, caller.correlationId, "entregado. $text")
        service.delivered(caller.tenantId, operation, today(), actor.email, caller.correlationId)
    }

    suspend fun fail(caller: Caller, id: UUID, reason: String, version: Long): OperationDetail = stepping(caller, id, version) { actor, operation, delivery ->
        val why = requiredText(reason, "Motivo", 300)
        save(caller, actor, delivery, delivery.closed(DeliveryStatus.FAILED, why, actor))
        tell(caller, actor, operation, "No se pudo entregar: $why")
        journal.publish(caller.tenantId, "DeliveryFailed", operation, actor.email, caller.correlationId, "no se pudo entregar. $why", mapOf("reason" to why, "attempt" to delivery.attempt))
        operation
    }

    suspend fun cancel(caller: Caller, id: UUID, reason: String, version: Long): OperationDetail = stepping(caller, id, version) { actor, operation, delivery ->
        val why = requiredText(reason, "Motivo", 300)
        save(caller, actor, delivery, delivery.closed(DeliveryStatus.CANCELLED, why, actor))
        tell(caller, actor, operation, "Se canceló la entrega: $why")
        operation
    }

    // ---- interno ----
    private fun Delivery.closed(status: DeliveryStatus, result: String, actor: Actor) = copy(status = status, result = result, closedAt = clock.instant(), closedBy = actor.email)

    /** No se reparte algo que el banco ya rechazó o canceló. */
    private suspend fun requireAlive(caller: Caller, operation: BankOperation) {
        val status = statuses.all(caller.tenantId).find { it.id == operation.statusId } ?: return
        if (status.plan.commercial == Commercial.LOST) throw ConflictException("La operación está en «${status.plan.name}»: no hay nada que entregar.")
    }

    private suspend fun save(caller: Caller, actor: Actor, before: Delivery, after: Delivery) {
        if (!deliveries.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "delivery.${after.status.name.lowercase()}", "delivery", after.id, mapOf("status" to before.status.name), mapOf("status" to after.status.name, "result" to after.result))
    }

    private suspend fun tell(caller: Caller, actor: Actor, operation: BankOperation, text: String) =
        operations.append(caller.tenantId, operation.id, OperationEvent(null, null, true, today(), text, null, null, clock.instant(), actor.email))

    private suspend fun stepping(caller: Caller, id: UUID, version: Long, change: suspend (Actor, BankOperation, Delivery) -> BankOperation): OperationDetail = gate.allow(caller, Permission.BACKOFFICE_OPERATE) { actor ->
        val operationId = deliveries.find(caller.tenantId, id)?.operationId ?: throw NotFoundException("No existe esa entrega.")
        service.operating(caller, actor, operationId) { operation ->
            // Se vuelve a leer con la operación bloqueada.
            val delivery = deliveries.find(caller.tenantId, id)!!
            if (delivery.version != version) throw staleVersion()
            if (delivery.status.closed) throw ConflictException("La entrega ya terminó.")
            change(actor, operation, delivery)
        }
    }

    private suspend fun changing(caller: Caller, operationId: UUID, change: suspend (Actor, BankOperation) -> BankOperation): OperationDetail = service.operating(caller, operationId, change)

    private suspend fun today() = clock.instant().atZone(ZoneId.of(region.timezone())).toLocalDate()
}
