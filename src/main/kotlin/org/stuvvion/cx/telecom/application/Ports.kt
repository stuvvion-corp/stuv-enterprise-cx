package org.stuvvion.cx.telecom.application

import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.application.StoredContent
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.api.MonitorMode
import org.stuvvion.cx.telecom.domain.Attempt
import org.stuvvion.cx.telecom.domain.Audio
import org.stuvvion.cx.telecom.domain.Call
import org.stuvvion.cx.telecom.domain.CarrierPlan
import org.stuvvion.cx.telecom.domain.ConfigKind
import org.stuvvion.cx.telecom.domain.ConfigVersion
import org.stuvvion.cx.telecom.domain.Configured
import org.stuvvion.cx.telecom.domain.Line
import org.stuvvion.cx.telecom.domain.MenuPlan
import org.stuvvion.cx.telecom.domain.NumberPlan
import org.stuvvion.cx.telecom.domain.RoutePlan
import org.stuvvion.cx.telecom.domain.SchedulePlan
import org.stuvvion.cx.telecom.domain.TrunkPlan
import org.stuvvion.cx.telecom.domain.Voicemail

/** Guardar devuelve false si la versión ya no es la que se leyó. */
interface TelecomConfigRepository {
    suspend fun carriers(tenantId: UUID): List<Configured<CarrierPlan>>
    suspend fun insertCarrier(tenantId: UUID, carrier: Configured<CarrierPlan>)
    suspend fun updateCarrier(tenantId: UUID, carrier: Configured<CarrierPlan>): Boolean

    suspend fun trunks(tenantId: UUID): List<Configured<TrunkPlan>>
    suspend fun insertTrunk(tenantId: UUID, trunk: Configured<TrunkPlan>)
    suspend fun updateTrunk(tenantId: UUID, trunk: Configured<TrunkPlan>): Boolean
    /** Contraseñas cifradas, por troncal. */
    suspend fun trunkSecrets(tenantId: UUID): Map<UUID, ByteArray>
    suspend fun saveTrunkSecret(tenantId: UUID, trunkId: UUID, secret: ByteArray?)

    suspend fun numbers(tenantId: UUID): List<Configured<NumberPlan>>
    suspend fun insertNumber(tenantId: UUID, number: Configured<NumberPlan>)
    suspend fun updateNumber(tenantId: UUID, number: Configured<NumberPlan>): Boolean

    suspend fun routes(tenantId: UUID): List<Configured<RoutePlan>>
    suspend fun insertRoute(tenantId: UUID, route: Configured<RoutePlan>)
    suspend fun updateRoute(tenantId: UUID, route: Configured<RoutePlan>): Boolean

    suspend fun menus(tenantId: UUID): List<Configured<MenuPlan>>
    suspend fun insertMenu(tenantId: UUID, menu: Configured<MenuPlan>)
    suspend fun updateMenu(tenantId: UUID, menu: Configured<MenuPlan>): Boolean

    suspend fun schedules(tenantId: UUID): List<Configured<SchedulePlan>>
    suspend fun insertSchedule(tenantId: UUID, schedule: Configured<SchedulePlan>)
    suspend fun updateSchedule(tenantId: UUID, schedule: Configured<SchedulePlan>): Boolean

    suspend fun audios(tenantId: UUID): List<Audio>
    suspend fun insertAudio(tenantId: UUID, audio: Audio, content: ByteArray)
    suspend fun audioContent(tenantId: UUID, id: UUID): ByteArray?

    suspend fun appendVersion(tenantId: UUID, kind: ConfigKind, id: UUID, version: Long, plan: Any, by: String, at: Instant)
    suspend fun versions(tenantId: UUID, kind: ConfigKind, id: UUID): List<ConfigVersion>
    /** Pone en fila los cambios de configuración que dependen unos de otros. */
    suspend fun lock(tenantId: UUID)
}

enum class VoiceWork { TRUNKS, OPEN, DIALER, RECORDINGS }

/** Lo único que se consulta fuera de un espacio: de quién es algo que la central nombra. */
interface VoiceDirectory {
    suspend fun ofChannel(channel: UUID): UUID?
    suspend fun ofNumber(phone: String): UUID?
    suspend fun ofTrunk(trunkId: UUID): UUID?
    suspend fun ofDevice(username: String): UUID?
    suspend fun tenantsWith(work: VoiceWork): List<UUID>
}

data class Device(val memberId: UUID, val username: String, val secret: ByteArray, val createdAt: Instant)
data class Recording(val id: UUID, val callId: UUID, val file: String, val startedAt: Instant, val seconds: Int?, val deleted: Boolean)
/** [entries] = veces que alguien salió de ese menú. [keys] = cuántas por tecla; [none] = sin marcar nada válido. [hungUp] = colgó mientras elegía. */
data class MenuReport(val menuId: UUID, val name: String, val entries: Long, val keys: Map<String, Long>, val none: Long, val hungUp: Long)
data class TrunkHealth(val trunkId: UUID, val node: String, val up: Boolean, val since: Instant)
data class TrunkTotals(val trunkId: UUID, val attempts: Long, val answered: Long, val failed: Long, val seconds: Long)
data class AttemptView(val attempt: Attempt, val phone: String, val inbound: Boolean, val test: Boolean, val trunkName: String, val outcome: CallOutcome?)

