package org.stuvvion.cx.backoffice.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.backoffice.api.Milestone
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** [bankText] y [bankOn]: lo último que dijo el banco, tal cual. [statusId] y [statusOn]: lo último que se aceptó. [waitingId]: la equivalencia que falta para aceptarlo. [rejectedSaleId]: la venta de la que una persona la separó. */
data class BankOperation(
    val id: UUID, val institutionId: UUID?, val reference: String, val product: String?, val amount: BigDecimal?, val customerId: UUID?, val saleId: UUID?, val bankText: String?, val bankOn: LocalDate?,
    val statusId: UUID?, val statusOn: LocalDate?, val waitingId: UUID?, val deliveredOn: LocalDate?, val activatedOn: LocalDate?, val data: Map<String, String>, val reportedOn: LocalDate, val createdAt: Instant, val version: Long,
    val rejectedSaleId: UUID? = null,
)

/** [applied] false = el banco lo dijo, pero no cambió el estado; [text] explica por qué. [milestone] es lo que representaba el estado en ese momento, aunque después se cambie su definición. */
data class OperationEvent(
    val bankText: String?, val statusId: UUID?, val applied: Boolean, val happenedOn: LocalDate, val text: String, val batchId: UUID?, val row: Int?, val at: Instant, val actor: String, val seq: Long = 0,
    val milestone: Milestone? = null,
)

/** UNEXPECTED_STATUS: un cambio de estado que las reglas no permiten. DATA_CHANGED: otro producto o monto. OTHER_CUSTOMER: el documento es de otra persona que la de la venta. */
enum class ExceptionKind { UNEXPECTED_STATUS, DATA_CHANGED, OTHER_CUSTOMER }

/** Lo que se aplicaría si la persona acepta la excepción. */
data class Proposal(val statusId: UUID? = null, val on: LocalDate? = null, val product: String? = null, val amount: BigDecimal? = null, val customerId: UUID? = null)

data class OperationException(
    val id: UUID, val operationId: UUID, val kind: ExceptionKind, val detail: String, val proposal: Proposal, val openedAt: Instant, val accepted: Boolean? = null, val note: String? = null,
    val closedAt: Instant? = null, val closedBy: String? = null,
)

/** Monto en dólares, con hasta dos decimales. */
fun bankAmount(value: BigDecimal): BigDecimal {
    if (value.signum() < 0 || value >= MAX || value.stripTrailingZeros().scale() > 2) throw InvalidInputException("El monto no es válido: de 0 en adelante y con hasta dos decimales.")
    return value.setScale(2)
}
private val MAX = BigDecimal("1000000000000")

enum class DeliveryStatus(val closed: Boolean) { SCHEDULED(false), DISPATCHED(false), DELIVERED(true), FAILED(true), CANCELLED(true) }

/** [slot] es la franja acordada, por ejemplo «9:00 a 12:00»; [courier], la persona o empresa que la lleva. */
data class DeliveryPlan(val day: LocalDate, val address: String, val recipient: String, val slot: String? = null, val phone: String? = null, val courier: String? = null, val notes: String? = null) {
    fun checked(today: LocalDate): DeliveryPlan {
        if (day < today || day > today.plusYears(1)) throw InvalidInputException("La fecha de entrega va desde hoy hasta dentro de un año.")
        return copy(
            address = requiredText(address, "Dirección", 300), recipient = requiredText(recipient, "Quién recibe", 160), slot = optionalText(slot, "Franja", 60),
            phone = optionalText(phone, "Teléfono", 40), courier = optionalText(courier, "Quién la lleva", 120), notes = optionalText(notes, "Indicaciones", 300),
        )
    }
}

/** Una visita. Volver a coordinar crea otra, con el siguiente [attempt]. */
data class Delivery(
    val id: UUID, val operationId: UUID, val attempt: Int, val plan: DeliveryPlan, val status: DeliveryStatus, val result: String?, val createdAt: Instant, val createdBy: String,
    val dispatchedAt: Instant?, val closedAt: Instant?, val closedBy: String?, val version: Long,
)

enum class CaseKind { CLAIM, REQUEST, QUESTION, OTHER }

/** Lo que un cliente pide o reclama. [workItemId] es la tarea con la que se atiende. */
data class ServiceCase(
    val id: UUID, val institutionId: UUID?, val number: Long, val customerId: UUID, val operationId: UUID?, val kind: CaseKind, val title: String, val detail: String?, val priority: Priority, val workItemId: UUID?,
    val openedAt: Instant, val openedBy: String, val resolution: String? = null, val closedAt: Instant? = null, val closedBy: String? = null, val reopened: Int = 0,
)

data class CaseEntry(val seq: Long, val text: String, val at: Instant, val actor: String)
