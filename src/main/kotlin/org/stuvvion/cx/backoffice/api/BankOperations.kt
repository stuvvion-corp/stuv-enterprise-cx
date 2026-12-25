package org.stuvvion.cx.backoffice.api

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

/**
 * Lo que un banco dice de una operación en una fila de un archivo. [reference] es la clave del banco y la identifica dentro de su institución.
 * [statusOn] null = el archivo no trae fecha: vale la de [receivedAt]. [data] son los demás datos, por nombre, sin los sensibles.
 */
data class ReportedOperation(
    val institutionId: UUID?, val reference: String, val status: String?, val statusOn: LocalDate?, val reason: String?, val product: String?, val amount: BigDecimal?,
    val customerName: String?, val document: String?, val data: Map<String, String>, val receivedAt: Instant, val batchId: UUID, val row: Int,
)

/** SAME = no decía nada nuevo. */
enum class Reported { NEW, CHANGED, SAME }

/** Para otros contextos. Se llama dentro de la transacción del tenant. */
fun interface BankOperations {
    suspend fun report(caller: Caller, actor: Actor, operation: ReportedOperation): Reported
}

/** Qué representa un estado para el resto de CX. Los nombres los pone cada espacio; esto es lo único fijo. */
enum class Milestone { NONE, APPROVED, DELIVERED, RETURNED, ACTIVATED, REJECTED, CANCELLED }

/** El banco dijo un estado y CX lo aceptó, o el equipo entregó el producto. [on] es la fecha del hecho; [knownAt], cuándo lo supo CX. [statusId] null = lo dijo el equipo, no el banco. */
data class OperationFact(val milestone: Milestone, val statusId: UUID?, val on: LocalDate, val knownAt: Instant)

enum class SaleLink { NONE, VALID, CANCELLED }

/** Lo que se sabe de una operación. [facts] va en el orden en que CX lo supo. */
data class OperationHistory(
    val id: UUID, val institutionId: UUID?, val reference: String, val product: String?, val amount: BigDecimal?, val customerId: UUID?, val sale: SaleLink, val facts: List<OperationFact>,
)

/** Para otros contextos. Se llama dentro de la transacción del tenant. */
interface OperationHistories {
    suspend fun of(tenantId: UUID, ids: Set<UUID>): List<OperationHistory>
    /** Los estados que definió el espacio, por nombre; también los inactivos. */
    suspend fun statuses(tenantId: UUID): Map<UUID, String>
}
