package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface RegionalPolicy {
    suspend fun timezone(): String
}
