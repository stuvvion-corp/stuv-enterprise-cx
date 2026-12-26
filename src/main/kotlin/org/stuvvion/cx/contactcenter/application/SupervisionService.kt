package org.stuvvion.cx.contactcenter.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.contactcenter.api.AttendedCall
import org.stuvvion.cx.contactcenter.api.AttendedCalls
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.ConfigKind
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.realtime.api.LiveSource
import org.stuvvion.cx.realtime.api.LiveView
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.shared.application.StoredContent
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.telecom.api.MonitorMode
import org.stuvvion.cx.telecom.api.RecordingView
import org.stuvvion.cx.telecom.api.Telephony
import org.stuvvion.cx.telecom.api.VoiceView

enum class AlertKind { PAUSE_TOO_LONG, WAITING_TOO_LONG, SERVICE_LEVEL_LOW, NOBODY_AVAILABLE }
data class Alert(val kind: AlertKind, val about: String)

/** Una foto del momento. [now] permite calcular duraciones sin depender del reloj de quien mira. */
data class Live(val now: Instant, val agents: List<LiveAgent>, val queues: List<LiveQueue>, val alerts: List<Alert>)

/** [form] es el formulario tal como era cuando se respondió. */
data class InteractionDetail(val view: InteractionView, val form: Any?, val review: Review?, val voice: VoiceView?, val recordings: List<RecordingView>)

