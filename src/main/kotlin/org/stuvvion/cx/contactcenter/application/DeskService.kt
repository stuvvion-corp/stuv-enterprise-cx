package org.stuvvion.cx.contactcenter.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.contactcenter.domain.Agent
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.Campaign
import org.stuvvion.cx.contactcenter.domain.CampaignContact
import org.stuvvion.cx.contactcenter.domain.CampaignStatus
import org.stuvvion.cx.contactcenter.domain.Configured
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.DialStrategy
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.DispositionPlan
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.FormPlan
import org.stuvvion.cx.contactcenter.domain.Interaction
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.contactcenter.domain.PausePlan
import org.stuvvion.cx.contactcenter.domain.Promise
import org.stuvvion.cx.contactcenter.domain.mayCall
import org.stuvvion.cx.contactcenter.domain.path
import org.stuvvion.cx.contactcenter.domain.usableUnder
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.PastContact
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.customer.api.SimilarCustomer
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.realtime.api.LiveSource
import org.stuvvion.cx.realtime.api.LiveView
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.telecom.api.DialRequest
import org.stuvvion.cx.telecom.api.LineView
import org.stuvvion.cx.telecom.api.Telephony
import org.stuvvion.cx.telecom.api.VoiceView

/** Lo que el escritorio consulta cada pocos segundos. [line] = su teléfono está conectado a la central; [voice] = cómo va la voz de [work] si pasa por ella; [help] = si habla con un compañero. */
data class Desk(
    val state: AgentState, val pauseId: UUID?, val since: Instant, val now: Instant, val work: InteractionView?, val today: AgentDay, val line: LineView?, val voice: VoiceView?, val help: Help? = null,
)

/** [owner] = el cliente es de esta persona y no del compañero. [joined] = hablan los tres. [customerName] y [interactionId], null si hablan solo entre ellos. */
data class Help(val colleagueId: UUID, val colleagueName: String, val owner: Boolean, val joined: Boolean, val interactionId: UUID?, val customerName: String?)

/** [reachable] = libre y con su teléfono en el mismo nodo: se le puede consultar o pasar una llamada. */
data class ColleagueView(val memberId: UUID, val name: String, val state: AgentState, val reachable: Boolean)

/** Lo necesario para atender [interaction]. [history] = lo último que pasó con el cliente, en cualquier módulo. Las tipificaciones son solo las vigentes de la campaña. */
data class Work(
    val interaction: InteractionView, val campaign: Campaign, val dispositions: List<Configured<DispositionPlan>>, val forms: List<Configured<FormPlan>>,
    val contact: CampaignContact?, val possibleCustomers: List<SimilarCustomer>, val history: List<PastContact>,
)

/** [transfers] = campañas de entrada a las que se puede pasar una llamada. */
data class DeskOptions(val pauses: List<Configured<PausePlan>>, val campaigns: List<Campaign>, val transfers: List<TransferTarget>)
data class TransferTarget(val campaignId: UUID, val name: String, val institutionId: UUID?)

/** Llamada que la persona prometió hacer. [at] está en la hora del espacio. */
data class PromiseView(val contactId: UUID, val customerName: String, val note: String?, val at: LocalDateTime)

/** [callbackAt], en la hora del espacio, solo si la tipificación es volver a llamar; [callbackMine] = lo hará la misma persona. [pauseId] = pasar a pausa al terminar. */
data class Closing(
    val dispositionId: UUID, val answers: Map<String, String> = emptyMap(), val notes: String? = null, val callbackAt: LocalDateTime? = null, val callbackMine: Boolean = false, val pauseId: UUID? = null, val reason: String? = null,
)

