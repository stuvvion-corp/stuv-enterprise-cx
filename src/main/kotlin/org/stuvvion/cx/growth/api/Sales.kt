package org.stuvvion.cx.growth.api

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** [reference] es el número de operación con el que el banco conoce la venta. */
data class SaleRef(
    val id: UUID, val institutionId: UUID?, val customerId: UUID, val reference: String?, val product: String, val amount: BigDecimal, val cancelled: Boolean, val soldAt: Instant,
)

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Sales {
    suspend fun find(tenantId: UUID, id: UUID): SaleRef?
    /** La referencia es única dentro de una institución. */
    suspend fun byReference(tenantId: UUID, institutionId: UUID?, reference: String): SaleRef?
    /** Ventas de [institutionId] desde [from] y antes de [to], también las anuladas; como mucho [limit]. */
    suspend fun between(tenantId: UUID, institutionId: UUID?, from: Instant, to: Instant, limit: Int): List<SaleRef>
}