class SupervisionService(
    private val supervision: SupervisionRepository, private val desk: DeskRepository, private val service: DeskService, private val catalog: CatalogRepository, private val customers: Customers,
    private val region: RegionalPolicy, private val institutions: Institutions, private val gate: AccessGate, private val journal: ContactJournal,
    private val telephony: Telephony, private val clock: Clock,
) : AttendedCalls, LiveSource {
    override val topic = Topic.SUPERVISION
    override val pace: Duration = Duration.ofSeconds(2)
    override suspend fun view(caller: Caller, id: UUID?): LiveView = live(caller).let { LiveView(it, it.copy(now = Instant.EPOCH), emptySet(), Duration.ofSeconds(10)) }

    suspend fun live(caller: Caller): Live = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        val now = clock.instant()
        service.releaseAbsent(caller.tenantId, now)
        val scope = institutions.scope(caller, actor)
        val agents = supervision.agents(caller.tenantId, scope)
        val queues = supervision.queues(caller.tenantId, scope, startOfDay(region, now))
        Live(now, agents, queues, alerts(agents, queues, now))
    }

    /** De más reciente a más antigua. */
    suspend fun interactions(caller: Caller, filter: InteractionFilter, customerId: UUID?, after: UUID?, limit: Int): List<InteractionView> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        supervision.interactions(caller.tenantId, institutions.scope(caller, actor), filter.copy(customers = customerId?.let { customers.family(caller.tenantId, it) }), after, limit.coerceIn(1, 200))
    }

    suspend fun interaction(caller: Caller, id: UUID): InteractionDetail = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor -> detail(caller, visible(caller, actor, id)) }

    /** [days] = días hacia atrás desde ahora. */
    suspend fun report(caller: Caller, days: Int): Report = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        if (days !in 1..366) throw InvalidInputException("El periodo va de 1 a 366 días.")
        val now = clock.instant()
        supervision.report(caller.tenantId, institutions.scope(caller, actor), now - Duration.ofDays(days.toLong()), now)
    }

    // ---- intervenir ----
    /** Para quien cerró el navegador con una llamada en curso o no puede seguir. */
    suspend fun release(caller: Caller, memberId: UUID, reason: String) = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        val agent = supervision.agents(caller.tenantId, institutions.scope(caller, actor)).find { it.memberId == memberId } ?: throw NotFoundException("Esa persona no está conectada.")
        val why = requiredText(reason, "Motivo", 200)
        // Lo que atiende puede ser de una institución que quien supervisa no ve.
        desk.lockAgent(caller.tenantId, memberId, clock.instant())
        desk.lockWorkOf(caller.tenantId, memberId)?.let { if (!institutions.scope(caller, actor).sees(it.institutionId)) throw ForbiddenOperationException("Está atendiendo a una institución que no puedes ver.") }
        service.release(caller, actor, memberId, "Lo liberó supervisión: $why")
        journal.record(caller, actor, "contact_agent.released", "member", memberId, mapOf("state" to agent.state.name), mapOf("reason" to why))
    }

    /** Escala o reparte la carga: pasa una llamada en espera a otra cola. */
    suspend fun moveToQueue(caller: Caller, id: UUID, queueId: UUID): InteractionView = onWaiting(caller, id) { actor, view ->
        if (catalog.queues(caller.tenantId).none { it.id == queueId && it.plan.active }) throw InvalidInputException("No existe esa cola activa.")
        desk.update(caller.tenantId, view.interaction.copy(queueId = queueId))
        journal.record(caller, actor, "interaction.queue_changed", "interaction", id, mapOf("queueId" to view.interaction.queueId), mapOf("queueId" to queueId))
    }

    /** Quien esperaba colgó. */
    suspend fun abandon(caller: Caller, id: UUID): InteractionView = onWaiting(caller, id) { actor, view ->
        if (view.interaction.node != null) telephony.hangup(caller.tenantId, id)
        desk.update(caller.tenantId, view.interaction.copy(status = InteractionStatus.ABANDONED, closedAt = clock.instant(), endReason = "Colgó antes de que le atendieran"))
        journal.record(caller, actor, "interaction.abandoned", "interaction", id)
    }

    /** Una evaluación por llamada, definitiva, y nunca de las propias. */
    suspend fun review(caller: Caller, id: UUID, score: Int, comment: String): InteractionDetail = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        evaluate(caller, actor, id, score, comment)
        detail(caller, visible(caller, actor, id))
    }

    override suspend fun attended(caller: Caller, actor: Actor, id: UUID): AttendedCall? =
        desk.find(caller.tenantId, id)?.interaction?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) }?.let { AttendedCall(it.id, it.institutionId, it.agentId, it.status == InteractionStatus.CLOSED) }

    override suspend fun evaluate(caller: Caller, actor: Actor, id: UUID, score: Int, comment: String) {
        val view = visible(caller, actor, id)
        if (view.interaction.status != InteractionStatus.CLOSED) throw ConflictException("Solo se evalúa una llamada cerrada.")
        if (view.interaction.agentId == actor.memberId) throw ForbiddenOperationException("No puedes evaluar tus propias llamadas.")
        if (score !in 0..100) throw InvalidInputException("La nota va de 0 a 100.")
        if (supervision.review(caller.tenantId, id) != null) throw ConflictException("Esa llamada ya se evaluó.")
        val review = Review(score, requiredText(comment, "Comentario", 1000), actor.email, clock.instant())
        supervision.insertReview(caller.tenantId, id, review)
        journal.record(caller, actor, "interaction.reviewed", "interaction", id, after = mapOf("score" to score))
    }

    // ---- la voz ----
    /** Entra en una llamada en curso. Termina con ella: la siguiente puede ser de una institución que quien supervisa no ve. */
    suspend fun monitor(caller: Caller, id: UUID, mode: MonitorMode) = gate.allow(caller, Permission.CALLS_MONITOR) { actor ->
        val i = visible(caller, actor, id).interaction
        if (i.status != InteractionStatus.ACTIVE || i.node == null) throw ConflictException("Esa llamada no está en curso por la central.")
        if (i.agentId == actor.memberId) throw ConflictException("Ya estás en esa llamada.")
        // Quien está atendiendo tiene la línea ocupada con su propio cliente.
        if (desk.lockWorkOf(caller.tenantId, actor.memberId) != null) throw ConflictException("Termina primero lo que tienes en curso.")
        telephony.monitor(caller.tenantId, actor.memberId, id, mode)
        journal.record(caller, actor, "interaction.monitored", "interaction", id, after = mapOf("mode" to mode))
    }

    suspend fun stopMonitoring(caller: Caller) = gate.allow(caller, Permission.CALLS_MONITOR) { actor ->
        if (desk.lockWorkOf(caller.tenantId, actor.memberId) == null) telephony.stopMonitoring(caller.tenantId, actor.memberId)
    }

    /** Cada escucha de una grabación queda auditada. */
    suspend fun recording(caller: Caller, id: UUID, recordingId: UUID): StoredContent = gate.allow(caller, Permission.RECORDINGS_LISTEN) { actor ->
        visible(caller, actor, id)
        val file = telephony.recordingFile(caller.tenantId, id, recordingId) ?: throw NotFoundException("Esa grabación no está disponible.")
        journal.record(caller, actor, "recording.listened", "interaction", id, after = mapOf("recordingId" to recordingId))
        file
    }

    // ---- interno ----
    private suspend fun onWaiting(caller: Caller, id: UUID, step: suspend (Actor, InteractionView) -> Unit): InteractionView = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        visible(caller, actor, id)
        val locked = desk.lock(caller.tenantId, id)!!
        if (locked.status != InteractionStatus.WAITING) throw ConflictException("Esa llamada ya no está en espera.")
        step(actor, desk.find(caller.tenantId, id)!!)
        desk.find(caller.tenantId, id)!!
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): InteractionView =
        desk.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.interaction.institutionId) } ?: throw NotFoundException("No existe esa interacción.")

    private suspend fun detail(caller: Caller, view: InteractionView): InteractionDetail {
        val i = view.interaction
        val form = i.formId?.let { formId -> catalog.versions(caller.tenantId, ConfigKind.FORM, formId).find { it.version == i.formVersion }?.plan }
        return InteractionDetail(view, form, supervision.review(caller.tenantId, i.id), telephony.voice(caller.tenantId, i.id), telephony.recordings(caller.tenantId, i.id))
    }

    private fun alerts(agents: List<LiveAgent>, queues: List<LiveQueue>, now: Instant): List<Alert> = buildList {
        for (a in agents) if (a.pauseMaxMinutes != null && Duration.between(a.since, now) > Duration.ofMinutes(a.pauseMaxMinutes.toLong())) add(Alert(AlertKind.PAUSE_TOO_LONG, a.name))
        for (q in queues) {
            if (q.oldest != null && Duration.between(q.oldest, now).seconds > q.slaSeconds) add(Alert(AlertKind.WAITING_TOO_LONG, q.name))
            val finished = q.answered + q.abandoned
            if (finished > 0 && q.inTime * 100 < q.slaTarget * finished) add(Alert(AlertKind.SERVICE_LEVEL_LOW, q.name))
        }
        if (queues.any { it.waiting > 0 } && agents.none { it.state == AgentState.AVAILABLE || it.state.working }) add(Alert(AlertKind.NOBODY_AVAILABLE, "Hay llamadas en espera"))
    }
}
