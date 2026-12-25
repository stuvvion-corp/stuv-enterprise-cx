package org.stuvvion.cx.contactcenter.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.ConflictException

enum class AgentState {
    /** HELPING: habla con un compañero, dentro de la llamada de este o entre ellos dos. */
    OFFLINE, AVAILABLE, RINGING, ON_CALL, WRAP_UP, PAUSED, HELPING;

    /** Única definición de las transiciones válidas. RINGING, ON_CALL, WRAP_UP y HELPING solo los fija el trabajo, nunca la persona. */
    fun canBecome(next: AgentState) = when (this) {
        OFFLINE -> next == AVAILABLE || next == PAUSED
        AVAILABLE -> next != AVAILABLE && next != WRAP_UP
        RINGING -> next == ON_CALL || next == AVAILABLE || next == OFFLINE
        ON_CALL -> next == WRAP_UP || next == OFFLINE
        WRAP_UP -> next == AVAILABLE || next == PAUSED || next == OFFLINE
        PAUSED -> next == AVAILABLE || next == PAUSED || next == ON_CALL || next == OFFLINE
        HELPING -> next == AVAILABLE || next == ON_CALL || next == OFFLINE
    }

    val working get() = this == RINGING || this == ON_CALL || this == WRAP_UP || this == HELPING
}

/** [partnerId] = con quién habla mientras está HELPING. */
data class Agent(val memberId: UUID, val skills: Set<String>, val state: AgentState, val pauseId: UUID?, val since: Instant, val seenAt: Instant, val partnerId: UUID? = null) {
    fun become(next: AgentState, pause: UUID?, at: Instant): Agent {
        if (!state.canBecome(next)) throw ConflictException("No puedes pasar a ese estado desde el actual.")
        return copy(state = next, pauseId = pause, since = at, partnerId = null)
    }

    fun helping(partner: UUID, at: Instant): Agent = become(AgentState.HELPING, null, at).copy(partnerId = partner)
}

enum class ContactStatus { PENDING, TAKEN, DONE, EXHAUSTED, EXCLUDED }

/** Un cliente dentro de la base de una campaña. [callback] = se le prometió llamar en [nextAttemptAt]; [agentId], quién lo prometió. */
data class CampaignContact(
    val id: UUID, val campaignId: UUID, val customerId: UUID, val status: ContactStatus, val priority: Int, val attempts: Int, val nextAttemptAt: Instant,
    val callback: Boolean, val agentId: UUID?, val note: String?,
) {
    /** Cómo queda tras hablar, o intentar hablar, con la persona. */
    fun after(result: DispositionResult, retryMinutes: Int, maxAttempts: Int, now: Instant, promise: Promise?): CampaignContact = when {
        result == DispositionResult.CALLBACK && promise != null -> copy(status = ContactStatus.PENDING, nextAttemptAt = promise.at, callback = true, agentId = promise.agentId, note = promise.note)
        result != DispositionResult.NOT_REACHED -> copy(status = ContactStatus.DONE, callback = false, agentId = null)
        attempts >= maxAttempts -> copy(status = ContactStatus.EXHAUSTED, callback = false, agentId = null)
        else -> copy(status = ContactStatus.PENDING, nextAttemptAt = now + Duration.ofMinutes(retryMinutes.toLong()))
    }
}

/** Lo reciente de una campaña que marca sola. [answered] incluye a quien contestó y no encontró a nadie ([abandoned]). */
data class DialStats(val dialed: Int, val answered: Int, val abandoned: Int)

/**
 * Cuántas llamadas nuevas hacer ahora. POWER marca siempre [CampaignPlan.linesPerAgent] por persona libre. PREDICTIVE marca las que hacen falta para que conteste una,
 * según lo reciente, y vuelve a una por persona sin historia suficiente o si el abandono alcanza su máximo. [lastHour] = las que ya marcó en la última hora.
 */
fun CampaignPlan.linesToDial(free: Int, inFlight: Int, recent: DialStats, lastHour: Int = 0): Int {
    val perAgent = when {
        strategy != DialStrategy.PREDICTIVE -> linesPerAgent.toDouble()
        recent.dialed < 20 || recent.answered == 0 || recent.abandoned * 100 >= maxAbandonPercent * recent.answered -> 1.0
        else -> (recent.dialed.toDouble() / recent.answered).coerceAtMost(linesPerAgent.toDouble())
    }
    return minOf((free * perAgent).toInt() - inFlight, hourlyLimit?.minus(lastHour) ?: MAX_LAUNCH).coerceIn(0, MAX_LAUNCH)
}

private const val MAX_LAUNCH = 20

/** Compromiso de volver a llamar. Sin [agentId], lo cumple cualquiera de la cola. */
data class Promise(val at: Instant, val agentId: UUID?, val note: String?)

enum class InteractionStatus {
    /** DIALING: el sistema marca y todavía nadie atiende. */
    DIALING, WAITING, OFFERED, ACTIVE, WRAP_UP, CLOSED, ABANDONED, CANCELLED;

    val finished get() = this == CLOSED || this == ABANDONED || this == CANCELLED
}

/** [node] = nodo propio por el que pasa la voz; null = teléfono externo. [queued] = entró por la cola, así que cuenta para el nivel de servicio. [result] se copia al cerrar: cambiar la tipificación después no altera los reportes. */
data class Interaction(
    val id: UUID, val institutionId: UUID?, val campaignId: UUID, val queueId: UUID, val direction: Direction, val contactId: UUID?, val customerId: UUID?, val phone: String,
    val status: InteractionStatus, val agentId: UUID?, val createdAt: Instant, val queued: Boolean, val offeredAt: Instant? = null, val startedAt: Instant? = null, val endedAt: Instant? = null,
    val closedAt: Instant? = null, val dispositionId: UUID? = null, val dispositionVersion: Long? = null, val result: DispositionResult? = null, val formId: UUID? = null, val formVersion: Long? = null,
    val answers: Map<String, String>? = null, val notes: String? = null, val endReason: String? = null, val node: String? = null, val closeReason: String? = null,
)
