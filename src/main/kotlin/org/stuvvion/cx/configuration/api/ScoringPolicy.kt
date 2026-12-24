package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface ScoringPolicy {
    /** Puntos por factor. Un factor ausente no suma. */
    suspend fun leadScoring(): Map<String, Int>
}
