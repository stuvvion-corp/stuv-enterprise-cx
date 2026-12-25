package org.stuvvion.cx.telecom.application

import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.telecom.api.CallDesk
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.api.CallState
import org.stuvvion.cx.telecom.domain.Attempt
import org.stuvvion.cx.telecom.domain.Call
import org.stuvvion.cx.telecom.domain.Failure
import org.stuvvion.cx.telecom.domain.Line
import org.stuvvion.cx.telecom.domain.Stage
import org.stuvvion.cx.telecom.domain.Transport
import org.stuvvion.cx.telecom.domain.arrivingPhone

/**
 * Lleva a la base lo que cuenta la central. Todas las réplicas reciben los mismos eventos: cada paso comprueba el estado y repetirlo no cambia nada.
 * Lo que toca a la vez la llamada y el reparto va en dos transacciones, para bloquear siempre en el mismo orden que el escritorio.
 */
class SwitchEvents(
    private val calls: CallRepository, private val config: TelecomConfigRepository, private val directory: VoiceDirectory, private val telephony: TelephonyService, private val desk: CallDesk,
    private val switch: VoiceSwitch, private val journey: CallerJourney, private val notices: Notices, private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun handle(event: SwitchEvent) {
        when (event) {
            is SwitchEvent.Online -> { switch.order(event.node, Order.ReloadTrunks(emptySet())); sweep() }
            is SwitchEvent.LineOpened -> lineOpened(event)
            is SwitchEvent.Arrived -> arrived(event)
            is SwitchEvent.Chose -> directory.ofChannel(event.channel)?.let { t -> tx.inTenant(t) { journey.chose(t, event.channel, event.step, event.key) } }
            is SwitchEvent.Ringing -> inTenantOf(event.channel) { t -> calls.lockByChannel(t, event.channel)?.takeIf { it.state == CallState.DIALING }?.let { calls.update(t, it.copy(state = CallState.RINGING)) } }
            is SwitchEvent.Answered -> answered(event.channel)
            is SwitchEvent.HungUp -> hungUp(event)
            is SwitchEvent.Machine -> inTenantOf(event.channel) { t -> machine(t, event.channel) }
            is SwitchEvent.Recorded -> tenantOfFile(event.file)?.let { t -> tx.inTenant(t) { recorded(t, event) } }
            is SwitchEvent.TrunkState -> directory.ofTrunk(event.trunkId)?.let { t -> tx.inTenant(t) { trunkChanged(t, event) } }
        }
    }

    /** Si nadie atiende todavía, se cuelga. Con alguien al habla solo se le avisa: un pitido suelto no corta a un cliente. */
    private suspend fun machine(tenant: UUID, channel: UUID) {
        val call = calls.lockByChannel(tenant, channel)?.takeIf { it.detectMachines && !it.machine && it.state == CallState.ANSWERED } ?: return
        calls.update(tenant, call.copy(machine = true))
        if (call.memberId == null) switch.order(call.node, Order.Hangup(channel))
    }

    private suspend fun recorded(tenant: UUID, event: SwitchEvent.Recorded) {
        if (!isVoicemail(event.file)) return calls.finishRecording(tenant, event.file, event.seconds)
        val left = calls.finishVoicemail(tenant, event.file, event.seconds)?.takeIf { it.seconds!! >= SHORTEST } ?: return
        notices.tellThoseWith(tenant, Permission.CONTACT_SUPERVISE, left.institutionId, "Hay un mensaje nuevo en el buzón de voz (${left.seconds} s).", NoticeSubject("voicemail", left.id))
    }

    /** El primer estado de una troncal que funciona no es noticia. */
    private suspend fun trunkChanged(tenant: UUID, event: SwitchEvent.TrunkState) {
        val known = calls.health(tenant).any { it.trunkId == event.trunkId && it.node == event.node }
        if (!calls.saveHealth(tenant, TrunkHealth(event.trunkId, event.node, event.up, clock.instant())) || (event.up && !known)) return
        val trunk = config.trunks(tenant).find { it.id == event.trunkId && it.plan.active } ?: return
        val left = config.routes(tenant).filter { r -> r.plan.active && trunk.id in r.plan.trunkIds }.filter { r -> r.plan.trunkIds.none { it != trunk.id && working(tenant, it, event.node) } }
        val effect = if (event.up || left.isEmpty()) "" else " Sin salida por ahora: ${left.joinToString(", ") { it.plan.name }}."
        val text = "La troncal «${trunk.plan.name}» ${if (event.up) "volvió a responder" else "dejó de responder"} en ${event.node}.$effect"
        notices.tellThoseWith(tenant, Permission.TELEPHONY_MANAGE, null, text, NoticeSubject("telephony_trunk", trunk.id))
    }

    private suspend fun working(tenant: UUID, trunkId: UUID, node: String) =
        config.trunks(tenant).any { it.id == trunkId && it.plan.active } && calls.health(tenant).none { it.trunkId == trunkId && it.node == node && !it.up }

    private suspend fun lineOpened(event: SwitchEvent.LineOpened) {
        val replaced = tx.inTenant(event.tenantId) { calls.openLine(event.tenantId, Line(event.memberId, event.node, event.channel, clock.instant())) }
        if (replaced != null && replaced.channel != event.channel) switch.order(replaced.node, Order.Hangup(replaced.channel))
    }

    private suspend fun arrived(event: SwitchEvent.Arrived) {
        val phone = arrivingPhone(event.dialed)
        val tenant = phone?.let { directory.ofNumber(it) }
        val accepted = if (tenant == null || directory.ofChannel(event.channel) != null) tenant != null else tx.inTenant(tenant) { accept(tenant, phone, event) }
        if (!accepted) switch.order(event.node, Order.Hangup(event.channel, refuse = true))
    }

    private suspend fun accept(tenant: UUID, phone: String, event: SwitchEvent.Arrived): Boolean {
        val number = config.numbers(tenant).find { it.plan.phone == phone && it.plan.active }?.plan ?: return false
        val trunk = config.trunks(tenant).find { it.id == number.trunkId && it.plan.active } ?: return false
        // Otra troncal del mismo carrier también vale: es por donde entrega las llamadas cuando la principal falla.
        val source = config.trunks(tenant).filter { it.plan.active && it.plan.carrierId == trunk.plan.carrierId && it.plan.accepts(event.sourceIp) }.minByOrNull { it.id != trunk.id } ?: return false
        if (config.carriers(tenant).none { it.id == trunk.plan.carrierId && it.plan.active }) return false
        // Una troncal cifrada no admite llamadas sin cifrar, aunque vengan de la IP del carrier.
        if ((source.plan.transport == Transport.TLS && !event.encrypted) || (source.plan.secureAudio && !event.secureAudio)) return false
        if ((calls.openByTrunk(tenant)[source.id] ?: 0) >= source.plan.maxCalls) return false
        val from = event.from?.let(::arrivingPhone)
        val now = clock.instant()
        val arrived = Call(
            UUID.randomUUID(), null, true, from ?: HIDDEN, phone, null, event.node, event.channel, null, CallState.ANSWERED, held = false, recorded = false, recordingPaused = false, createdAt = now, answeredAt = now,
        )
        val call = journey.begin(tenant, arrived, from, number) ?: return false
        calls.insert(tenant, call)
        calls.insert(tenant, Attempt(event.channel, call.id, source.id, 1, now, now))
        return true
    }

    private suspend fun answered(channel: UUID) {
        val tenant = directory.ofChannel(channel) ?: return
        val call = tx.inTenant(tenant) {
            val call = calls.lockByChannel(tenant, channel)?.takeIf { !it.inbound && (it.state == CallState.DIALING || it.state == CallState.RINGING) } ?: return@inTenant null
            val now = clock.instant()
            calls.answerAttempt(tenant, channel, now)
            val talking = call.copy(state = CallState.ANSWERED, answeredAt = now)
            calls.update(tenant, talking)
            if (call.detectMachines) switch.order(call.node, Order.WatchMachine(channel))
            if (call.interactionId == null) switch.order(call.node, Order.TestTone(channel))
            else if (call.memberId != null) {
                val line = telephony.channelOf(tenant, call.memberId)
                if (line == null) switch.order(call.node, Order.Hangup(channel)) else telephony.join(tenant, talking, line)
            }
            talking
        } ?: return
        if (call.interactionId != null && call.memberId == null) tx.inTenant(tenant) { desk.answered(tenant, call.interactionId) }
    }

    private suspend fun hungUp(event: SwitchEvent.HungUp) {
        val tenant = directory.ofChannel(event.channel) ?: return
        val now = clock.instant()
        var lost: UUID? = null
        val ended = tx.inTenant(tenant) {
            calls.closeLine(tenant, event.channel)?.let { line ->
                // Quien atendía se quedó sin teléfono: el cliente no se queda hablando solo.
                calls.open(tenant).filter { it.memberId == line.memberId }.forEach { switch.order(it.node, Order.Hangup(it.channel)) }
                lost = line.memberId
                return@inTenant null
            }
            val call = calls.lockByChannel(tenant, event.channel) ?: return@inTenant null
            if (event.failed && call.state == CallState.ANSWERED) { switch.order(call.node, Order.Hangup(call.channel)); return@inTenant null }
            calls.closeAttempt(tenant, event.channel, now, event.cause, event.sipStatus)
            val failure = Failure(event.cause, event.sipStatus)
            if (call.state != CallState.ANSWERED && failure.tryNextTrunk && telephony.tryAgain(tenant, call)) null else call to failure
        }
        // Aparte, para bloquear a las personas antes que las llamadas.
        lost?.let { member -> tx.inTenant(tenant) { desk.lineLost(tenant, member) } }
        if (ended == null) return
        val (call, failure) = ended
        val outcome = when {
            call.state != CallState.ANSWERED -> failure.outcome
            call.machine -> CallOutcome.MACHINE
            call.interactionId != null -> if (call.memberId == null) CallOutcome.NOT_ATTENDED else CallOutcome.TALKED
            !call.inbound -> CallOutcome.TALKED
            else -> when (call.stage) { Stage.CLOSED -> CallOutcome.OUT_OF_HOURS; Stage.MESSAGE -> CallOutcome.INFORMED; Stage.VOICEMAIL -> CallOutcome.VOICEMAIL; else -> CallOutcome.LEFT_MENU }
        }
        tx.inTenant(tenant) {
            if (call.interactionId != null) desk.ended(tenant, call.interactionId, outcome, call.state == CallState.ANSWERED)
            calls.lockByChannel(tenant, event.channel)?.let { last ->
                // La pasaron a otra campaña, o llegó a la cola, justo ahora: el aviso se repite y termina la que corresponde.
                check(last.id == call.id && last.interactionId == call.interactionId) { "call was transferred" }
                calls.update(tenant, last.copy(state = CallState.ENDED, endedAt = now, outcome = outcome, helperId = null, joined = false))
                last.memberId?.let { m -> telephony.channelOf(tenant, m) }?.takeIf { last.state != CallState.ANSWERED }?.let { switch.order(last.node, Order.Rest(it)) }
            }
        }
    }

    /** Cierra lo que la central ya no tiene: eventos perdidos en un reinicio, o un nodo que lleva un minuto sin responder. */
    suspend fun sweep() {
        val now = clock.instant()
        val nodes = switch.nodes().associateBy { it.name }
        eachTenant(VoiceWork.OPEN) { tenant ->
            val open = tx.inTenant(tenant) { calls.lines(tenant).map { Triple(it.node, it.channel, it.since) } + calls.open(tenant).map { Triple(it.node, it.channel, it.createdAt) } }
            for ((name, channel, since) in open) {
                val node = nodes[name]
                // Lo recién abierto puede no verse todavía en la central, salvo que el nodo haya reiniciado después.
                if (Duration.between(since, now) < SETTLING && (node?.since == null || since >= node.since)) continue
                val gone = if (node == null || !node.up) node?.since == null || Duration.between(node.since, now) > UNREACHABLE else switch.exists(name, channel) == false
                if (gone) hungUp(SwitchEvent.HungUp(channel, "NETWORK_OUT_OF_ORDER", null))
            }
        }
    }

    /** Cada llamada pendiente va en su transacción: conectarla no espera a que se marquen las siguientes. */
    suspend fun pace() = eachTenant(VoiceWork.DIALER) { tenant ->
        for (interaction in tx.inTenant(tenant) { desk.unattended(tenant) }) tx.inTenant(tenant) { desk.retry(tenant, interaction) }
        tx.inTenant(tenant) { desk.pace(tenant) }
    }

    /** El fallo de un espacio no deja sin turno a los demás: se avisa al final. */
    private suspend fun eachTenant(work: VoiceWork, block: suspend (UUID) -> Unit) {
        val failures = directory.tenantsWith(work).mapNotNull { tenant ->
            try { block(tenant); null } catch (e: CancellationException) { throw e } catch (e: Exception) { e }
        }
        failures.firstOrNull()?.let { throw it }
    }

    private fun tenantOfFile(file: String): UUID? = runCatching { UUID.fromString(file.substringBefore('/')) }.getOrNull()

    private suspend fun inTenantOf(channel: UUID, block: suspend (UUID) -> Unit) { directory.ofChannel(channel)?.let { t -> tx.inTenant(t) { block(t) } } }

    private companion object {
        /** Menos de esto es alguien que colgó sin hablar. */
        const val SHORTEST = 2
        const val HIDDEN = "Número oculto"
        val SETTLING: Duration = Duration.ofSeconds(20)
        val UNREACHABLE: Duration = Duration.ofSeconds(60)
    }
}
