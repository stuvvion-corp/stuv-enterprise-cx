package org.stuvvion.cx.omnichannel.application

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.realtime.api.LiveSource
import org.stuvvion.cx.realtime.api.LiveView
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InvalidInputException

/** La bandeja de quien atiende. Seguirla mantiene su presencia y le entrega conversaciones, como consultarla. */
class LiveInbox(private val conversations: ConversationService) : LiveSource {
    override val topic = Topic.INBOX
    override val pace: Duration = Duration.ofMillis(500)
    override suspend fun view(caller: Caller, id: UUID?): LiveView {
        val (inbox, audiences) = conversations.follow(caller)
        return LiveView(inbox, inbox.copy(now = Instant.EPOCH), audiences, Duration.ofSeconds(20))
    }
}

/** Una conversación abierta en pantalla. */
class LiveConversation(private val conversations: ConversationService) : LiveSource {
    override val topic = Topic.CONVERSATION
    override val pace: Duration = Duration.ofMillis(250)
    override suspend fun view(caller: Caller, id: UUID?): LiveView {
        val detail = conversations.detail(caller, id ?: throw InvalidInputException("Falta la conversación."))
        return LiveView(detail, detail.copy(now = Instant.EPOCH), setOf(id), Duration.ofSeconds(30))
    }
}

/** Lo que ve quien supervisa los canales: cómo van ahora y sus propios avisos. */
data class ChannelsNow(val channels: List<LiveChannel>, val notices: List<Notice>)

class LiveChannels(private val conversations: ConversationService) : LiveSource {
    override val topic = Topic.CHANNELS
    override val pace: Duration = Duration.ofSeconds(2)
    override suspend fun view(caller: Caller, id: UUID?): LiveView = ChannelsNow(conversations.live(caller), conversations.notices(caller)).let { LiveView(it, it, emptySet(), Duration.ofSeconds(10)) }
}
