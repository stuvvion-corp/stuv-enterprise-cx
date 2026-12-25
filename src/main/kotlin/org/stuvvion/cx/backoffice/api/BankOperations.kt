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
