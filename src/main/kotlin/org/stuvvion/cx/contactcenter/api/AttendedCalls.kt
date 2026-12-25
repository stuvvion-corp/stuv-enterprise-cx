package org.stuvvion.cx.contactcenter.api

import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

data class AttendedCall(val id: UUID, val institutionId: UUID?, val agentId: UUID?, val closed: Boolean)

/** Llamadas ya atendidas, para otros contextos. Quien llama comprobó el permiso; aquí se comprueba la institución. Se llaman dentro de la transacción del tenant. */
interface AttendedCalls {
    /** null = no existe o quien consulta no la puede ver. */
    suspend fun attended(caller: Caller, actor: Actor, id: UUID): AttendedCall?
    /** Deja la evaluación definitiva, con las mismas reglas que al evaluarla a mano. */
    suspend fun evaluate(caller: Caller, actor: Actor, id: UUID, score: Int, comment: String)
}
