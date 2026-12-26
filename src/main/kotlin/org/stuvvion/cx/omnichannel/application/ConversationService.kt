package org.stuvvion.cx.omnichannel.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.configuration.api.WorkloadPolicy
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.contactcenter.api.DispositionRef
import org.stuvvion.cx.contactcenter.api.FormRef
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.PastContact
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.customer.api.SimilarCustomer
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.omnichannel.api.ReadyText
import org.stuvvion.cx.omnichannel.api.WrittenConversation
import org.stuvvion.cx.omnichannel.api.WrittenConversations
import org.stuvvion.cx.omnichannel.api.WrittenMessage
import org.stuvvion.cx.omnichannel.domain.Attachment
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.Configured
import org.stuvvion.cx.omnichannel.domain.Conversation
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.Message
import org.stuvvion.cx.omnichannel.domain.MessageDirection
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.omnichannel.domain.Origin
import org.stuvvion.cx.omnichannel.domain.TemplatePlan
import org.stuvvion.cx.omnichannel.domain.message
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.FileGuard
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** Lo que la bandeja consulta cada pocos segundos. [receiving] = la persona está disponible y el reparto le entrega conversaciones, hasta [limit]. */
data class Inbox(val now: Instant, val receiving: Boolean, val limit: Int, val mine: List<ConversationView>, val queued: List<ConversationView>, val notices: List<Notice>)

/** [freeText] false = solo se puede escribir con una plantilla aprobada. [mine] = quien consulta la atiende. */
data class ConversationDetail(
    val now: Instant, val view: ConversationView, val messages: List<MessageView>, val events: List<ConversationEvent>, val mine: Boolean, val freeText: Boolean, val attachments: Boolean,
    val templates: List<Configured<TemplatePlan>>, val dispositions: List<DispositionRef>, val possibleCustomers: List<SimilarCustomer>, val optedOut: Boolean, val forms: List<FormRef>, val history: List<PastContact>,
)

/** Texto libre o plantilla con sus datos, nunca los dos. */
data class Draft(val text: String? = null, val templateId: UUID? = null, val values: Map<String, String> = emptyMap(), val attachmentIds: Set<UUID> = emptySet())

/** [address] null = la principal del cliente. */
data class NewConversation(val channelId: UUID, val customerId: UUID, val purpose: Purpose, val address: String? = null, val subject: String? = null, val draft: Draft)

data class PersonOption(val id: UUID, val name: String)
data class SendOption(val id: UUID, val name: String, val kind: ChannelKind, val institutionId: UUID?)
/** A quién se puede pasar una conversación, y por qué canales y con qué plantillas se puede empezar otra. */
data class InboxOptions(val queues: List<QueueOption>, val people: List<PersonOption>, val channels: List<SendOption>, val templates: List<Configured<TemplatePlan>>, val video: Boolean)

