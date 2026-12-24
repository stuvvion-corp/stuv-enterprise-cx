package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface WorkloadPolicy {
    /** Conversaciones escritas que el reparto da a una persona a la vez. */
    suspend fun conversationsPerAgent(): Int
}
