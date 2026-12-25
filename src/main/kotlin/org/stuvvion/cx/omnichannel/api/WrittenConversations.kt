package org.stuvvion.cx.omnichannel.api

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

/** [fromTeam] false = la escribió la persona. Las notas internas no están. */
data class WrittenMessage(val fromTeam: Boolean, val text: String, val at: Instant)
data class ReadyText(val id: UUID, val name: String, val text: String)

/** [mine] = quien consulta la está atendiendo. [names] = cómo se llama la persona, para poder ocultarlo. */
data class WrittenConversation(
    val id: UUID, val institutionId: UUID?, val agentId: UUID?, val channel: String, val subject: String?, val mine: Boolean, val names: List<String>, val messages: List<WrittenMessage>, val templates: List<ReadyText>,
)

/** Conversaciones escritas, para otros contextos. Se llama dentro de la transacción del tenant. */
interface WrittenConversations {
    /** Con sus últimos mensajes. null = no existe o quien consulta no la puede ver. */
    suspend fun written(caller: Caller, actor: Actor, id: UUID): WrittenConversation?
}
