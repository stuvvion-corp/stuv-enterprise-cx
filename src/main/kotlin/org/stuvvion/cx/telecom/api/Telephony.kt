package org.stuvvion.cx.telecom.api

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.application.StoredContent

/**
 * Cómo terminó una llamada, sin depender del carrier. NO_LINES: falló la telefonía, no la persona llamada.
 * MACHINE: contestó un contestador automático. VOICEMAIL: dejó un mensaje, o pudo dejarlo.
 * Sin llegar a una cola: OUT_OF_HOURS, oyó que no se atiende; INFORMED, oyó el mensaje de una opción; LEFT_MENU, terminó en el menú.
 */
enum class CallOutcome {
    TALKED, BUSY, NO_ANSWER, INVALID_NUMBER, REJECTED, NOT_ATTENDED, TRANSFERRED, NO_LINES, OUT_OF_HOURS, INFORMED, LEFT_MENU, VOICEMAIL, MACHINE
}

enum class CallState { DIALING, RINGING, ANSWERED, ENDED }

/** Lo que el escritorio muestra de la voz de una llamada. [recording] = se está grabando en este momento. [machine] = parece un contestador automático. [joined] = hablan tres. */
data class VoiceView(val state: CallState, val connected: Boolean, val held: Boolean, val recorded: Boolean, val recording: Boolean, val answeredAt: Instant?, val outcome: CallOutcome?, val machine: Boolean = false, val joined: Boolean = false)

/** Línea abierta de una persona. */
data class LineView(val node: String, val since: Instant)

/** Llamada de salida. [memberId] null = marca el sistema y se busca quién la atiende cuando contesten. [near] = persona cuyo nodo se usa. [detectMachines] = avisa si contesta un contestador. */
data class DialRequest(val interactionId: UUID, val campaignId: UUID, val phone: String, val recorded: Boolean, val near: UUID, val memberId: UUID?, val detectMachines: Boolean = false)

data class RecordingView(val id: UUID, val startedAt: Instant, val seconds: Int?, val available: Boolean)

/** LISTEN: solo oye. WHISPER: además le habla a quien atiende. BARGE: hablan los tres. */
enum class MonitorMode { LISTEN, WHISPER, BARGE }

/**
 * La voz de las llamadas, para otros contextos. Se llama dentro de la transacción del tenant; las órdenes a la central salen cuando esta termina bien.
 * Cada llamada se identifica por su interacción.
 */
interface Telephony {
    /** Personas con línea abierta en un nodo que responde. */
    suspend fun lines(tenantId: UUID): Map<UUID, LineView>
    suspend fun line(tenantId: UUID, memberId: UUID): LineView?
    /** ¿Hay una ruta activa para las llamadas de esa campaña? */
    suspend fun hasRoute(tenantId: UUID, campaignId: UUID): Boolean
    /** Marca si hay por dónde. Devuelve el nodo, o null si no hay línea, ruta o troncal disponible. */
    suspend fun dial(tenantId: UUID, request: DialRequest): String?
    /** Une a la persona con una llamada que espera. Falla si su línea no está abierta en el mismo nodo. */
    suspend fun connect(tenantId: UUID, interactionId: UUID, memberId: UUID, recorded: Boolean)
    suspend fun hangup(tenantId: UUID, interactionId: UUID)
    /** La última llamada de esa interacción; null si no pasó por la central. */
    suspend fun voice(tenantId: UUID, interactionId: UUID): VoiceView?
    suspend fun hold(tenantId: UUID, interactionId: UUID, held: Boolean)
    suspend fun digits(tenantId: UUID, interactionId: UUID, digits: String)
    /** Deja de grabar, o sigue, para no guardar datos como el número de una tarjeta. */
    suspend fun pauseRecording(tenantId: UUID, interactionId: UUID, paused: Boolean)
    /** Pasa el cliente a otra interacción. Espera con música, o sigue en el momento con [memberId] si ya hablaba con quien lo atendía. */
    suspend fun transfer(tenantId: UUID, fromInteraction: UUID, toInteraction: UUID, memberId: UUID? = null, recorded: Boolean = false)
    /** El cliente espera con música mientras quien atiende habla con [memberId]. */
    suspend fun consult(tenantId: UUID, interactionId: UUID, memberId: UUID)
    /** Después de [consult], hablan los tres. */
    suspend fun conference(tenantId: UUID, interactionId: UUID)
    /** Se va el compañero. [back] = el cliente vuelve con quien lo atendía. */
    suspend fun dismiss(tenantId: UUID, interactionId: UUID, back: Boolean)
    /** Une las líneas de dos personas, sin cliente. */
    suspend fun talk(tenantId: UUID, memberId: UUID, other: UUID)
    /** Deja en silencio la línea de una persona; nada si no está conectada. */
    suspend fun rest(tenantId: UUID, memberId: UUID)
    suspend fun monitor(tenantId: UUID, supervisorId: UUID, interactionId: UUID, mode: MonitorMode)
    suspend fun stopMonitoring(tenantId: UUID, supervisorId: UUID)
    /** Llamadas de salida ya contestadas que todavía no tienen con quién hablar. */
    suspend fun unattended(tenantId: UUID): List<UnattendedCall>
    suspend fun recordings(tenantId: UUID, interactionId: UUID): List<RecordingView>
    /** null si no existe, sigue grabándose o ya se borró. */
    suspend fun recordingFile(tenantId: UUID, interactionId: UUID, recordingId: UUID): StoredContent?
}

data class UnattendedCall(val interactionId: UUID, val node: String, val answeredAt: Instant)

/** [phone] null = número oculto. */
data class IncomingCall(val campaignId: UUID, val phone: String?, val node: String)

/** Lo que la telefonía pregunta y avisa a quien reparte las llamadas. Se llama dentro de la transacción del tenant. */
interface CallDesk {
    /** null = se puede conectar un número a esa campaña; si no, por qué no. */
    suspend fun whyNotInbound(tenantId: UUID, campaignId: UUID): String?
    suspend fun institutionOf(tenantId: UUID, campaignId: UUID): UUID?
    /** Una persona se quedó sin teléfono: si hablaba con un compañero, eso termina. */
    suspend fun lineLost(tenantId: UUID, memberId: UUID)
    /** Pone la llamada en cola y devuelve su interacción; null = no se atiende ahora. */
    suspend fun arrived(tenantId: UUID, call: IncomingCall): UUID?
    /** Contestaron una llamada que marcó el sistema. Le da a alguien si hay quién. */
    suspend fun answered(tenantId: UUID, interactionId: UUID)
    /** Llamadas del marcador que contestaron y siguen sin nadie. */
    suspend fun unattended(tenantId: UUID): List<UUID>
    /** Vuelve a buscar a alguien para una de [unattended]; si ya esperó demasiado, cuelga. */
    suspend fun retry(tenantId: UUID, interactionId: UUID)
    /** Una vuelta del marcador automático: marca lo que haga falta. */
    suspend fun pace(tenantId: UUID)
    /** [spoke] = la persona llamada llegó a contestar. */
    suspend fun ended(tenantId: UUID, interactionId: UUID, outcome: CallOutcome, spoke: Boolean)
}
