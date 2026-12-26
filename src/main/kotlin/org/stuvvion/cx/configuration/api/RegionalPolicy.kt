package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
interface RegionalPolicy {
    suspend fun timezone(): String
    /** Idioma y formato: es-EC, es-ES o en-US. */
    suspend fun locale(): String
}