/** Reparte el trabajo y lleva cada llamada de principio a fin. Quien atiende pide trabajo; nadie recibe nada si no está presente. */
class DeskService(
    private val desk: DeskRepository, private val campaigns: ContactCampaignRepository, private val catalog: CatalogRepository, private val customers: Customers, private val region: RegionalPolicy,
    private val institutions: Institutions, private val gate: AccessGate, private val journal: ContactJournal, private val events: EventPublisher, private val picker: ContactPicker,
    private val telephony: Telephony, private val team: Teamwork, private val clock: Clock,
) : LiveSource {
    /** Confirma que la persona sigue ahí y, si está disponible, le entrega lo siguiente. */
    suspend fun sync(caller: Caller): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor -> sync(caller, actor) }

    private suspend fun sync(caller: Caller, actor: Actor): Desk {
        val now = clock.instant()
        releaseAbsent(caller.tenantId, now)
        val agent = desk.lockAgent(caller.tenantId, actor.memberId, now)
        desk.seen(caller.tenantId, actor.memberId, now)
        if (agent.state == AgentState.AVAILABLE) assign(caller, actor, agent, now)
        return view(caller, actor, now)
    }

    // ---- en directo ----
    override val topic = Topic.DESK
    override val pace: Duration = Duration.ofMillis(250)

    /** Quien espera trabajo mira cada pocos segundos: que toque llamar a un contacto depende de la hora, y de eso no avisa nadie. */
    override suspend fun view(caller: Caller, id: UUID?): LiveView = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val desk = sync(caller, actor)
        val waiting = desk.state == AgentState.AVAILABLE
        val queues = if (waiting) catalog.queues(caller.tenantId).filter { actor.memberId in it.plan.agentIds }.map { it.id } else emptyList()
        LiveView(desk, desk.copy(now = Instant.EPOCH), queues.toSet() + actor.memberId, if (waiting) Duration.ofSeconds(5) else Duration.ofSeconds(25), desk.since)
    }

    suspend fun options(caller: Caller): DeskOptions = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val agent = desk.lockAgent(caller.tenantId, actor.memberId, clock.instant())
        val scope = institutions.scope(caller, actor)
        val transfers = campaigns.all(caller.tenantId, scope, clock.instant()).map { it.campaign }.filter { it.status == CampaignStatus.ACTIVE && it.plan.direction == Direction.INBOUND }.map { TransferTarget(it.id, it.plan.name, it.institutionId) }
        DeskOptions(catalog.pauses(caller.tenantId).filter { it.plan.active }, campaigns.workableBy(caller.tenantId, agent, scope), transfers)
    }

    suspend fun promises(caller: Caller): List<PromiseView> = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        desk.promises(caller.tenantId, actor.memberId, 100).map { PromiseView(it.contact.id, it.customerName, it.contact.note, local(it.contact.nextAttemptAt)) }
    }

    /** [pauseId] solo con PAUSED. */
    suspend fun changeState(caller: Caller, state: AgentState, pauseId: UUID?): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val agent = desk.lockAgent(caller.tenantId, actor.memberId, now)
        if (state.working) throw InvalidInputException("Ese estado lo fija el trabajo en curso.")
        if (agent.state.working) throw ConflictException("Termina primero lo que tienes en curso.")
        if ((state == AgentState.PAUSED) != (pauseId != null)) throw InvalidInputException("Elige el motivo de la pausa.")
        desk.seen(caller.tenantId, actor.memberId, now)
        if (state != agent.state || pauseId != agent.pauseId) save(caller, agent.become(state, pauseId?.let { pause(caller, it) }, now), actor.email)
        view(caller, actor, now)
    }

    suspend fun work(caller: Caller): Work = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val current = desk.lockWorkOf(caller.tenantId, actor.memberId) ?: throw NotFoundException("No tienes nada en curso.")
        val campaign = campaigns.find(caller.tenantId, current.campaignId)!!
        val all = usable(caller, campaign, today(clock.instant()))
        val forms = all.mapNotNull { it.plan.formId }.toSet()
        Work(
            desk.find(caller.tenantId, current.id)!!, campaign, all, catalog.forms(caller.tenantId).filter { it.id in forms }, current.contactId?.let { desk.lockContact(caller.tenantId, it) },
            if (current.customerId == null) customers.similar(caller.tenantId, current.institutionId, null, current.phone) else emptyList(),
            current.customerId?.let { customers.history(caller.tenantId, it, HISTORY) }.orEmpty(),
        )
    }

    // ---- la llamada ----
    /** Acepta lo ofrecido: la llamada empieza, por la central si su teléfono está conectado. */
    suspend fun start(caller: Caller, id: UUID): Desk = onWork(caller, id, InteractionStatus.OFFERED) { actor, agent, work, now ->
        val node = when {
            work.node != null -> work.node.also { telephony.connect(caller.tenantId, id, actor.memberId, campaigns.find(caller.tenantId, work.campaignId)!!.plan.recorded) }
            work.direction == Direction.OUTBOUND -> dial(caller.tenantId, id, campaigns.find(caller.tenantId, work.campaignId)!!, work.phone, actor.memberId)
            else -> null
        }
        desk.update(caller.tenantId, work.copy(status = InteractionStatus.ACTIVE, startedAt = now, node = node))
        work.contactId?.let { countAttempt(caller, it) }
        save(caller, agent.become(AgentState.ON_CALL, null, now), actor.email)
    }

    /** Deja pasar un contacto de vista previa. Vuelve a la base sin contar como intento. */
    suspend fun skip(caller: Caller, id: UUID, reason: String): Desk = onWork(caller, id, InteractionStatus.OFFERED) { actor, agent, work, now ->
        if (work.direction == Direction.INBOUND) throw ConflictException("Una llamada entrante no se puede dejar pasar.")
        val why = requiredText(reason, "Motivo", 200)
        giveBack(caller.tenantId, work, "Se dejó pasar: $why", now, Duration.ofHours(1))
        journal.record(caller, actor, "interaction.skipped", "interaction", id, after = mapOf("reason" to why))
        save(caller, agent.become(AgentState.AVAILABLE, null, now), actor.email)
    }

    suspend fun end(caller: Caller, id: UUID): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { actor, agent, work, now ->
        team.freeHelper(caller.tenantId, actor.memberId, now)
        desk.update(caller.tenantId, work.copy(status = InteractionStatus.WRAP_UP, endedAt = now))
        if (work.node != null) telephony.hangup(caller.tenantId, id)
        save(caller, agent.become(AgentState.WRAP_UP, null, now), actor.email)
    }

    suspend fun hold(caller: Caller, id: UUID, held: Boolean): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { _, _, _, _ -> telephony.hold(caller.tenantId, id, held) }

    suspend fun digits(caller: Caller, id: UUID, digits: String): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { _, _, _, _ -> telephony.digits(caller.tenantId, id, digits) }

    suspend fun pauseRecording(caller: Caller, id: UUID, paused: Boolean): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { actor, _, _, _ ->
        telephony.pauseRecording(caller.tenantId, id, paused)
        journal.record(caller, actor, if (paused) "recording.paused" else "recording.resumed", "interaction", id)
    }

    /** Pasa a quien llama a la cola de otra campaña de entrada de la misma institución. La persona queda registrando su parte. */
    suspend fun transfer(caller: Caller, id: UUID, campaignId: UUID): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { actor, agent, work, now ->
        val target = campaigns.find(caller.tenantId, campaignId)?.takeIf { it.status == CampaignStatus.ACTIVE && it.plan.direction == Direction.INBOUND && it.institutionId == work.institutionId }
            ?: throw InvalidInputException("Elige una campaña de entrada activa de la misma institución.")
        val next = Interaction(
            UUID.randomUUID(), work.institutionId, target.id, target.plan.queueId, Direction.INBOUND, null, work.customerId, work.phone, InteractionStatus.WAITING, null, now, queued = true, node = work.node,
        )
        team.freeHelper(caller.tenantId, actor.memberId, now)
        telephony.transfer(caller.tenantId, id, next.id)
        desk.insert(caller.tenantId, next)
        desk.update(caller.tenantId, work.copy(status = InteractionStatus.WRAP_UP, endedAt = now))
        journal.record(caller, actor, "interaction.transferred", "interaction", id, after = mapOf("campaignId" to target.id, "interactionId" to next.id))
        save(caller, agent.become(AgentState.WRAP_UP, null, now), actor.email)
    }

    // ---- con un compañero ----
    suspend fun colleagues(caller: Caller): List<ColleagueView> = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val lines = telephony.lines(caller.tenantId)
        val node = lines[actor.memberId]?.node
        val allowed = desk.lockWorkOf(caller.tenantId, actor.memberId)?.let { institutions.seenBy(caller.tenantId, it.institutionId) }
        desk.colleagues(caller.tenantId, now - PRESENT).filter { it.memberId != actor.memberId }.map { c ->
            ColleagueView(c.memberId, c.name, c.state, c.state == AgentState.AVAILABLE && node != null && lines[c.memberId]?.node == node && (allowed == null || c.memberId in allowed))
        }
    }

    /** Deja al cliente con música y habla con [memberId]. Sin llamada en curso, [id] null, hablan solo ellos dos. */
    suspend fun consult(caller: Caller, id: UUID?, memberId: UUID): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val tenant = caller.tenantId
        // Siempre en el mismo orden: dos personas que se buscan a la vez no se bloquean.
        listOf(actor.memberId, memberId).distinct().filter { it == actor.memberId || it in institutions.seenBy(tenant, null) }.sorted().forEach { desk.lockAgent(tenant, it, now) }
        val agent = desk.lockAgent(tenant, actor.memberId, now)
        val work = id?.let { mine(caller, actor, it) }
        if (work == null && agent.state.working) throw ConflictException("Termina primero lo que tienes en curso.")
        if (work != null && (work.status != InteractionStatus.ACTIVE || work.node == null)) throw ConflictException("Solo se puede consultar durante una llamada que pasa por la central.")
        if (desk.helperOf(tenant, actor.memberId) != null) throw ConflictException("Ya estás hablando con un compañero.")
        val colleague = free(tenant, actor.memberId, memberId, work?.institutionId, now)
        if (id != null) telephony.consult(tenant, id, memberId) else {
            telephony.talk(tenant, actor.memberId, memberId)
            // Quien estaba fuera de línea o en pausa pasa por disponible: el historial muestra los dos pasos.
            val present = if (agent.state == AgentState.AVAILABLE) agent else agent.become(AgentState.AVAILABLE, null, now).also { save(caller, it, actor.email) }
            save(caller, present.helping(memberId, now), actor.email)
        }
        save(caller, colleague.helping(actor.memberId, now), actor.email)
        journal.record(caller, actor, if (id == null) "colleague.called" else "interaction.consulted", if (id == null) "member" else "interaction", id ?: memberId, after = mapOf("memberId" to memberId))
        desk.seen(tenant, actor.memberId, now)
        view(caller, actor, now)
    }

    /** El cliente vuelve y hablan los tres. */
    suspend fun conference(caller: Caller, id: UUID): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { actor, _, _, _ ->
        telephony.conference(caller.tenantId, id)
        journal.record(caller, actor, "interaction.conference", "interaction", id)
    }

    /** Termina la conversación con el compañero, la acabe quien la acabe. El cliente sigue con quien lo atendía. */
    suspend fun dismiss(caller: Caller): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        if (!team.part(caller.tenantId, actor.memberId, now)) throw ConflictException("No estás hablando con ningún compañero.")
        view(caller, actor, now)
    }

    /** Pasa el cliente a una persona. Si ya la estaba consultando, sigue con ella en el momento; si no, se le ofrece, y si no contesta va a la cola. */
    suspend fun transferTo(caller: Caller, id: UUID, memberId: UUID): Desk = onWork(caller, id, InteractionStatus.ACTIVE) { actor, agent, work, now ->
        val tenant = caller.tenantId
        val helper = desk.helperOf(tenant, actor.memberId)
        if (helper != null && helper != memberId) throw ConflictException("Termina primero la consulta con tu compañero.")
        val colleague = if (helper == null) free(tenant, actor.memberId, memberId, work.institutionId, now) else desk.lockAgent(tenant, memberId, now)
        val next = Interaction(
            UUID.randomUUID(), work.institutionId, work.campaignId, work.queueId, Direction.INBOUND, null, work.customerId, work.phone, if (helper == null) InteractionStatus.OFFERED else InteractionStatus.ACTIVE, memberId, now,
            queued = false, offeredAt = now, startedAt = now.takeIf { helper != null }, node = work.node,
        )
        telephony.transfer(tenant, id, next.id, memberId.takeIf { helper != null }, campaigns.find(tenant, work.campaignId)!!.plan.recorded)
        desk.insert(tenant, next)
        desk.update(tenant, work.copy(status = InteractionStatus.WRAP_UP, endedAt = now))
        journal.record(caller, actor, "interaction.transferred", "interaction", id, after = mapOf("memberId" to memberId, "interactionId" to next.id))
        save(caller, colleague.become(if (helper == null) AgentState.RINGING else AgentState.ON_CALL, null, now), actor.email)
        save(caller, agent.become(AgentState.WRAP_UP, null, now), actor.email)
    }

    private suspend fun free(tenantId: UUID, me: UUID, memberId: UUID, institutionId: UUID?, now: Instant): Agent {
        if (memberId == me) throw InvalidInputException("Elige a otra persona.")
        val node = telephony.line(tenantId, me)?.node ?: throw ConflictException("Conecta tu teléfono para hablar con un compañero.")
        if (memberId !in institutions.seenBy(tenantId, institutionId)) throw InvalidInputException("Esa persona no atiende a esta institución.")
        val colleague = desk.lockAgent(tenantId, memberId, now)
        if (colleague.state != AgentState.AVAILABLE || colleague.seenAt < now - PRESENT || telephony.line(tenantId, memberId)?.node != node) throw ConflictException("Esa persona no está libre en este momento.")
        return colleague
    }

    /** Registra una llamada que no vino del reparto: la que entra o se hace desde el teléfono de la persona. */
    suspend fun register(caller: Caller, campaignId: UUID, phone: String, customerId: UUID?): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val agent = desk.lockAgent(caller.tenantId, actor.memberId, now)
        if (agent.state.working) throw ConflictException("Termina primero lo que tienes en curso.")
        val campaign = campaigns.workableBy(caller.tenantId, agent, institutions.scope(caller, actor)).find { it.id == campaignId } ?: throw InvalidInputException("No atiendes esa campaña o no está activa.")
        val number = normalizedPhone(phone)
        var contact: CampaignContact? = null
        val customer = customerId?.let { id ->
            val reach = customers.reach(caller.tenantId, id, campaign.plan.purpose)?.takeIf { it.customer.institutionId == campaign.institutionId } ?: throw InvalidInputException("No existe ese cliente en la misma institución.")
            if (campaign.plan.direction == Direction.OUTBOUND) {
                if (!mayCall(campaign.plan.purpose, reach.consent)) throw ConflictException("Este cliente no ha autorizado llamadas para esta finalidad.")
                if (number !in reach.phones) throw InvalidInputException("Ese teléfono no es de este cliente.")
                contact = desk.lockContact(caller.tenantId, campaignId, reach.customer.id)
                if (contact?.status == ContactStatus.TAKEN) throw ConflictException("Otra persona está llamando a este cliente.")
            }
            reach.customer
        }
        if (campaign.plan.direction == Direction.OUTBOUND) {
            if (customer == null) throw InvalidInputException("Elige a qué cliente llamas.")
            if (!campaign.plan.opensOn(local(now))) throw ConflictException("La campaña está fuera de su horario.")
        }
        contact?.let { desk.update(caller.tenantId, it.copy(status = ContactStatus.TAKEN, attempts = it.attempts + 1)) }
        val id = UUID.randomUUID()
        val node = if (campaign.plan.direction == Direction.OUTBOUND) dial(caller.tenantId, id, campaign, number, actor.memberId) else null
        val interaction = Interaction(
            id, campaign.institutionId, campaignId, campaign.plan.queueId, campaign.plan.direction, contact?.id, customer?.id, number, InteractionStatus.ACTIVE, actor.memberId, now,
            queued = false, startedAt = now, node = node,
        )
        desk.insert(caller.tenantId, interaction)
        desk.seen(caller.tenantId, actor.memberId, now)
        // Quien estaba fuera de línea entra al registrar: el historial muestra los dos pasos.
        val present = if (agent.state == AgentState.OFFLINE) agent.become(AgentState.AVAILABLE, null, now).also { save(caller, it, actor.email) } else agent
        save(caller, present.become(AgentState.ON_CALL, null, now), actor.email)
        view(caller, actor, now)
    }

    /** Dice de quién es una llamada que entró sin identificar. */
    suspend fun identify(caller: Caller, id: UUID, customerId: UUID): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        desk.lockAgent(caller.tenantId, actor.memberId, now)
        val work = mine(caller, actor, id)
        if (work.direction == Direction.OUTBOUND) throw ConflictException("En una llamada de salida el cliente ya está definido.")
        val customer = customers.find(caller.tenantId, customerId)?.takeIf { it.institutionId == work.institutionId } ?: throw InvalidInputException("No existe ese cliente en la misma institución.")
        desk.update(caller.tenantId, work.copy(customerId = customer.id))
        view(caller, actor, now)
    }

    /** Tipifica y cierra. Decide también qué pasa con el contacto en la base de la campaña. */
    suspend fun close(caller: Caller, id: UUID, closing: Closing): Desk = onWork(caller, id, InteractionStatus.WRAP_UP) { actor, agent, work, now ->
        val campaign = campaigns.find(caller.tenantId, work.campaignId)!!
        val all = usable(caller, campaign, today(now))
        val chosen = all.find { it.id == closing.dispositionId } ?: throw InvalidInputException("Esa tipificación no está vigente en la campaña.")
        if (all.any { it.plan.parentId == chosen.id }) throw InvalidInputException("Elige una subtipificación de «${chosen.plan.name}».")
        val form = chosen.plan.formId?.let { formId -> catalog.forms(caller.tenantId).first { it.id == formId } }
        val answers = if (form != null) form.plan.answers(closing.answers) else if (closing.answers.isEmpty()) null else throw InvalidInputException("Esta tipificación no tiene formulario.")
        val promise = promise(chosen.plan.result, closing, campaign, actor, now)
        val needsCustomer = chosen.plan.result == DispositionResult.CALLBACK || chosen.plan.result == DispositionResult.DO_NOT_CALL
        if (needsCustomer && work.customerId == null) throw ConflictException("Identifica primero al cliente: el compromiso o su petición quedan en su ficha.")

        val path = all.path(chosen.id).map { it.plan.name }
        val name = path.joinToString(" · ")
        val reason = chosen.plan.reason(closing.reason)
        desk.update(
            caller.tenantId,
            work.copy(
                status = InteractionStatus.CLOSED, closedAt = now, dispositionId = chosen.id, dispositionVersion = chosen.version, result = chosen.plan.result, formId = form?.id, formVersion = form?.version,
                answers = answers, notes = notes(closing.notes), closeReason = reason,
            ),
        )
        followUp(caller, work, campaign, chosen.plan, now, promise)
        work.customerId?.let { customerId ->
            if (chosen.plan.result == DispositionResult.DO_NOT_CALL) {
                customers.revokeCalls(caller, actor, customerId, setOf(Purpose.MARKETING, Purpose.SALES, campaign.plan.purpose), "Lo pidió en una llamada de la campaña «${campaign.plan.name}»")
            }
            val facts = mapOf(
                "campaign" to campaign.plan.name, "product" to campaign.plan.product, "direction" to work.direction.name, "disposition" to path.first(),
                "subdisposition" to path.drop(1).joinToString(" · ").takeIf { it.isNotEmpty() }, "reason" to reason, "outcome" to chosen.plan.result.name,
            )
            events.publish(DomainEvent(caller.tenantId, "InteractionClosed", id, actor.email, caller.correlationId, facts + mapOf("institutionId" to work.institutionId, "customerId" to customerId, "detail" to listOfNotNull(campaign.plan.name, name, reason).joinToString(". "))))
        }
        val pause = closing.pauseId?.let { pause(caller, it) }
        save(caller, agent.become(if (pause == null) AgentState.AVAILABLE else AgentState.PAUSED, pause, now), actor.email)
    }

    // ---- para supervisión ----
    /** Fuera de línea a quien ya no responde; lo que tenía ofrecido vuelve a repartirse. Una llamada en curso no se toca. */
    suspend fun releaseAbsent(tenantId: UUID, now: Instant) {
        for (agent in desk.lockAbsent(tenantId, now)) {
            desk.lockWorkOf(tenantId, agent.memberId)?.let { giveBack(tenantId, it, "No se aceptó a tiempo", now, Duration.ZERO) }
            desk.saveState(tenantId, agent.become(AgentState.OFFLINE, null, now), SYSTEM)
        }
    }

    /** Libera a una persona de lo que tenga en curso y la deja fuera de línea. */
    suspend fun release(caller: Caller, actor: Actor, memberId: UUID, reason: String) {
        val now = clock.instant()
        val agent = desk.lockAgent(caller.tenantId, memberId, now)
        if (agent.state == AgentState.OFFLINE) return
        team.part(caller.tenantId, memberId, now)
        desk.lockWorkOf(caller.tenantId, memberId)?.let { giveBack(caller.tenantId, it, reason, now, Duration.ZERO) }
        desk.saveState(caller.tenantId, desk.lockAgent(caller.tenantId, memberId, now).become(AgentState.OFFLINE, null, now), actor.email)
    }

    // ---- interno ----
    private suspend fun onWork(caller: Caller, id: UUID, expected: InteractionStatus, step: suspend (Actor, Agent, Interaction, Instant) -> Unit): Desk = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val agent = desk.lockAgent(caller.tenantId, actor.memberId, now)
        val work = mine(caller, actor, id)
        if (work.status != expected) throw ConflictException("La llamada ya no está en ese punto. Actualiza el escritorio.")
        step(actor, agent, work, now)
        desk.seen(caller.tenantId, actor.memberId, now)
        view(caller, actor, now)
    }

    private suspend fun mine(caller: Caller, actor: Actor, id: UUID): Interaction =
        desk.lockWorkOf(caller.tenantId, actor.memberId)?.takeIf { it.id == id } ?: throw NotFoundException("Ya no tienes esa llamada.")

    /** Una llamada en espera va antes que cualquier llamada de salida: hay alguien esperando. */
    private suspend fun assign(caller: Caller, actor: Actor, agent: Agent, now: Instant) {
        val scope = institutions.scope(caller, actor)
        val waiting = desk.nextWaiting(caller.tenantId, agent, scope, telephony.line(caller.tenantId, agent.memberId)?.node)
        if (waiting != null) {
            desk.update(caller.tenantId, waiting.copy(status = InteractionStatus.OFFERED, agentId = agent.memberId, offeredAt = now))
            return save(caller, agent.become(AgentState.RINGING, null, now), SYSTEM)
        }
        val local = local(now)
        val open = campaigns.workableBy(caller.tenantId, agent, scope).filter { it.plan.opensOn(local) }.sortedByDescending { it.plan.priority }
        repeat(MAX_DISCARDS) {
            val contact = nextContact(caller, agent, open, now) ?: return
            val campaign = open.first { it.id == contact.campaignId }
            val target = picker.target(caller.tenantId, campaign, contact) ?: return@repeat
            // Los compromisos de las campañas que marcan solas también los cumple una persona, sin vista previa.
            val immediate = campaign.plan.strategy != DialStrategy.PREVIEW
            val id = UUID.randomUUID()
            val node = if (immediate) dial(caller.tenantId, id, campaign, target.phone, agent.memberId) else null
            desk.update(caller.tenantId, contact.copy(status = ContactStatus.TAKEN, attempts = contact.attempts + if (immediate) 1 else 0))
            desk.insert(
                caller.tenantId,
                Interaction(
                    id, campaign.institutionId, campaign.id, campaign.plan.queueId, Direction.OUTBOUND, contact.id, target.customerId, target.phone,
                    if (immediate) InteractionStatus.ACTIVE else InteractionStatus.OFFERED, agent.memberId, now, queued = false, offeredAt = now, startedAt = now.takeIf { immediate }, node = node,
                ),
            )
            return save(caller, agent.become(if (immediate) AgentState.ON_CALL else AgentState.RINGING, null, now), SYSTEM)
        }
    }

    /** Primero los compromisos; después, campaña por campaña según su prioridad. */
    private suspend fun nextContact(caller: Caller, agent: Agent, open: List<Campaign>, now: Instant): CampaignContact? {
        if (open.isEmpty()) return null
        desk.nextPromise(caller.tenantId, agent.memberId, open.map { it.id }.toSet(), now)?.let { return it }
        for (campaign in open) if (!campaign.plan.strategy.needsTelephony) desk.nextContact(caller.tenantId, campaign.id, now)?.let { return it }
        return null
    }

    /** Lo entrante que nadie llegó a atender vuelve a la cola con su antigüedad; lo demás termina y su contacto vuelve a la base. */
    private suspend fun giveBack(tenantId: UUID, work: Interaction, reason: String, now: Instant, delay: Duration) {
        if (work.direction == Direction.INBOUND && work.status == InteractionStatus.OFFERED) {
            desk.update(tenantId, work.copy(status = InteractionStatus.WAITING, agentId = null, offeredAt = null))
            return
        }
        if (work.node != null) telephony.hangup(tenantId, work.id)
        desk.update(tenantId, work.copy(status = InteractionStatus.CANCELLED, closedAt = now, endReason = reason))
        val contact = work.contactId?.let { desk.lockContact(tenantId, it) } ?: return
        desk.update(tenantId, contact.copy(status = ContactStatus.PENDING, nextAttemptAt = maxOf(contact.nextAttemptAt, now + delay)))
    }

    /** null = se llama con un teléfono externo: su línea no está conectada o la telefonía no tiene por dónde. */
    private suspend fun dial(tenantId: UUID, id: UUID, campaign: Campaign, phone: String, memberId: UUID): String? =
        telephony.dial(tenantId, DialRequest(id, campaign.id, phone, campaign.plan.recorded, memberId, memberId, campaign.plan.detectMachines))

    private suspend fun countAttempt(caller: Caller, contactId: UUID) {
        val contact = desk.lockContact(caller.tenantId, contactId)!!
        desk.update(caller.tenantId, contact.copy(attempts = contact.attempts + 1))
    }

    /** Actualiza la base; un compromiso con quien no estaba en ella lo añade. */
    private suspend fun followUp(caller: Caller, work: Interaction, campaign: Campaign, disposition: DispositionPlan, now: Instant, promise: Promise?) {
        val contact = work.contactId?.let { desk.lockContact(caller.tenantId, it) } ?: work.customerId?.takeIf { promise != null }?.let { desk.lockContact(caller.tenantId, campaign.id, it) }
        if (contact != null) {
            // Si otra persona lo está llamando en este momento, manda lo que ella registre.
            if (work.contactId == null && contact.status == ContactStatus.TAKEN) throw ConflictException("Otra persona está llamando a este cliente. Coordina con ella el compromiso.")
            desk.update(caller.tenantId, contact.after(disposition.result, disposition.retryMinutes ?: campaign.plan.retryMinutes, campaign.plan.maxAttempts, now, promise))
        } else if (promise != null && work.customerId != null) {
            desk.insert(caller.tenantId, CampaignContact(UUID.randomUUID(), campaign.id, work.customerId, ContactStatus.PENDING, 5, 0, promise.at, true, promise.agentId, promise.note))
        }
    }

    private suspend fun promise(result: DispositionResult, closing: Closing, campaign: Campaign, actor: Actor, now: Instant): Promise? {
        if (result != DispositionResult.CALLBACK) return if (closing.callbackAt == null) null else throw InvalidInputException("Esta tipificación no lleva fecha para volver a llamar.")
        val local = closing.callbackAt ?: throw InvalidInputException("Indica cuándo volver a llamar.")
        val at = local.atZone(ZoneId.of(region.timezone())).toInstant()
        if (at <= now || at > now + Duration.ofDays(90)) throw InvalidInputException("La nueva llamada debe ser dentro de los próximos 90 días.")
        if (!campaign.plan.opensOn(local)) throw InvalidInputException("A esa hora la campaña no atiende. Elige otra dentro de su horario.")
        return Promise(at, actor.memberId.takeIf { closing.callbackMine }, notes(closing.notes)?.take(300))
    }

    /** Principales de la campaña y sus subtipificaciones, si están vigentes ese día. */
    private suspend fun usable(caller: Caller, campaign: Campaign, day: java.time.LocalDate): List<Configured<DispositionPlan>> =
        catalog.dispositions(caller.tenantId).usableUnder(campaign.plan.dispositionIds, day)

    private suspend fun pause(caller: Caller, id: UUID): UUID = catalog.pauses(caller.tenantId).find { it.id == id && it.plan.active }?.id ?: throw InvalidInputException("No existe ese motivo de pausa.")

    private suspend fun save(caller: Caller, agent: Agent, by: String) = desk.saveState(caller.tenantId, agent, by)

    private suspend fun view(caller: Caller, actor: Actor, now: Instant): Desk {
        val agent = desk.lockAgent(caller.tenantId, actor.memberId, now)
        val work = desk.lockWorkOf(caller.tenantId, actor.memberId)?.let { desk.find(caller.tenantId, it.id) }
        val voice = work?.interaction?.takeIf { it.node != null }?.let { telephony.voice(caller.tenantId, it.id) }
        return Desk(agent.state, agent.pauseId, agent.since, now, work, desk.day(caller.tenantId, actor.memberId, startOfDay(region, now)), telephony.line(caller.tenantId, actor.memberId), voice, team.help(caller.tenantId, agent))
    }

    private suspend fun local(at: Instant): LocalDateTime = LocalDateTime.ofInstant(at, ZoneId.of(region.timezone()))
    private suspend fun today(at: Instant) = local(at).toLocalDate()

    /** Las notas admiten varias líneas. */
    private fun notes(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }?.also {
        if (it.length > 2000 || it.any { c -> c.isISOControl() && c != '\n' }) throw InvalidInputException("Las notas admiten hasta 2000 caracteres.")
    }

    private companion object {
        const val SYSTEM = "sistema"
        const val MAX_DISCARDS = 20
        const val HISTORY = 20
        /** Como en el marcador: solo cuenta quien dio señal hace un momento. */
        val PRESENT: Duration = Duration.ofSeconds(15)
    }
}

internal suspend fun startOfDay(region: RegionalPolicy, now: Instant): Instant = ZoneId.of(region.timezone()).let { now.atZone(it).toLocalDate().atStartOfDay(it).toInstant() }
