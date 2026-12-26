package org.stuvvion.cx.omnichannel.application

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.omnichannel.api.SentListener
import org.stuvvion.cx.omnichannel.api.SentStatus
import org.stuvvion.cx.omnichannel.domain.Attachment
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.Contact
import org.stuvvion.cx.omnichannel.domain.Conversation
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.Message
import org.stuvvion.cx.omnichannel.domain.MessageDirection
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.omnichannel.domain.Origin
import org.stuvvion.cx.omnichannel.domain.asksToStop
import org.stuvvion.cx.omnichannel.domain.deadline
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.FileGuard
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException

internal const val SYSTEM = "sistema"

/** Todo lo que llega de fuera, sea cual sea el canal: a qué conversación va, quién la atiende y para cuándo. */
class Intake(
    private val channels: ChannelRepository, private val conversations: ConversationRepository, private val adapters: ChannelAdapters, private val directory: ChannelDirectory, private val customers: Customers,
    private val region: RegionalPolicy, private val institutions: Institutions, private val store: AttachmentStore, private val box: SecretBox, private val gate: AccessGate, private val journal: ChannelJournal,
    private val guard: FileGuard, private val listeners: List<SentListener>, private val tx: TenantTransaction, private val clock: Clock,
) {
    /** Aviso de un proveedor. Se puede repetir sin efecto. */
    suspend fun webhook(channelId: UUID, request: Webhook) {
        val target = target(channelId)
        record(target.tenantId, target.channel, target.adapter.receive(Webhook(request.headers, request.body, request.url, target.channel.plan.settings), target.keys))
    }

    /** El proveedor comprueba la dirección de avisos antes de usarla. */
    suspend fun challenge(channelId: UUID, query: Map<String, String>): String = target(channelId).let { it.adapter.challenge(query, it.keys) } ?: throw ForbiddenOperationException("La comprobación no coincide con la del canal.")

    private class Target(val tenantId: UUID, val channel: Channel, val adapter: MessagingAdapter, val keys: ChannelKeys)
    private suspend fun target(channelId: UUID): Target {
        val tenantId = directory.ofChannel(channelId) ?: throw NotFoundException("No existe ese canal.")
        val (channel, sealed) = tx.inTenant(tenantId) { channels.channel(tenantId, channelId)!! to channels.secrets(tenantId)[channelId] }
        val adapter = adapters.find(channel.plan.provider, channel.plan.providerVersion) as? MessagingAdapter
        if (!channel.plan.active || adapter == null || !adapter.webhook || sealed == null || !box.ready) throw ForbiddenOperationException("Este canal no recibe avisos.")
        return Target(tenantId, channel, adapter, ChannelKeys.unpack(box.open(sealed, channelId)))
    }

    /** Cada aviso en su transacción. Repetirlos no tiene efecto. */
    suspend fun record(tenantId: UUID, channel: Channel, signals: List<Signal>) {
        val channelId = channel.id
        for (signal in signals) tx.inTenant(tenantId) {
            when (signal) {
                is Signal.Incoming -> try { accept(tenantId, channel, signal) } catch (_: InvalidInputException) { /* Una dirección ilegible no debe hacer que el proveedor repita todo el aviso. */ }
                is Signal.StatusChanged -> {
                    val message = conversations.lockSent(tenantId, channelId, signal.reference)
                    // Lo que no es de una conversación lo escribió otro contexto.
                    if (message == null) SentStatus.entries.find { it.name == signal.status.name }?.let { status -> listeners.forEach { it.changed(tenantId, channelId, signal.reference, status, signal.error) } }
                    else if (message.status.advancesTo(signal.status)) settled(tenantId, message.copy(status = signal.status, error = signal.error?.take(300), nextAttemptAt = null))
                }
            }
        }
    }

    /** Hace como si alguien escribiera. Solo en canales simulados. */
    suspend fun simulate(caller: Caller, channelId: UUID, from: String, name: String?, text: String): UUID = gate.allow(caller, Permission.CHANNELS_MANAGE) { actor ->
        val channel = channels.channel(caller.tenantId, channelId)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese canal.")
        if (adapters.find(channel.plan.provider, channel.plan.providerVersion)?.simulated != true) throw ConflictException("Solo un canal simulado admite mensajes de prueba.")
        if (!channel.plan.active) throw ConflictException("El canal está desactivado.")
        if (text.isBlank()) throw InvalidInputException("Escribe el mensaje.")
        accept(caller.tenantId, channel, Signal.Incoming(from, name, text))!!.also { journal.record(caller, actor, "channel.simulated", "channel", channelId, after = mapOf("conversationId" to it)) }
    }

    /** Guarda el mensaje. Devuelve su conversación, o null si ya se había recibido. Dentro de la transacción del tenant. */
    suspend fun accept(tenantId: UUID, channel: Channel, incoming: Signal.Incoming): UUID? {
        val name = incoming.name?.filterNot { it.isISOControl() }?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
        return accept(tenantId, channel, conversations.lockContact(tenantId, channel.id, channel.kind.address(incoming.from), incoming.alias?.let { channel.kind.address(it) }, name, clock.instant()), incoming)
    }

    /** [contact] ya está bloqueado: dos mensajes a la vez de la misma persona no abren dos conversaciones. */
    suspend fun accept(tenantId: UUID, channel: Channel, contact: Contact, incoming: Signal.Incoming): UUID? {
        if (incoming.externalId != null && conversations.alreadyReceived(tenantId, channel.id, incoming.externalId)) return null
        val now = clock.instant()
        val zone = ZoneId.of(region.timezone())
        val plan = channel.plan
        val text = incoming.text.replace("\r\n", "\n").filterNot { it.isISOControl() && it != '\n' && it != '\t' }.trim().take(MAX_TEXT)
        val current = conversations.lockOpenOf(tenantId, contact.id)
        val conversation = current ?: opened(tenantId, channel, contact, incoming.subject, text, now)
        val first = conversation.firstReplyAt == null
        conversations.update(tenantId, conversation.received(now, plan.hours.deadline(now, if (first) plan.firstReplyMinutes else plan.nextReplyMinutes, zone)))

        val message = Message(UUID.randomUUID(), conversation.id, channel.id, MessageDirection.IN, null, text, MessageStatus.RECEIVED, now, externalId = incoming.externalId)
        conversations.append(tenantId, message)
        val lost = incoming.files.take(MAX_FILES).filterNot { saved(tenantId, message, it, now) }.map { it.name.take(100) } + incoming.files.drop(MAX_FILES).map { it.name.take(100) }
        if (lost.isNotEmpty()) note(tenantId, conversation, "No se guardaron estos adjuntos: ${lost.joinToString()}", now)

        if (asksToStop(text)) stop(tenantId, channel, conversation, contact, text, now)
        // Una sola respuesta automática por conversación: nunca se contesta a otra máquina en bucle.
        if (current == null) (if (plan.hours?.openAt(now, zone) == false) plan.away else plan.welcome)?.let { automatic(tenantId, conversation, it, now) }
        return conversation.id
    }

    private suspend fun opened(tenantId: UUID, channel: Channel, contact: Contact, subject: String?, text: String, now: Instant): Conversation {
        val rule = channel.plan.route(listOfNotNull(subject, text).joinToString(" "))
        // La ficha pudo unirse a otra desde la última vez.
        val customer = contact.customerId?.let { customers.find(tenantId, it) }
        val clean = subject?.filterNot { it.isISOControl() }?.trim()?.take(150)?.takeIf { it.isNotEmpty() }
        val conversation = Conversation(
            UUID.randomUUID(), channel.institutionId, channel.id, contact.id, customer?.id, rule?.queueId ?: channel.plan.queueId!!, Origin.INBOUND, Purpose.SERVICE, clean, ConversationStatus.QUEUED, rule?.priority ?: 5, null, now,
        )
        conversations.insert(tenantId, conversation)
        conversations.append(tenantId, conversation.id, ConversationEvent(ConversationEventKind.CREATED, null, SYSTEM, now))
        return conversation
    }

    /** No interrumpe la atención: solo impide que se le vuelva a escribir para ofrecerle algo. */
    private suspend fun stop(tenantId: UUID, channel: Channel, conversation: Conversation, contact: Contact, text: String, now: Instant) {
        if (contact.optedOutAt != null) return
        conversations.saveContact(tenantId, contact.copy(optedOutAt = now))
        conversations.append(tenantId, conversation.id, ConversationEvent(ConversationEventKind.OPTED_OUT, null, SYSTEM, now))
        val consent = channel.kind.consent ?: return
        contact.customerId?.let { customers.optOut(tenantId, it, consent, setOf(Purpose.MARKETING, Purpose.SALES), "Escribió «${text.take(60)}» en el canal «${channel.plan.name}»", SYSTEM) }
    }

    private suspend fun saved(tenantId: UUID, message: Message, file: IncomingFile, now: Instant): Boolean {
        if (!store.ready) return false
        val (type, name) = try { (FileType.of(file.contentType, file.bytes) to FileType.name(file.name)).also { guard.check(file.bytes) } } catch (_: InvalidInputException) { return false }
        conversations.insert(tenantId, Attachment(UUID.randomUUID(), message.conversationId, message.id, store.save(tenantId, file.bytes), name, type.contentType, file.bytes.size.toLong()), null, now)
        return true
    }

    private suspend fun note(tenantId: UUID, conversation: Conversation, text: String, now: Instant) =
        conversations.append(tenantId, Message(UUID.randomUUID(), conversation.id, conversation.channelId, MessageDirection.NOTE, null, text, MessageStatus.INTERNAL, now))

    private suspend fun automatic(tenantId: UUID, conversation: Conversation, text: String, now: Instant) =
        conversations.append(tenantId, Message(UUID.randomUUID(), conversation.id, conversation.channelId, MessageDirection.OUT, null, text, MessageStatus.PENDING, now, nextAttemptAt = now))

    /** Guarda cómo va un envío y avisa a quien atiende si falló. */
    internal suspend fun settled(tenantId: UUID, message: Message) {
        conversations.saveDelivery(tenantId, message)
        if (message.status != MessageStatus.FAILED) return
        val view = conversations.find(tenantId, message.conversationId)!!
        val to = message.authorId ?: view.conversation.agentId ?: return
        conversations.notify(tenantId, listOf(to), message.conversationId, NoticeKind.DELIVERY_FAILED, "No se entregó un mensaje a ${view.customerName ?: view.contactName ?: view.address}: ${message.error ?: "sin detalle"}", clock.instant())
    }

    private companion object {
        const val MAX_TEXT = 20_000
        const val MAX_FILES = 10
    }
}