/** Lo que cambia mientras se habla. Orden de bloqueo: agente, interacción, contacto, llamada. */
interface CallRepository {
    suspend fun insert(tenantId: UUID, call: Call)
    suspend fun update(tenantId: UUID, call: Call)
    suspend fun lockOpen(tenantId: UUID, interactionId: UUID): Call?
    suspend fun lockByChannel(tenantId: UUID, channel: UUID): Call?
    /** Sin bloquear. */
    suspend fun latest(tenantId: UUID, interactionId: UUID): Call?
    suspend fun open(tenantId: UUID): List<Call>
    suspend fun openByTrunk(tenantId: UUID): Map<UUID, Int>

    suspend fun insert(tenantId: UUID, attempt: Attempt)
    suspend fun answerAttempt(tenantId: UUID, channel: UUID, at: Instant)
    suspend fun closeAttempt(tenantId: UUID, channel: UUID, at: Instant, cause: String, sipStatus: Int?)
    suspend fun attempts(tenantId: UUID, callId: UUID): List<Attempt>
    /** De más reciente a más antiguo. [failures] = solo los que no se completaron por culpa del camino. */
    suspend fun attempts(tenantId: UUID, trunkId: UUID?, failures: Boolean, limit: Int): List<AttemptView>
    suspend fun totals(tenantId: UUID, since: Instant): List<TrunkTotals>

    suspend fun lines(tenantId: UUID): List<Line>
    suspend fun line(tenantId: UUID, memberId: UUID): Line?
    /** Guarda la línea y devuelve la que sustituye. */
    suspend fun openLine(tenantId: UUID, line: Line): Line?
    /** false si ese canal ya no era la línea de nadie. */
    suspend fun closeLine(tenantId: UUID, channel: UUID): Line?

    suspend fun device(tenantId: UUID, memberId: UUID): Device?
    suspend fun deviceNamed(tenantId: UUID, username: String): Device?
    suspend fun saveDevice(tenantId: UUID, device: Device)

    suspend fun insert(tenantId: UUID, recording: Recording)
    suspend fun recordings(tenantId: UUID, interactionId: UUID): List<Recording>
    suspend fun finishRecording(tenantId: UUID, file: String, seconds: Int)
    suspend fun recordingsBefore(tenantId: UUID, before: Instant, limit: Int): List<Recording>
    /** Grabaciones terminadas que siguen sin cifrar. Una sin final conocido cuenta como terminada si empezó antes de [abandoned]. */
    suspend fun unsealed(tenantId: UUID, abandoned: Instant, limit: Int): List<Recording>
    /** false = se eliminó mientras tanto. */
    suspend fun markSealed(tenantId: UUID, recordingId: UUID, at: Instant): Boolean
    suspend fun markDeleted(tenantId: UUID, recordingId: UUID, at: Instant)

    suspend fun insertChoice(tenantId: UUID, call: Call, key: String?, at: Instant)
    /** Por menú, solo los que recibieron llamadas. El nombre lo pone quien lo pide. */
    suspend fun choices(tenantId: UUID, from: Instant, to: Instant): List<MenuReport>

    suspend fun insert(tenantId: UUID, voicemail: Voicemail)
    /** null = ya estaba terminado. */
    suspend fun finishVoicemail(tenantId: UUID, file: String, seconds: Int): Voicemail?
    /** De más reciente a más antiguo, los que tienen algo que oír. */
    suspend fun voicemails(tenantId: UUID, scope: InstitutionScope, pending: Boolean, limit: Int): List<Voicemail>
    suspend fun voicemail(tenantId: UUID, id: UUID): Voicemail?
    /** false = ya lo atendió otra persona. */
    suspend fun attendVoicemail(tenantId: UUID, id: UUID, by: String, note: String?, at: Instant): Boolean
    suspend fun voicemailsBefore(tenantId: UUID, before: Instant, limit: Int): List<Voicemail>
    /** Los que ya se pueden cifrar: terminados, o que quedaron sin terminar antes de [abandoned]. */
    suspend fun unsealedVoicemails(tenantId: UUID, abandoned: Instant, limit: Int): List<Voicemail>
    /** false = se eliminó mientras tanto. */
    suspend fun markVoicemailSealed(tenantId: UUID, id: UUID, at: Instant): Boolean
    suspend fun markVoicemailDeleted(tenantId: UUID, id: UUID, at: Instant)

    suspend fun health(tenantId: UUID): List<TrunkHealth>
    /** true si es un cambio. */
    suspend fun saveHealth(tenantId: UUID, health: TrunkHealth): Boolean
    suspend fun healthLog(tenantId: UUID, limit: Int): List<TrunkHealth>
}

/** Un nodo de voz. [webUrl] es la dirección que usa el navegador; [deviceAddress], la de los teléfonos SIP. */
data class VoiceNode(val name: String, val up: Boolean, val since: Instant?, val webUrl: String?, val deviceAddress: String?)

