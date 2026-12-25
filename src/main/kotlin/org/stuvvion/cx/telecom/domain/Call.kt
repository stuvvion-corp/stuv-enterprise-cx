package org.stuvvion.cx.telecom.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.api.CallState

/** Dónde está quien llamó antes de llegar a una cola: elige en un menú, oye un mensaje o el aviso de que no se atiende, o deja un mensaje. */
enum class Stage { MENU, MESSAGE, CLOSED, VOICEMAIL }

/**
 * Una llamada por la central. [channel] es el tramo del cliente. [interactionId] null = de salida, una prueba; de entrada, no ha llegado a una cola.
 * [steps] cuenta los menús por los que pasó. [helperId] = compañero con quien habla quien atiende; [joined] = y también el cliente. [machine] = sonó el pitido de un contestador.
 */
data class Call(
    val id: UUID, val interactionId: UUID?, val inbound: Boolean, val phone: String, val ownNumber: String, val routeId: UUID?, val node: String, val channel: UUID, val memberId: UUID?,
    val state: CallState, val held: Boolean, val recorded: Boolean, val recordingPaused: Boolean, val createdAt: Instant, val answeredAt: Instant? = null, val endedAt: Instant? = null, val outcome: CallOutcome? = null,
    val stage: Stage? = null, val menuId: UUID? = null, val steps: Int = 0, val helperId: UUID? = null, val joined: Boolean = false, val detectMachines: Boolean = false, val machine: Boolean = false,
)

/** Un intento por una troncal. [cause] y [sipStatus] son los que dio la red. */
data class Attempt(
    val channel: UUID, val callId: UUID, val trunkId: UUID, val position: Int, val startedAt: Instant, val answeredAt: Instant? = null, val endedAt: Instant? = null, val cause: String? = null, val sipStatus: Int? = null,
)

/** Un mensaje en el buzón. [seconds] null = todavía graba, o quien llamó no dijo nada. */
data class Voicemail(
    val id: UUID, val institutionId: UUID?, val callId: UUID, val phone: String, val ownNumber: String, val file: String, val createdAt: Instant, val seconds: Int? = null, val attendedAt: Instant? = null,
    val attendedBy: String? = null, val note: String? = null, val deleted: Boolean = false,
)

/** Línea abierta de una persona. */
data class Line(val memberId: UUID, val node: String, val channel: UUID, val since: Instant)

/** Por qué no se completó un intento. */
data class Failure(val cause: String, val sipStatus: Int?) {
    val outcome: CallOutcome = when {
        // 401, 403 y 407 son del carrier (cuenta o IP sin autorizar), aunque la central los llame rechazo.
        sipStatus in CARRIER_REFUSALS -> CallOutcome.NO_LINES
        cause == "USER_BUSY" -> CallOutcome.BUSY
        cause in NOBODY -> CallOutcome.NO_ANSWER
        cause == "UNALLOCATED_NUMBER" || cause == "INVALID_NUMBER_FORMAT" || cause == "NUMBER_CHANGED" -> CallOutcome.INVALID_NUMBER
        cause == "CALL_REJECTED" -> CallOutcome.REJECTED
        cause == "ORIGINATOR_CANCEL" || cause == "NORMAL_CLEARING" -> CallOutcome.NOT_ATTENDED
        else -> CallOutcome.NO_LINES
    }

    /** Solo si falló el camino: a quien está ocupado o no contesta no se le vuelve a llamar por otro carrier. */
    val tryNextTrunk get() = outcome == CallOutcome.NO_LINES

    private companion object {
        val CARRIER_REFUSALS = setOf(401, 403, 407)
        val NOBODY = setOf("NO_ANSWER", "NO_USER_RESPONSE", "ALLOTTED_TIMEOUT", "USER_NOT_REGISTERED", "SUBSCRIBER_ABSENT")
    }
}
