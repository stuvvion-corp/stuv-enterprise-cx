package org.stuvvion.cx.telecom.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.shared.application.StoredContent
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.api.CallState
import org.stuvvion.cx.telecom.api.DialRequest
import org.stuvvion.cx.telecom.api.LineView
import org.stuvvion.cx.telecom.api.MonitorMode
import org.stuvvion.cx.telecom.api.RecordingView
import org.stuvvion.cx.telecom.api.Telephony
import org.stuvvion.cx.telecom.api.UnattendedCall
import org.stuvvion.cx.telecom.api.VoiceView
import org.stuvvion.cx.telecom.domain.Attempt
import org.stuvvion.cx.telecom.domain.Call
import org.stuvvion.cx.telecom.domain.Configured
import org.stuvvion.cx.telecom.domain.RoutePlan
import org.stuvvion.cx.telecom.domain.TrunkPlan
import org.stuvvion.cx.telecom.domain.bestFor

/** El nombre de la troncal en la central incluye su versión: cambiarla crea otra y las llamadas en curso no se cortan. */
fun gatewayName(trunk: Configured<TrunkPlan>) = "${trunk.id}.${trunk.version}"

/** Elige por dónde sale cada llamada y da las órdenes a la central. */
class TelephonyService(private val calls: CallRepository, private val config: TelecomConfigRepository, private val switch: VoiceSwitch, private val store: RecordingStore, private val clock: Clock) : Telephony {

    override suspend fun lines(tenantId: UUID): Map<UUID, LineView> {
        val up = switch.nodes().filter { it.up }.map { it.name }.toSet()
        return if (up.isEmpty()) emptyMap() else calls.lines(tenantId).filter { it.node in up }.associate { it.memberId to LineView(it.node, it.since) }
    }

    override suspend fun line(tenantId: UUID, memberId: UUID): LineView? {
        val up = switch.nodes().filter { it.up }.map { it.name }.toSet()
        return if (up.isEmpty()) null else calls.line(tenantId, memberId)?.takeIf { it.node in up }?.let { LineView(it.node, it.since) }
    }

    // ---- salida ----
    override suspend fun hasRoute(tenantId: UUID, campaignId: UUID) = config.routes(tenantId).any { it.plan.active && (it.plan.campaignId == null || it.plan.campaignId == campaignId) }

    override suspend fun dial(tenantId: UUID, request: DialRequest): String? {
        val node = line(tenantId, request.near)?.node ?: return null
        val route = config.routes(tenantId).bestFor(request.phone, request.campaignId) ?: return null
        val number = config.numbers(tenantId).first { it.id == route.plan.numberId }.plan
        if (!number.active) return null
        val trunk = nextTrunk(tenantId, route, node, emptySet()) ?: return null
        val now = clock.instant()
        val call = Call(
            UUID.randomUUID(), request.interactionId, false, request.phone, number.phone, route.id, node, UUID.randomUUID(), request.memberId, CallState.DIALING, held = false, recorded = request.recorded,
            recordingPaused = false, createdAt = now, detectMachines = request.detectMachines,
        )
        calls.insert(tenantId, call)
        attempt(tenantId, call, trunk, 1, now)
        request.memberId?.let { member -> switch.order(node, Order.Ringback(channelOf(tenantId, member)!!)) }
        return node
    }

    /** Prueba una troncal concreta: marca, y si contestan suena un tono. Sin rutas alternativas, para no esconder el fallo. */
    suspend fun test(tenantId: UUID, trunk: Configured<TrunkPlan>, ownNumber: String, phone: String): Call {
        val node = switch.nodes().firstOrNull { it.up } ?: throw ConflictException("Ningún nodo de voz responde.")
        val now = clock.instant()
        val call = Call(UUID.randomUUID(), null, false, phone, ownNumber, null, node.name, UUID.randomUUID(), null, CallState.DIALING, held = false, recorded = false, recordingPaused = false, createdAt = now)
        calls.insert(tenantId, call)
        attempt(tenantId, call, trunk, 1, now)
        return call
    }

    /** Sigue con la siguiente troncal de la ruta. false = no queda ninguna. */
    suspend fun tryAgain(tenantId: UUID, call: Call): Boolean {
        val route = call.routeId?.let { id -> config.routes(tenantId).find { it.id == id } } ?: return false
        val tried = calls.attempts(tenantId, call.id)
        val trunk = nextTrunk(tenantId, route, call.node, tried.map { it.trunkId }.toSet()) ?: return false
        val next = call.copy(channel = UUID.randomUUID(), state = CallState.DIALING)
        calls.update(tenantId, next)
        attempt(tenantId, next, trunk, tried.size + 1, clock.instant())
        return true
    }

