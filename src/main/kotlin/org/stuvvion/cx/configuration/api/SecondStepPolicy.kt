package org.stuvvion.cx.configuration.api

/** [hours]: lo que dura en una sesión. */
data class SecondStepRequirement(val scope: Scope, val hours: Int) {
    enum class Scope { OPTIONAL, PRIVILEGED, ALL }
}

/** Se consulta dentro de la transacción del tenant. */
fun interface SecondStepPolicy {
    suspend fun secondStep(): SecondStepRequirement
}
