package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
interface AiPolicy {
    /** El espacio acepta que un proveedor de IA lea sus conversaciones, sin los datos que se ocultan antes. */
    suspend fun aiAllowed(): Boolean
    /** Consultas a la IA que se admiten cada día. */
    suspend fun aiDailyRequests(): Int
    suspend fun transcriptionAllowed(): Boolean
}