    /** La primera de la ruta que está activa, responde y tiene sitio. */
    private suspend fun nextTrunk(tenantId: UUID, route: Configured<RoutePlan>, node: String, tried: Set<UUID>): Configured<TrunkPlan>? {
        val carriers = config.carriers(tenantId).filter { it.plan.active }.map { it.id }.toSet()
        val trunks = config.trunks(tenantId).filter { it.plan.active && it.plan.carrierId in carriers }.associateBy { it.id }
        val down = calls.health(tenantId).filter { it.node == node && !it.up }.map { it.trunkId }.toSet()
        val busy = calls.openByTrunk(tenantId)
        return route.plan.trunkIds.filter { it !in tried && it !in down }.mapNotNull { trunks[it] }.firstOrNull { (busy[it.id] ?: 0) < it.plan.maxCalls }
    }

    private suspend fun attempt(tenantId: UUID, call: Call, trunk: Configured<TrunkPlan>, position: Int, now: Instant) {
        calls.insert(tenantId, Attempt(call.channel, call.id, trunk.id, position, now))
        switch.order(call.node, Order.Dial(call.channel, gatewayName(trunk), trunk.plan.dialed(call.phone), trunk.plan.written(call.ownNumber), RING_TIME, trunk.plan.secureAudio, call.detectMachines))
    }

    // ---- durante la llamada ----
    override suspend fun connect(tenantId: UUID, interactionId: UUID, memberId: UUID, recorded: Boolean) {
        val call = calls.lockOpen(tenantId, interactionId) ?: throw ConflictException("Quien llamaba ya colgó.")
        val line = calls.line(tenantId, memberId)?.takeIf { it.node == call.node } ?: throw ConflictException("Conecta tu teléfono para atender esta llamada.")
        val joined = call.copy(memberId = memberId, recorded = recorded, held = false)
        calls.update(tenantId, joined)
        join(tenantId, joined, line.channel)
    }

    suspend fun join(tenantId: UUID, call: Call, line: UUID) {
        switch.order(call.node, Order.Connect(line, call.channel))
        if (!call.recorded) return
        val now = clock.instant()
        val id = UUID.randomUUID()
        val file = "$tenantId/${now.atOffset(ZoneOffset.UTC).toLocalDate()}/$id.wav"
        calls.insert(tenantId, Recording(id, call.id, file, now, null, false))
        switch.order(call.node, Order.Record(call.channel, file))
    }

    /** Solo da la orden: la llamada termina cuando la central lo confirma. */
    override suspend fun hangup(tenantId: UUID, interactionId: UUID) {
        calls.latest(tenantId, interactionId)?.takeIf { it.state != CallState.ENDED }?.let { switch.order(it.node, Order.Hangup(it.channel)) }
    }

    override suspend fun hold(tenantId: UUID, interactionId: UUID, held: Boolean) {
        val call = talking(tenantId, interactionId)
        if (call.helperId != null) throw ConflictException("Termina primero la conversación con tu compañero.")
        if (call.held == held) return
        calls.update(tenantId, call.copy(held = held))
        val line = channelOf(tenantId, call.memberId!!) ?: throw ConflictException("Tu teléfono no está conectado.")
        switch.order(call.node, if (held) Order.Music(call.channel) else Order.Connect(line, call.channel))
    }

    override suspend fun digits(tenantId: UUID, interactionId: UUID, digits: String) {
        if (!DIGITS.matches(digits)) throw InvalidInputException("Se pueden enviar de 1 a 20 dígitos, * o #.")
        val call = talking(tenantId, interactionId)
        switch.order(call.node, Order.Digits(call.channel, digits))
    }

    override suspend fun pauseRecording(tenantId: UUID, interactionId: UUID, paused: Boolean) {
        val call = talking(tenantId, interactionId)
        if (!call.recorded) throw ConflictException("Esta llamada no se graba.")
        if (call.recordingPaused == paused) return
        calls.update(tenantId, call.copy(recordingPaused = paused))
        switch.order(call.node, Order.PauseRecording(call.channel, fileOf(tenantId, interactionId, call), paused))
    }

    override suspend fun transfer(tenantId: UUID, fromInteraction: UUID, toInteraction: UUID, memberId: UUID?, recorded: Boolean) {
        val call = talking(tenantId, fromInteraction)
        val now = clock.instant()
        calls.update(tenantId, call.copy(state = CallState.ENDED, endedAt = now, outcome = CallOutcome.TRANSFERRED, helperId = null, joined = false))
        val next = call.copy(
            id = UUID.randomUUID(), interactionId = toInteraction, inbound = true, memberId = memberId, held = false, recorded = recorded && memberId != null, recordingPaused = false, createdAt = now, answeredAt = now,
            helperId = null, joined = false,
        )
        calls.insert(tenantId, next)
        // La espera no se graba, y quien atienda después empieza su propia grabación.
        if (call.recorded) switch.order(call.node, Order.StopRecording(call.channel, fileOf(tenantId, fromInteraction, call)))
        if (memberId == null) switch.order(call.node, Order.Music(call.channel))
        else join(tenantId, next, channelOf(tenantId, memberId) ?: throw ConflictException("Tu compañero se quedó sin teléfono."))
    }

