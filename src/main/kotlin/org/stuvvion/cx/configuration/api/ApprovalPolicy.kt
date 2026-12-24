package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface ApprovalPolicy {
    /** Lo que se configura necesita que otra persona lo apruebe antes de regir. */
    suspend fun secondPersonRequired(): Boolean
}
