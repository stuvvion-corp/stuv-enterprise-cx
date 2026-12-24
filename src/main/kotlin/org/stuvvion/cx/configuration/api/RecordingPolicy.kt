package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface RecordingPolicy {
    /** Días que se conserva una grabación. */
    suspend fun recordingDays(): Int
}
