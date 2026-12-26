package org.stuvvion.cx.realtime.api

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.Caller

/** Lo que se puede seguir en directo. */
enum class Topic { DESK, INBOX, CONVERSATION, SUPERVISION, CHANNELS, NOTICES }

/**
 * Algo cambió en [topic]. [audience] = a quién le interesa: una persona, una cola, una conversación… null = a quien lo siga en el espacio.
 * [atMost] = basta con avisar a estas pocas conexiones, las que llevan más tiempo esperando (una llamada en espera la atiende una sola persona).
 */
data class Signal(val topic: Topic, val audience: UUID? = null, val atMost: Int? = null)

/** Se llama dentro de la transacción del cambio; el aviso sale cuando se confirma, y nunca si se deshace. Solo lleva qué mirar, nunca datos. */
interface Signals {
    suspend fun changed(tenantId: UUID, vararg signals: Signal)
}

/**
 * [body] es lo que ve la persona y [same] lo que tiene que cambiar para volver a enviarlo (sin la hora actual). [audiences] = qué avisos le interesan.
 * [again] = cuándo mirar de nuevo aunque nadie avise. [since] ordena a quienes esperan.
 */
data class LiveView(val body: Any, val same: Any, val audiences: Set<UUID>, val again: Duration, val since: Instant? = null)

/** Quien publica un tema. [view] comprueba los permisos cada vez: quien los pierde deja de recibirlo. */
interface LiveSource {
    val topic: Topic
    /** Lo mínimo entre dos lecturas seguidas para la misma conexión. */
    val pace: Duration
    /** [id] = cuál, en los temas que son de una cosa concreta, como una conversación. */
    suspend fun view(caller: Caller, id: UUID?): LiveView
}
