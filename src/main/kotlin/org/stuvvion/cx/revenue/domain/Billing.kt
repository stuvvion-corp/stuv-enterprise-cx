package org.stuvvion.cx.revenue.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Cómo va un movimiento. VOID: bonificación de un lote que se anuló. */
enum class LineStatus { PENDING_RECONCILIATION, ELIGIBLE, IN_DRAFT, APPROVED, INVOICED, PAID, DISPUTED, VOID }

enum class BatchStatus { DRAFT, APPROVED, INVOICED, PAID, CANCELLED }

/** Lo que se emitió en el sistema contable. [total] incluye impuestos; negativo = nota de crédito. */
data class Invoice(val number: String, val issuedOn: LocalDate, val total: BigDecimal, val dueOn: LocalDate, val by: String)

/** Lo que se cobra de una vez por un contrato. [lastDay] = hasta qué día se incluyó. */
data class Batch(
    val id: UUID, val contractId: UUID, val number: Long, val lastDay: LocalDate, val status: BatchStatus, val createdBy: UUID?, val createdEmail: String, val createdAt: Instant,
    val approvedEmail: String? = null, val approvedAt: Instant? = null, val invoice: Invoice? = null, val closedReason: String? = null, val closedAt: Instant? = null, val version: Long = 1,
)

/** WITHHOLDING: retención de impuestos; cuenta como pagado porque quien paga la entrega a la administración tributaria. */
enum class PaymentKind { PAYMENT, WITHHOLDING }

data class Payment(
    val id: UUID, val batchId: UUID, val kind: PaymentKind, val amount: BigDecimal, val receivedOn: LocalDate, val reference: String?, val recordedAt: Instant, val by: String, val voidedReason: String? = null, val voidedAt: Instant? = null, val voidedBy: String? = null,
)

/** [accepted] null = espera una decisión. */
data class Adjustment(
    val id: UUID, val contractId: UUID, val operationId: UUID?, val amount: BigDecimal, val reason: String, val createdBy: UUID?, val createdEmail: String, val createdAt: Instant,
    val accepted: Boolean? = null, val note: String? = null, val closedAt: Instant? = null, val closedBy: String? = null,
)

/** Una objeción a un cobro. [amount] es lo que se discute; [credited], lo que se reconoció. */
data class Dispute(
    val id: UUID, val lineId: UUID, val amount: BigDecimal, val reason: String, val byBank: Boolean, val openedBy: String, val openedAt: Instant, val credited: BigDecimal? = null, val note: String? = null, val closedAt: Instant? = null, val closedBy: String? = null,
)

/** En dólares, con hasta dos decimales y distinto de cero. */
fun signedMoney(value: BigDecimal, field: String): BigDecimal {
    if (value.signum() == 0 || value.abs() >= MAX || value.stripTrailingZeros().scale() > 2) throw InvalidInputException("$field: escribe un valor distinto de cero, con hasta dos decimales.")
    return value.setScale(2)
}
fun positiveMoney(value: BigDecimal, field: String): BigDecimal = signedMoney(value, field).also { if (it.signum() < 0) throw InvalidInputException("$field: escribe un valor mayor que cero.") }
private val MAX = BigDecimal("100000000000")