/** Órdenes a la central. Los canales son UUID nuestros o suyos; los teléfonos van ya normalizados. */
sealed interface Order {
    /** Marca por la troncal. Al contestar, el canal queda en espera de la siguiente orden. [secure] = sin audio cifrado no hay llamada. [detectMachines] = avisa si suena el pitido de un contestador. */
    data class Dial(val channel: UUID, val gateway: String, val number: String, val callerId: String, val timeout: Duration, val secure: Boolean = false, val detectMachines: Boolean = false) : Order
    /** Tono de llamada para quien espera a que contesten. */
    data class Ringback(val line: UUID) : Order
    data class Connect(val line: UUID, val channel: UUID) : Order
    /** El cliente espera con música y las dos líneas hablan entre ellas. */
    data class Consult(val line: UUID, val helper: UUID, val channel: UUID) : Order
    /** El cliente vuelve con [line], y [helper] habla con los dos. */
    data class Join(val line: UUID, val helper: UUID, val channel: UUID) : Order
    /** Contesta, reproduce [greeting], da un tono y graba en [file] hasta que cuelguen, callen o pasen [seconds]. */
    data class TakeMessage(val channel: UUID, val greeting: String, val file: String, val seconds: Int) : Order
    /** Contesta, si hacía falta, y deja música. */
    data class Music(val channel: UUID) : Order
    /** Contesta, reproduce [file] y espera una de las [keys]; el canal vuelve con [step] y lo que marcó. Sin teclas, vuelve al terminar el audio. */
    data class Menu(val channel: UUID, val step: Int, val file: String, val keys: Set<String>, val seconds: Int, val attempts: Int) : Order
    /** Contesta, reproduce [file] y cuelga. */
    data class Announce(val channel: UUID, val file: String) : Order
    data class Hangup(val channel: UUID, val refuse: Boolean = false) : Order
    data class Record(val channel: UUID, val file: String) : Order
    data class PauseRecording(val channel: UUID, val file: String, val paused: Boolean) : Order
    data class StopRecording(val channel: UUID, val file: String) : Order
    data class Digits(val channel: UUID, val digits: String) : Order
    data class Spy(val line: UUID, val channel: UUID, val mode: MonitorMode) : Order
    /** Deja la línea en silencio, lista para la siguiente llamada. */
    data class Rest(val line: UUID) : Order
    /** Un tono de prueba y cuelga. */
    data class TestTone(val channel: UUID) : Order
    /** Vuelve a leer las troncales. [dropped] = nombres que ya no valen. */
    data class ReloadTrunks(val dropped: Set<String>) : Order
}

interface VoiceSwitch {
    /** En orden de preferencia. */
    fun nodes(): List<VoiceNode>
    /** Sale cuando la transacción en curso termina bien; si se deshace, no sale. */
    suspend fun order(node: String, order: Order)
    /** null = el nodo no responde. */
    suspend fun exists(node: String, channel: UUID): Boolean?
}

/** Lo que cuenta la central. */
sealed interface SwitchEvent {
    data class Online(val node: String) : SwitchEvent
    data class LineOpened(val node: String, val channel: UUID, val tenantId: UUID, val memberId: UUID) : SwitchEvent
    data class Arrived(val node: String, val channel: UUID, val dialed: String, val from: String?, val sourceIp: String, val encrypted: Boolean, val secureAudio: Boolean) : SwitchEvent
    /** Salió de un menú. [key] null = no marcó nada válido. */
    data class Chose(val channel: UUID, val step: Int, val key: String?) : SwitchEvent
    data class Ringing(val channel: UUID) : SwitchEvent
    data class Answered(val channel: UUID) : SwitchEvent
    /** [failed] = la orden no se pudo ejecutar, así que quizá el canal ni existió. */
    data class HungUp(val channel: UUID, val cause: String, val sipStatus: Int?, val failed: Boolean = false) : SwitchEvent
    data class Machine(val channel: UUID) : SwitchEvent
    data class Recorded(val channel: UUID, val file: String, val seconds: Int) : SwitchEvent
    data class TrunkState(val node: String, val trunkId: UUID, val up: Boolean) : SwitchEvent
}

/** Convierte un texto en audio para los menús. */
interface SpeechMaker {
    /** false = no hay proveedor configurado. */
    val ready: Boolean
    /** WAV que la central sabe reproducir. */
    suspend fun speak(text: String): ByteArray
}

/** Carpeta que comparten CX y el nodo de voz. */
interface RecordingStore {
    /** false = no hay carpeta. */
    val ready: Boolean
    fun save(file: String, content: ByteArray)
    /** Crea la carpeta de un mensaje del buzón: ahí la central no la crea, como sí hace con las grabaciones. */
    fun prepare(file: String)
    /** null si el archivo ya no está. */
    fun find(file: String): Path?
    fun delete(file: String)
    /** Una grabación, para leerla entera o por partes. */
    suspend fun recording(tenantId: UUID, file: String): StoredContent?
    /** Reemplaza la grabación por la cifrada. false = todavía no se puede. */
    suspend fun seal(tenantId: UUID, file: String): Boolean
}
