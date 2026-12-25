package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface RetentionPolicy {
    /** Días que se conserva cada clase de datos. La que no está se conserva sin límite. */
    suspend fun retentionDays(): Map<String, Int>
}
