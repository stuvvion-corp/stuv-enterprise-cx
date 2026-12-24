package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface MemberPolicy {
    /** Vacío = cualquier dominio. */
    suspend fun allowedEmailDomains(): Set<String>
}