/** Atender conversaciones. Quien atiende pide trabajo; nadie recibe nada si no está presente y disponible en el Contact Center. */
class ConversationService(
    private val channels: ChannelRepository, private val conversations: ConversationRepository, private val adapters: ChannelAdapters, private val desk: ContactDesk, private val customers: Customers,
    private val people: Directory, private val region: RegionalPolicy, private val workload: WorkloadPolicy, private val institutions: Institutions, private val closer: ConversationCloser,
    private val store: AttachmentStore, private val gate: AccessGate, private val journal: ChannelJournal, private val guard: FileGuard, private val clock: Clock,
) : WrittenConversations {
    // ---- bandeja ----
    /** Renueva la presencia y, si la persona está disponible y tiene hueco, le entrega lo que espera. */
    suspend fun sync(caller: Caller): Inbox = follow(caller).first

    /** Lo mismo, con a quién hay que escuchar para saber que cambió: a la persona y a sus colas. */
    suspend fun follow(caller: Caller): Pair<Inbox, Set<UUID>> = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val receiving = desk.checkIn(caller.tenantId, actor.memberId, now)
        val limit = workload.conversationsPerAgent()
        val queues = desk.queuesOf(caller.tenantId, actor.memberId)
        val scope = institutions.scope(caller, actor)
        if (receiving) {
            var free = limit - conversations.mine(caller.tenantId, actor.memberId).size
            while (free-- > 0) assign(caller.tenantId, conversations.nextQueued(caller.tenantId, queues, scope) ?: break, actor.memberId, actor.displayName, SYSTEM)
        }
        Inbox(now, receiving, limit, conversations.mine(caller.tenantId, actor.memberId), conversations.queued(caller.tenantId, queues, scope, 50), conversations.notices(caller.tenantId, actor.memberId, 20)) to queues + actor.memberId
    }

    suspend fun options(caller: Caller): InboxOptions = gate.allowAny(caller, ATTENDERS) { actor ->
        val scope = institutions.scope(caller, actor)
        val all = channels.channels(caller.tenantId).filter { it.plan.active && scope.sees(it.institutionId) }
        InboxOptions(
            desk.queues(caller.tenantId).filter { it.active }.map { QueueOption(it.id, it.name, true) }, people.peopleWith(caller.tenantId, Permission.CONTACT_AGENT).map { PersonOption(it.id, it.name) },
            all.filter { it.kind.consent != null }.map { SendOption(it.id, it.plan.name, it.kind, it.institutionId) }, channels.templates(caller.tenantId).filter { it.plan.active }, all.any { it.kind == ChannelKind.VIDEO },
        )
    }

    suspend fun readNotices(caller: Caller, upTo: Long) = gate.allowAny(caller, ATTENDERS) { actor -> conversations.readNotices(caller.tenantId, actor.memberId, upTo, clock.instant()) }

    /** Para quien supervisa y no atiende. */
    suspend fun notices(caller: Caller): List<Notice> = gate.allowAny(caller, ATTENDERS) { actor -> conversations.notices(caller.tenantId, actor.memberId, 20) }

    // ---- consultar ----
    suspend fun page(caller: Caller, filter: ConversationFilter, customerId: UUID?, after: UUID?, limit: Int): List<ConversationView> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        conversations.page(caller.tenantId, institutions.scope(caller, actor), filter.copy(customers = customerId?.let { customers.family(caller.tenantId, it) }), after, limit.coerceIn(1, 200))
    }

    suspend fun detail(caller: Caller, id: UUID): ConversationDetail = gate.allowAny(caller, ATTENDERS) { actor -> detail(caller, actor, id) }

    /** Otras conversaciones con la misma dirección o el mismo cliente. */
    suspend fun related(caller: Caller, id: UUID): List<ConversationView> = gate.allowAny(caller, ATTENDERS) { actor ->
        val c = visible(caller, actor, id).conversation
        val scope = institutions.scope(caller, actor)
        val same = conversations.page(caller.tenantId, scope, ConversationFilter(contactId = c.contactId), null, 20)
        val customer = c.customerId?.let { conversations.page(caller.tenantId, scope, ConversationFilter(customers = customers.family(caller.tenantId, it)), null, 20) }.orEmpty()
        (same + customer).distinctBy { it.conversation.id }.filter { it.conversation.id != id }.sortedByDescending { it.conversation.createdAt }
    }

    suspend fun messages(caller: Caller, id: UUID, before: Long): List<MessageView> = gate.allowAny(caller, ATTENDERS) { actor ->
        visible(caller, actor, id)
        conversations.messages(caller.tenantId, id, before, PAGE)
    }

    suspend fun file(caller: Caller, id: UUID, attachmentId: UUID): Pair<Attachment, ByteArray> = gate.allowAny(caller, ATTENDERS) { actor ->
        visible(caller, actor, id)
        val attachment = conversations.attachments(caller.tenantId, id, setOf(attachmentId)).singleOrNull() ?: throw NotFoundException("No existe ese adjunto.")
        attachment to (store.read(caller.tenantId, attachment.file) ?: throw NotFoundException("Ese archivo ya no está disponible."))
    }

    override suspend fun written(caller: Caller, actor: Actor, id: UUID): WrittenConversation? {
        val c = try { visible(caller, actor, id).conversation } catch (e: NotFoundException) { return null }
        val channel = channel(caller, c)
        val names = listOfNotNull(conversations.contact(caller.tenantId, c.contactId)?.name, c.customerId?.let { customers.find(caller.tenantId, it)?.name })
        val said = conversations.messages(caller.tenantId, id, null, READ_AT_ONCE).map { it.message }.filter { it.direction != MessageDirection.NOTE && it.body.isNotBlank() }
        return WrittenConversation(
            id, c.institutionId, c.agentId, channel.kind.name, c.subject, c.agentId == actor.memberId && c.status == ConversationStatus.ASSIGNED, names, said.map { WrittenMessage(it.direction == MessageDirection.OUT, it.body, it.createdAt) },
            templates(caller, channel.kind).map { ReadyText(it.id, it.plan.name, it.plan.body) },
        )
    }

    // ---- atender ----
    /** Toma una conversación de la cola, aunque se haya llegado al límite o no se esté disponible para llamadas. */
    suspend fun claim(caller: Caller, id: UUID): ConversationDetail = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val c = conversations.lock(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa conversación.")
        if (c.status != ConversationStatus.QUEUED) throw ConflictException("Otra persona ya la tomó.")
        if (c.queueId !in desk.queuesOf(caller.tenantId, actor.memberId)) throw ConflictException("Esa conversación está en una cola que no atiendes.")
        assign(caller.tenantId, c, actor.memberId, actor.displayName, actor.email)
        detail(caller, actor, id)
    }

    suspend fun seen(caller: Caller, id: UUID, seq: Long) = onMine(caller, id) { _, _ -> conversations.seen(caller.tenantId, id, seq) }

    suspend fun send(caller: Caller, id: UUID, draft: Draft): ConversationDetail = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val c = mine(caller, actor, id)
        post(caller, actor, channel(caller, c), c, draft)
        detail(caller, actor, id)
    }

    /** Nota interna: la persona no la ve nunca. También la puede dejar quien supervisa. */
    suspend fun note(caller: Caller, id: UUID, text: String): ConversationDetail = gate.allowAny(caller, ATTENDERS) { actor ->
        val c = changeable(caller, actor, id)
        val body = message(text, "Nota", 2000) ?: throw InvalidInputException("Escribe la nota.")
        conversations.append(caller.tenantId, Message(UUID.randomUUID(), id, c.channelId, MessageDirection.NOTE, actor.memberId, body, MessageStatus.INTERNAL, clock.instant()))
        detail(caller, actor, id)
    }

    /** Vuelve a intentar un envío fallido. */
    suspend fun retry(caller: Caller, id: UUID, messageId: UUID): ConversationDetail = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val c = mine(caller, actor, id)
        val failed = conversations.lockMessage(caller.tenantId, messageId)?.takeIf { it.conversationId == id && it.status == MessageStatus.FAILED } ?: throw ConflictException("Ese mensaje no está pendiente de repetir.")
        if (failed.templateId == null && !c.open(channel(caller, c).kind, clock.instant())) throw closedWindow()
        conversations.saveDelivery(caller.tenantId, failed.copy(status = MessageStatus.PENDING, attempts = 0, nextAttemptAt = clock.instant(), error = null))
        detail(caller, actor, id)
    }

    /** Sube un archivo. No sale hasta que se envía un mensaje que lo lleve. */
    suspend fun upload(caller: Caller, id: UUID, name: String, contentType: String, bytes: ByteArray): Attachment = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val c = mine(caller, actor, id)
        if (!channel(caller, c).kind.attachments) throw ConflictException("Este canal no admite adjuntos.")
        if (!store.ready) throw ConflictException("El servidor no tiene configurado dónde guardar adjuntos.")
        val type = FileType.of(contentType, bytes)
        val clean = FileType.name(name)
        guard.check(bytes)
        Attachment(UUID.randomUUID(), id, null, store.save(caller.tenantId, bytes), clean, type.contentType, bytes.size.toLong()).also { conversations.insert(caller.tenantId, it, actor.memberId, clock.instant()) }
    }

    /** Abre una sala y envía su enlace por la misma conversación. Devuelve el enlace para quien atiende. */
    suspend fun invite(caller: Caller, id: UUID): String = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val c = mine(caller, actor, id)
        val video = channels.channels(caller.tenantId).filter { it.kind == ChannelKind.VIDEO && it.plan.active && (it.institutionId == null || it.institutionId == c.institutionId) }.maxByOrNull { it.institutionId != null }
        val adapter = video?.let { adapters.find(it.plan.provider, it.plan.providerVersion) as? VideoAdapter } ?: throw ConflictException("No hay un canal de video activo para esta conversación.")
        val room = adapter.room(video.plan.settings)
        post(caller, actor, channel(caller, c), c, Draft("Te invito a una videollamada. Entra aquí: $room"))
        journal.record(caller, actor, "conversation.video_invited", "conversation", id, after = mapOf("channelId" to video.id))
        room
    }

    /** Dice de quién es la dirección. Vale también para sus próximas conversaciones. */
    suspend fun identify(caller: Caller, id: UUID, customerId: UUID): ConversationDetail = gate.allowAny(caller, ATTENDERS) { actor ->
        // Mismo orden de bloqueo que al recibir un mensaje: primero la dirección.
        val contact = conversations.lockContact(caller.tenantId, visible(caller, actor, id).conversation.contactId)!!
        val c = changeable(caller, actor, id)
        val customer = customers.find(caller.tenantId, customerId)?.takeIf { it.institutionId == c.institutionId } ?: throw InvalidInputException("No existe ese cliente en la misma institución.")
        conversations.saveContact(caller.tenantId, contact.copy(customerId = customer.id))
        conversations.update(caller.tenantId, c.copy(customerId = customer.id))
        event(caller, id, ConversationEventKind.IDENTIFIED, customer.name, actor.email)
        journal.record(caller, actor, "conversation.identified", "conversation", id, mapOf("customerId" to c.customerId), mapOf("customerId" to customer.id))
        // Si pidió la baja antes de saberse quién era, ahora consta en su ficha.
        val consent = channel(caller, c).kind.consent
        if (contact.optedOutAt != null && consent != null) customers.optOut(caller.tenantId, customer.id, consent, OFFERS, "Pidió la baja en el canal antes de ser identificado", SYSTEM)
        detail(caller, actor, id)
    }

    /** Pasa la conversación a una cola o a una persona. La persona recibe la conversación aunque ya tenga otras. */
    suspend fun transfer(caller: Caller, id: UUID, queueId: UUID?, memberId: UUID?, reason: String) = gate.allowAny(caller, ATTENDERS) { actor ->
        val c = changeable(caller, actor, id)
        val why = requiredText(reason, "Motivo", 200)
        if ((queueId == null) == (memberId == null)) throw InvalidInputException("Elige una cola o una persona.")
        val to = if (queueId != null) {
            val queue = desk.queues(caller.tenantId).find { it.id == queueId && it.active } ?: throw InvalidInputException("No existe esa cola activa.")
            conversations.update(caller.tenantId, c.queued(queue.id))
            queue.name
        } else {
            val person = people.peopleWith(caller.tenantId, Permission.CONTACT_AGENT).find { it.id == memberId } ?: throw InvalidInputException("Esa persona no atiende en el Contact Center.")
            if (person.id == c.agentId) throw ConflictException("Esa persona ya la atiende.")
            if (!institutions.sees(caller.tenantId, person.id, c.institutionId)) throw InvalidInputException("Esa persona no tiene acceso a la institución de esta conversación.")
            conversations.update(caller.tenantId, c.assigned(person.id, clock.instant()).copy(seenSeq = 0))
            if (person.id != actor.memberId) conversations.notify(caller.tenantId, listOf(person.id), id, NoticeKind.ASSIGNED, "${actor.displayName} te pasó una conversación: $why", clock.instant())
            person.name
        }
        event(caller, id, ConversationEventKind.TRANSFERRED, "A «$to»: $why", actor.email)
        journal.record(caller, actor, "conversation.transferred", "conversation", id, mapOf("queueId" to c.queueId, "agentId" to c.agentId), mapOf("queueId" to queueId, "agentId" to memberId, "reason" to why))
    }

    suspend fun close(caller: Caller, id: UUID, dispositionId: UUID?, notes: String?, reason: String? = null, answers: Map<String, String> = emptyMap()) = gate.allowAny(caller, ATTENDERS) { actor ->
        val c = changeable(caller, actor, id)
        val channel = channel(caller, c)
        val usable = desk.dispositions(caller.tenantId, channel.plan.dispositionIds, today())
        val chosen = dispositionId?.let { d -> usable.find { it.id == d } ?: throw InvalidInputException("Esa tipificación no está vigente en este canal.") }
        if (chosen == null && usable.isNotEmpty()) throw InvalidInputException("Elige cómo terminó la conversación.")
        if (chosen != null && usable.any { it.parentId == chosen.id }) throw InvalidInputException("Elige una subtipificación de «${chosen.name}».")
        if (chosen == null && (reason != null || answers.isNotEmpty())) throw InvalidInputException("Este canal no usa tipificaciones.")
        val closing = chosen?.let { desk.closing(caller.tenantId, it.id, reason, answers) }
        if (chosen?.optOut == true) optOut(caller, actor, channel, c)
        val name = chosen?.let { d -> generateSequence(d) { c -> usable.find { it.id == c.parentId } }.map { it.name }.toList().asReversed().joinToString(" · ") }
        closer.close(
            caller.tenantId, c.copy(dispositionId = chosen?.id, dispositionVersion = chosen?.version, result = chosen?.result, notes = message(notes, "Notas", 2000), closeReason = closing?.reason, formId = closing?.formId, formVersion = closing?.formVersion, answers = closing?.answers), name, actor.email, caller.correlationId,
        )
        journal.record(caller, actor, "conversation.closed", "conversation", id, after = mapOf("dispositionId" to chosen?.id))
    }

    /** Escribe primero a un cliente. Rige su consentimiento para ese canal y esa finalidad. */
    suspend fun start(caller: Caller, new: NewConversation): ConversationDetail = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
        val now = clock.instant()
        val channel = channels.channel(caller.tenantId, new.channelId)?.takeIf { it.plan.active && institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese canal activo.")
        val consent = channel.kind.consent ?: throw ConflictException("En este canal la conversación la empieza la persona.")
        if (new.purpose == Purpose.DATA_SHARING) throw InvalidInputException("Se escribe para publicidad, ventas o atención.")
        if (channel.plan.queueId !in desk.queuesOf(caller.tenantId, actor.memberId)) throw ConflictException("No atiendes la cola de ese canal.")
        val target = customers.writable(caller.tenantId, new.customerId, consent, new.purpose)?.takeIf { it.customer.institutionId == channel.institutionId } ?: throw InvalidInputException("No existe ese cliente en la misma institución.")
        if (if (new.purpose == Purpose.SERVICE) target.consent == false else target.consent != true) throw ConflictException("Este cliente no ha autorizado mensajes por este canal para esa finalidad.")
        if (target.addresses.isEmpty()) throw ConflictException("La ficha del cliente no tiene ${if (channel.kind == ChannelKind.EMAIL) "correo" else "teléfono"}.")
        val address = new.address?.let { channel.kind.address(it) } ?: target.addresses.first()
        if (address !in target.addresses) throw InvalidInputException("Esa dirección no es de este cliente.")
        val contact = conversations.lockContact(caller.tenantId, channel.id, address, null, null, now)
        if (contact.optedOutAt != null && new.purpose != Purpose.SERVICE) throw ConflictException("Desde esa dirección pidieron no recibir más ofertas.")
        if (contact.customerId != null && customers.find(caller.tenantId, contact.customerId)?.id != target.customer.id) throw ConflictException("Esa dirección ya se identificó como de otro cliente.")
        if (conversations.lockOpenOf(caller.tenantId, contact.id) != null) throw ConflictException("Ya hay una conversación abierta con esa dirección.")
        conversations.saveContact(caller.tenantId, contact.copy(customerId = target.customer.id))
        val c = Conversation(
            UUID.randomUUID(), channel.institutionId, channel.id, contact.id, target.customer.id, channel.plan.queueId!!, Origin.OUTBOUND, new.purpose, optionalText(new.subject, "Asunto", 150), ConversationStatus.ASSIGNED, 5,
            actor.memberId, now, assignedAt = now, lastInboundAt = conversations.lastInbound(caller.tenantId, contact.id),
        )
        if (channel.kind == ChannelKind.EMAIL && c.subject == null) throw InvalidInputException("Escribe el asunto del correo.")
        conversations.insert(caller.tenantId, c)
        event(caller, c.id, ConversationEventKind.CREATED, null, actor.email)
        post(caller, actor, channel, c, new.draft)
        journal.record(caller, actor, "conversation.started", "conversation", c.id, after = mapOf("channelId" to channel.id, "customerId" to target.customer.id, "purpose" to new.purpose.name))
        detail(caller, actor, c.id)
    }

    // ---- supervisión ----
    suspend fun live(caller: Caller): List<LiveChannel> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor -> conversations.live(caller.tenantId, institutions.scope(caller, actor), clock.instant()) }

    /** [days] = días hacia atrás desde ahora. */
    suspend fun report(caller: Caller, days: Int): ChannelReport = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        if (days !in 1..366) throw InvalidInputException("El periodo va de 1 a 366 días.")
        conversations.report(caller.tenantId, institutions.scope(caller, actor), clock.instant() - Duration.ofDays(days.toLong()))
    }

    // ---- interno ----
    private suspend fun assign(tenantId: UUID, c: Conversation, memberId: UUID, name: String, by: String) {
        val now = clock.instant()
        conversations.update(tenantId, c.assigned(memberId, now))
        conversations.append(tenantId, c.id, ConversationEvent(ConversationEventKind.ASSIGNED, name, by, now))
    }

    private suspend fun post(caller: Caller, actor: Actor, channel: Channel, c: Conversation, draft: Draft) {
        val now = clock.instant()
        if (!channel.plan.active) throw ConflictException("El canal está desactivado.")
        val template = draft.templateId?.let { id -> templates(caller, channel.kind).find { it.id == id } ?: throw InvalidInputException("Esa plantilla no se puede usar en este canal.") }
        if (template != null && !draft.text.isNullOrBlank()) throw InvalidInputException("Envía un texto o una plantilla, no los dos.")
        if (template == null && !c.open(channel.kind, now)) throw closedWindow()
        val files = conversations.attachments(caller.tenantId, c.id, draft.attachmentIds).filter { it.messageId == null }
        if (files.size != draft.attachmentIds.size || files.size > 10) throw InvalidInputException("Alguno de los adjuntos no existe o ya se envió. Máximo 10 por mensaje.")
        val body = template?.plan?.render(draft.values) ?: message(draft.text, "Mensaje", channel.kind.maxText) ?: if (files.isNotEmpty()) "" else throw InvalidInputException("Escribe el mensaje.")
        if (body.length > channel.kind.maxText) throw InvalidInputException("El mensaje admite hasta ${channel.kind.maxText} caracteres en este canal.")
        val message = Message(
            UUID.randomUUID(), c.id, channel.id, MessageDirection.OUT, actor.memberId, body, MessageStatus.PENDING, now, template?.id, template?.version, draft.values.takeIf { template != null && it.isNotEmpty() }, nextAttemptAt = now,
        )
        val seq = conversations.append(caller.tenantId, message)
        if (files.isNotEmpty()) conversations.attach(caller.tenantId, message.id, draft.attachmentIds)
        // Solo se ha visto lo que ya estaba al contestar.
        conversations.update(caller.tenantId, c.answered(now).copy(seenSeq = maxOf(c.seenSeq, seq)))
    }

    private suspend fun optOut(caller: Caller, actor: Actor, channel: Channel, c: Conversation) {
        val contact = conversations.contact(caller.tenantId, c.contactId)!!
        if (contact.optedOutAt == null) conversations.saveContact(caller.tenantId, contact.copy(optedOutAt = clock.instant()))
        event(caller, c.id, ConversationEventKind.OPTED_OUT, null, actor.email)
        val consent = channel.kind.consent ?: return
        c.customerId?.let { customers.optOut(caller.tenantId, it, consent, OFFERS + c.purpose, "Lo pidió en una conversación del canal «${channel.plan.name}»", actor.email) }
    }

    /** Fuera de la ventana, WhatsApp solo acepta plantillas aprobadas; en los demás canales una plantilla es un texto listo para usar. */
    private suspend fun templates(caller: Caller, kind: ChannelKind) = channels.templates(caller.tenantId).filter { it.plan.active && kind in it.plan.kinds && (kind != ChannelKind.WHATSAPP || it.plan.approved) && kind != ChannelKind.SOCIAL }

    private suspend fun channel(caller: Caller, c: Conversation) = channels.channel(caller.tenantId, c.channelId)!!

    private suspend fun <T> onMine(caller: Caller, id: UUID, step: suspend (Actor, Conversation) -> T): T = gate.allow(caller, Permission.CONTACT_AGENT) { actor -> step(actor, mine(caller, actor, id)) }

    private suspend fun mine(caller: Caller, actor: Actor, id: UUID): Conversation =
        conversations.lock(caller.tenantId, id)?.takeIf { it.agentId == actor.memberId && it.status == ConversationStatus.ASSIGNED } ?: throw NotFoundException("Ya no atiendes esa conversación.")

    /** La cambia quien la atiende o quien supervisa, mientras siga abierta. */
    private suspend fun changeable(caller: Caller, actor: Actor, id: UUID): Conversation {
        visible(caller, actor, id)
        val c = conversations.lock(caller.tenantId, id)!!
        if (c.status == ConversationStatus.CLOSED) throw ConflictException("La conversación ya se cerró.")
        if (c.agentId != actor.memberId && Permission.CONTACT_SUPERVISE !in actor.permissions) throw ConflictException("Esa conversación la atiende otra persona o sigue en la cola.")
        return c
    }

    /** Supervisión ve las de sus instituciones. Quien atiende ve las suyas, las de sus colas y las anteriores de a quien está atendiendo. */
    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): ConversationView {
        val view = conversations.find(caller.tenantId, id)
        val c = view?.conversation?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa conversación.")
        val allowed = Permission.CONTACT_SUPERVISE in actor.permissions || c.agentId == actor.memberId || (c.status == ConversationStatus.QUEUED && c.queueId in desk.queuesOf(caller.tenantId, actor.memberId)) ||
            conversations.attendsRelated(caller.tenantId, actor.memberId, c, c.customerId?.let { customers.family(caller.tenantId, it) }.orEmpty())
        if (!allowed) throw NotFoundException("No existe esa conversación.")
        return view
    }

    private suspend fun detail(caller: Caller, actor: Actor, id: UUID): ConversationDetail {
        val view = visible(caller, actor, id)
        val c = view.conversation
        val now = clock.instant()
        val channel = channel(caller, c)
        val contact = conversations.contact(caller.tenantId, c.contactId)!!
        val possible = if (c.customerId != null) emptyList() else when (channel.kind) {
            ChannelKind.WHATSAPP, ChannelKind.SMS -> if (ChannelKind.BUSINESS_ID.matches(contact.address)) emptyList() else customers.similar(caller.tenantId, c.institutionId, null, contact.address)
            ChannelKind.EMAIL -> customers.similar(caller.tenantId, c.institutionId, contact.address, null)
            else -> contact.email?.let { customers.similar(caller.tenantId, c.institutionId, it, null) }.orEmpty()
        }
        val dispositions = desk.dispositions(caller.tenantId, channel.plan.dispositionIds, today())
        return ConversationDetail(
            now, view, conversations.messages(caller.tenantId, id, null, PAGE), conversations.events(caller.tenantId, id), c.agentId == actor.memberId && c.status == ConversationStatus.ASSIGNED, c.open(channel.kind, now),
            channel.kind.attachments && store.ready, templates(caller, channel.kind), dispositions, possible, contact.optedOutAt != null,
            desk.forms(caller.tenantId, dispositions.mapNotNull { it.formId }.toSet()), c.customerId?.let { customers.history(caller.tenantId, it, HISTORY) }.orEmpty(),
        )
    }

    private suspend fun event(caller: Caller, id: UUID, kind: ConversationEventKind, detail: String?, by: String) = conversations.append(caller.tenantId, id, ConversationEvent(kind, detail, by, clock.instant()))

    private suspend fun today() = clock.instant().atZone(ZoneId.of(region.timezone())).toLocalDate()

    private fun closedWindow() = ConflictException("Pasaron más de 24 horas desde el último mensaje de la persona. En este canal solo se puede continuar con una plantilla aprobada.")

    private companion object {
        const val PAGE = 50
        const val HISTORY = 20
        const val READ_AT_ONCE = 200
        val ATTENDERS = setOf(Permission.CONTACT_AGENT, Permission.CONTACT_SUPERVISE)
        val OFFERS = setOf(Purpose.MARKETING, Purpose.SALES)
    }
}