    // ---- con un compañero ----
    override suspend fun consult(tenantId: UUID, interactionId: UUID, memberId: UUID) {
        val call = talking(tenantId, interactionId)
        if (call.helperId != null) throw ConflictException("Ya estás hablando con un compañero.")
        val (line, helper) = lineOf(tenantId, call, call.memberId!!) to lineOf(tenantId, call, memberId)
        calls.update(tenantId, call.copy(held = true, helperId = memberId))
        switch.order(call.node, Order.Consult(line, helper, call.channel))
    }

    override suspend fun conference(tenantId: UUID, interactionId: UUID) {
        val call = talking(tenantId, interactionId)
        val helper = call.helperId ?: throw ConflictException("Consulta primero a un compañero.")
        if (call.joined) return
        val lines = lineOf(tenantId, call, call.memberId!!) to lineOf(tenantId, call, helper)
        calls.update(tenantId, call.copy(held = false, joined = true))
        switch.order(call.node, Order.Join(lines.first, lines.second, call.channel))
    }

    override suspend fun dismiss(tenantId: UUID, interactionId: UUID, back: Boolean) {
        val call = calls.lockOpen(tenantId, interactionId)?.takeIf { it.helperId != null } ?: return
        calls.update(tenantId, call.copy(held = false, helperId = null, joined = false))
        // De a tres, el cliente ya habla con quien lo atiende: basta con que el compañero se vaya.
        if (back && !call.joined) channelOf(tenantId, call.memberId!!)?.let { switch.order(call.node, Order.Connect(it, call.channel)) }
    }

    override suspend fun talk(tenantId: UUID, memberId: UUID, other: UUID) {
        val line = calls.line(tenantId, memberId) ?: throw ConflictException("Tu teléfono no está conectado.")
        val partner = calls.line(tenantId, other)?.takeIf { it.node == line.node } ?: throw ConflictException("Tu compañero no tiene el teléfono conectado.")
        switch.order(line.node, Order.Connect(line.channel, partner.channel))
    }

    override suspend fun rest(tenantId: UUID, memberId: UUID) { calls.line(tenantId, memberId)?.let { switch.order(it.node, Order.Rest(it.channel)) } }

    private suspend fun lineOf(tenantId: UUID, call: Call, memberId: UUID): UUID =
        calls.line(tenantId, memberId)?.takeIf { it.node == call.node }?.channel ?: throw ConflictException("Los dos necesitan tener el teléfono conectado.")

    override suspend fun monitor(tenantId: UUID, supervisorId: UUID, interactionId: UUID, mode: MonitorMode) {
        val call = talking(tenantId, interactionId)
        val line = calls.line(tenantId, supervisorId)?.takeIf { it.node == call.node } ?: throw ConflictException("Conecta tu teléfono para escuchar.")
        // Se escucha el tramo del cliente y no la línea de quien atiende: así termina con esta llamada y no sigue con la próxima.
        switch.order(call.node, Order.Spy(line.channel, call.channel, mode))
    }

    override suspend fun stopMonitoring(tenantId: UUID, supervisorId: UUID) {
        calls.line(tenantId, supervisorId)?.let { switch.order(it.node, Order.Rest(it.channel)) }
    }

    // ---- consultas ----
    override suspend fun voice(tenantId: UUID, interactionId: UUID): VoiceView? = calls.latest(tenantId, interactionId)?.let { c ->
        VoiceView(c.state, c.state == CallState.ANSWERED && c.memberId != null, c.held, c.recorded, c.recorded && !c.recordingPaused && c.state == CallState.ANSWERED, c.answeredAt, c.outcome, c.machine, c.joined)
    }

    override suspend fun unattended(tenantId: UUID): List<UnattendedCall> =
        calls.open(tenantId).filter { !it.inbound && it.interactionId != null && it.memberId == null && it.state == CallState.ANSWERED }.map { UnattendedCall(it.interactionId!!, it.node, it.answeredAt!!) }

    override suspend fun recordings(tenantId: UUID, interactionId: UUID): List<RecordingView> =
        calls.recordings(tenantId, interactionId).map { RecordingView(it.id, it.startedAt, it.seconds, it.seconds != null && !it.deleted) }

    override suspend fun recordingFile(tenantId: UUID, interactionId: UUID, recordingId: UUID): StoredContent? =
        calls.recordings(tenantId, interactionId).find { it.id == recordingId && it.seconds != null && !it.deleted }?.let { store.recording(tenantId, it.file) }

    suspend fun channelOf(tenantId: UUID, memberId: UUID): UUID? = calls.line(tenantId, memberId)?.channel

    private suspend fun fileOf(tenantId: UUID, interactionId: UUID, call: Call) = calls.recordings(tenantId, interactionId).last { it.callId == call.id }.file

    private suspend fun talking(tenantId: UUID, interactionId: UUID): Call =
        calls.lockOpen(tenantId, interactionId)?.takeIf { it.state == CallState.ANSWERED && it.memberId != null } ?: throw ConflictException("La llamada no está en curso.")

    private companion object {
        val RING_TIME: Duration = Duration.ofSeconds(35)
        val DIGITS = Regex("[0-9*#]{1,20}")
    }
}
