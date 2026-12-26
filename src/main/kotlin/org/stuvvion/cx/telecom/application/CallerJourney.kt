package org.stuvvion.cx.telecom.application

import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.telecom.api.CallDesk
import org.stuvvion.cx.telecom.api.IncomingCall
import org.stuvvion.cx.telecom.domain.Call
import org.stuvvion.cx.telecom.domain.NumberPlan
import org.stuvvion.cx.telecom.domain.Stage
import org.stuvvion.cx.telecom.domain.Step
import org.stuvvion.cx.telecom.domain.StepKind
import org.stuvvion.cx.telecom.domain.Voicemail

private const val MAILBOX = "buzon"
internal fun isVoicemail(file: String) = file.split('/').getOrNull(1) == MAILBOX
internal fun audioFile(tenantId: UUID, id: UUID) = "$tenantId/audio/$id.wav"

/** Lo que pasa entre que entra una llamada y llega a una cola: horario, menús y mensajes. Se llama dentro de la transacción del tenant. */
class CallerJourney(
    private val calls: CallRepository, private val config: TelecomConfigRepository, private val desk: CallDesk, private val switch: VoiceSwitch, private val store: RecordingStore, private val region: RegionalPolicy,
    private val clock: Clock,
) {
    /** La llamada tal como empieza, con [from] null si oculta su número; null = no se atiende y se rechaza sin contestar. */
    suspend fun begin(tenantId: UUID, call: Call, from: String?, number: NumberPlan): Call? {
        val answer = number.answer ?: return null
        val open = number.scheduleId?.let { id ->
            val now = LocalDateTime.ofInstant(clock.instant(), ZoneId.of(region.timezone()))
            config.schedules(tenantId).find { it.id == id }?.plan?.isOpen(now)
        } ?: true
        return if (open) step(tenantId, call, from, number, answer) else closed(tenantId, call, number)
    }

    /** Salió de un menú con [key], o sin marcar nada válido. Un aviso repetido no encuentra la llamada en ese paso. */
    suspend fun chose(tenantId: UUID, channel: UUID, step: Int, key: String?) {
        val call = calls.lockByChannel(tenantId, channel)?.takeIf { it.stage == Stage.MENU && it.steps == step } ?: return
        calls.insertChoice(tenantId, call, key, clock.instant())
        val menu = config.menus(tenantId).find { it.id == call.menuId }?.plan
        val number = config.numbers(tenantId).find { it.plan.phone == call.ownNumber }?.plan
        val next = if (menu == null || number == null) null else step(tenantId, call, call.phone.takeIf { it.startsWith("+") }, number, key?.let { menu.options[it] } ?: menu.otherwise)
        if (next == null) switch.order(call.node, Order.Hangup(channel)) else calls.update(tenantId, next)
    }

    private suspend fun step(tenantId: UUID, call: Call, from: String?, number: NumberPlan, step: Step): Call? = when (step.kind) {
        StepKind.HANGUP -> null
        StepKind.MESSAGE -> announce(tenantId, call, step.id!!, Stage.MESSAGE)
        StepKind.VOICEMAIL -> voicemail(tenantId, call, step.id!!, null)
        StepKind.CAMPAIGN -> desk.arrived(tenantId, IncomingCall(step.id!!, from, call.node))?.let { interaction ->
            switch.order(call.node, Order.Music(call.channel))
            call.copy(interactionId = interaction, stage = null, menuId = null)
        } ?: closed(tenantId, call, number)
        // Dos menús que se llevan uno al otro no retienen la línea para siempre.
        StepKind.MENU -> config.menus(tenantId).find { it.id == step.id && it.plan.active && call.steps < MAX_STEPS }?.let { (id, menu) ->
            val at = call.steps + 1
            switch.order(call.node, Order.Menu(call.channel, at, ready(tenantId, menu.audioId), menu.options.keys, menu.seconds, menu.attempts))
            call.copy(stage = Stage.MENU, menuId = id, steps = at)
        }
    }

    private suspend fun closed(tenantId: UUID, call: Call, number: NumberPlan): Call? = number.closedAudioId?.let {
        if (number.voicemail) voicemail(tenantId, call, it, number.campaignId?.let { c -> desk.institutionOf(tenantId, c) }) else announce(tenantId, call, it, Stage.CLOSED)
    }

    private suspend fun voicemail(tenantId: UUID, call: Call, audioId: UUID, institutionId: UUID?): Call? {
        if (!store.ready) return announce(tenantId, call, audioId, Stage.CLOSED)
        val id = UUID.randomUUID()
        val file = "$tenantId/$MAILBOX/$id.wav"
        store.prepare(file)
        calls.insert(tenantId, Voicemail(id, institutionId, call.id, call.phone, call.ownNumber, file, clock.instant()))
        switch.order(call.node, Order.TakeMessage(call.channel, ready(tenantId, audioId), file, LONGEST))
        return call.copy(stage = Stage.VOICEMAIL, menuId = null)
    }

    private suspend fun announce(tenantId: UUID, call: Call, audioId: UUID, stage: Stage): Call {
        switch.order(call.node, Order.Announce(call.channel, ready(tenantId, audioId)))
        return call.copy(stage = stage, menuId = null)
    }

    /** Si la carpeta se perdió o es la de un servidor nuevo, el audio se vuelve a dejar en ella. */
    private suspend fun ready(tenantId: UUID, audioId: UUID): String = audioFile(tenantId, audioId).also { file ->
        if (store.ready && store.find(file) == null) config.audioContent(tenantId, audioId)?.let { store.save(file, it) }
    }

    private companion object {
        const val MAX_STEPS = 30
        /** Segundos que admite un mensaje. */
        const val LONGEST = 180
    }
}
