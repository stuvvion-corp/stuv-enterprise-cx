package org.stuvvion.cx.omnichannel.application

import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.withTimeoutOrNull
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.Conversation
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.Message
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.CxException

/**
 * Envía lo pendiente. La llamada al proveedor va fuera de toda transacción: el mensaje se reserva, se envía y se anota el resultado.
 * Si el servidor cae en medio, la reserva vence y se envía otra vez con la misma referencia: entrega al menos una vez.
 */
class Courier(
    private val channels: ChannelRepository, private val conversations: ConversationRepository, private val adapters: ChannelAdapters, private val directory: ChannelDirectory, private val intake: Intake,
    private val store: AttachmentStore, private val box: SecretBox, private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun deliver() {
        for (tenant in directory.tenantsWith(ChannelWork.DELIVERY)) {
            // Con tope, para que un espacio con mucho trabajo no deje esperando a los demás.
            var sent = 0
            while (sent < BATCH && deliverNext(tenant)) sent++
        }
    }

    private suspend fun deliverNext(tenantId: UUID): Boolean {
        val message = tx.inTenant(tenantId) { conversations.claim(tenantId, clock.instant(), clock.instant() + LEASE) } ?: return false
        val result = try {
            withTimeoutOrNull(TIMEOUT.toMillis()) { send(tenantId, message) } ?: Delivery.Rejected("El proveedor no respondió a tiempo", true)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Delivery.Rejected("Falló la conexión con el proveedor (${e.javaClass.simpleName})", true) }
        tx.inTenant(tenantId) {
            val now = clock.instant()
            val current = conversations.lockMessage(tenantId, message.id)!!
            when (result) {
                is Delivery.Accepted -> {
                    // El proveedor pudo avisar de la entrega antes de que terminara el envío.
                    val status = if (current.status.advancesTo(result.status)) result.status else current.status
                    conversations.saveDelivery(tenantId, current.copy(status = status, externalId = result.externalId ?: current.externalId, sentAt = now, nextAttemptAt = null, error = null))
                }
                is Delivery.Rejected -> if (current.status == MessageStatus.SENDING) {
                    val again = result.retry && message.attempts < MAX_ATTEMPTS
                    intake.settled(tenantId, current.copy(status = if (again) MessageStatus.PENDING else MessageStatus.FAILED, nextAttemptAt = if (again) now + Duration.ofSeconds(5L shl message.attempts) else null, error = result.reason.take(300)))
                }
            }
        }
        return true
    }

    private suspend fun send(tenantId: UUID, message: Message): Delivery {
        class Job(val outgoing: Outgoing, val adapter: MessagingAdapter)
        val job = tx.inTenant(tenantId) {
            val channel = channels.channel(tenantId, message.channelId)!!
            val adapter = adapters.find(channel.plan.provider, channel.plan.providerVersion) as? MessagingAdapter
            if (!channel.plan.active || adapter == null) return@inTenant null
            val view = conversations.find(tenantId, message.conversationId)!!
            val template = message.templateId?.let { id ->
                val plan = channels.templates(tenantId).first { it.id == id }.plan
                plan.externalName?.let { name -> OutgoingTemplate(name, plan.language, plan.variables.map { message.templateValues.orEmpty()[it].orEmpty() }) }
            }
            val files = conversations.attachmentsOf(tenantId, message.id).map { OutgoingFile(it.name, it.contentType, store.read(tenantId, it.file) ?: return@inTenant null) }
            val keys = channels.secrets(tenantId)[channel.id]?.takeIf { box.ready }?.let { ChannelKeys.unpack(box.open(it, channel.id)) } ?: ChannelKeys.NONE
            Job(Outgoing(ChannelSite(tenantId, channel.institutionId), message.id, channel.kind, channel.id, channel.plan.settings, keys, view.address, view.conversation.subject, message.body, template, files, replyTo = conversations.lastReceived(tenantId, message.conversationId)), adapter)
        } ?: return Delivery.Rejected("El canal está desactivado, su proveedor no está disponible o falta un adjunto", false)
        return job.adapter.send(job.outgoing)
    }

    private companion object {
        const val BATCH = 50
        const val MAX_ATTEMPTS = 5
        val LEASE: Duration = Duration.ofMinutes(2)
        val TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}

/** Trae lo que llegó a los canales cuyo proveedor no avisa, como un buzón de correo. */
class Collector(
    private val channels: ChannelRepository, private val adapters: ChannelAdapters, private val directory: ChannelDirectory, private val intake: Intake, private val box: SecretBox, private val tx: TenantTransaction, private val clock: Clock,
    private val interval: Duration,
) {
    private val polled = adapters.all.filterIsInstance<PolledAdapter>().map { it.provider }.toSet()

    suspend fun collect() {
        if (polled.isEmpty() || !box.ready) return
        for (tenant in directory.tenantsUsing(polled)) {
            val all = tx.inTenant(tenant) { channels.channels(tenant) }
            for (channel in all) (adapters.find(channel.plan.provider, channel.plan.providerVersion) as? PolledAdapter)?.takeIf { channel.plan.active }?.let { check(tenant, channel, it) }
        }
    }

    private suspend fun check(tenantId: UUID, channel: Channel, adapter: PolledAdapter) {
        val (state, sealed) = tx.inTenant(tenantId) { channels.takePoll(tenantId, channel.id, clock.instant(), clock.instant() + interval)?.let { it to channels.secrets(tenantId)[channel.id] } } ?: return
        val next = try {
            val found = withTimeoutOrNull(TIMEOUT.toMillis()) { adapter.poll(ChannelSite(tenantId, channel.institutionId), channel.plan.settings, sealed?.let { ChannelKeys.unpack(box.open(it, channel.id)) } ?: ChannelKeys.NONE, state.cursor) }
            if (found == null) PollState(state.cursor, "El proveedor no respondió a tiempo.", null) else { intake.record(tenantId, channel, found.signals); PollState(found.cursor, null, null) }
        } catch (e: CancellationException) { throw e } catch (e: CxException) { PollState(state.cursor, e.message, null) } catch (_: Exception) { PollState(state.cursor, "No se pudo leer lo que llega a este canal.", null) }
        tx.inTenant(tenantId) { channels.savePoll(tenantId, channel.id, next, clock.instant()) }
    }

    private companion object { val TIMEOUT: Duration = Duration.ofMinutes(2) }
}

/** Repaso periódico: plazos vencidos, conversaciones de quien se fue y las que la persona dejó de contestar. */
class Keeper(
    private val channels: ChannelRepository, private val conversations: ConversationRepository, private val directory: ChannelDirectory, private val desk: ContactDesk, private val people: Directory,
    private val institutions: Institutions, private val closer: ConversationCloser, private val store: AttachmentStore, private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun sweep() {
        for (tenant in directory.tenantsWith(ChannelWork.CARE)) {
            val files = tx.inTenant(tenant) { if (conversations.lockCare(tenant)) care(tenant) else emptyList() }
            files.forEach { store.delete(it) }
        }
    }

    private suspend fun care(tenantId: UUID): List<String> {
        val now = clock.instant()
        for (c in conversations.lockUnattended(tenantId, desk.present(tenantId, now), now - ABSENCE, BATCH)) {
            conversations.update(tenantId, c.queued(c.queueId))
            event(tenantId, c, ConversationEventKind.RETURNED, "Quien atendía se desconectó")
        }
        val overdue = conversations.lockOverdue(tenantId, now, BATCH)
        if (overdue.isNotEmpty()) {
            val names = desk.queues(tenantId).filter { it.active }.associate { it.id to it.name }
            val escalations = channels.channels(tenantId).associate { it.id to it.plan.escalationQueueId }
            val supervisors = people.peopleWith(tenantId, Permission.CONTACT_SUPERVISE).map { it.id }
            for (c in overdue) escalate(tenantId, c, escalations[c.channelId]?.takeIf { it in names && it != c.queueId }, names, supervisors)
        }
        for (c in conversations.lockIdle(tenantId, now, BATCH)) closer.close(tenantId, c.copy(endReason = "La persona dejó de responder"), null, SYSTEM, UUID.randomUUID().toString())
        return conversations.purgeUnsent(tenantId, now - UNSENT)
    }

    /** Quien ya la atiende la conserva; si seguía en la cola, pasa a la de escalamiento. En los dos casos se avisa a supervisión. */
    private suspend fun escalate(tenantId: UUID, c: Conversation, to: UUID?, names: Map<UUID, String>, supervisors: List<UUID>) {
        val now = clock.instant()
        val moved = if (c.status == ConversationStatus.QUEUED && to != null) c.queued(to) else c
        conversations.update(tenantId, moved.copy(escalatedAt = now, priority = 10))
        event(tenantId, c, ConversationEventKind.ESCALATED, "Se venció el plazo de respuesta" + if (moved.queueId != c.queueId) ". Pasó a «${names[to]}»" else "")
        val view = conversations.find(tenantId, c.id)!!
        val watching = supervisors.filter { institutions.sees(tenantId, it, c.institutionId) }
        conversations.notify(tenantId, (watching + listOfNotNull(c.agentId)).toSet(), c.id, NoticeKind.ESCALATED, "${view.customerName ?: view.contactName ?: view.address} espera respuesta en ${view.channelName} y el plazo se venció", now)
    }

    private suspend fun event(tenantId: UUID, c: Conversation, kind: ConversationEventKind, detail: String) = conversations.append(tenantId, c.id, ConversationEvent(kind, detail, SYSTEM, clock.instant()))

    private companion object {
        const val BATCH = 100
        val ABSENCE: Duration = Duration.ofMinutes(5)
        val UNSENT: Duration = Duration.ofDays(1)
    }
}

/** Cierra y lo cuenta en el historial del cliente. Lo usan las personas y el repaso automático. */
class ConversationCloser(private val conversations: ConversationRepository, private val events: EventPublisher, private val clock: Clock) {
    suspend fun close(tenantId: UUID, conversation: Conversation, disposition: String?, by: String, correlationId: String) {
        val now = clock.instant()
        conversations.update(tenantId, conversation.copy(status = ConversationStatus.CLOSED, closedAt = now, awaitingSince = null, dueAt = null))
        conversations.append(tenantId, conversation.id, ConversationEvent(ConversationEventKind.CLOSED, disposition ?: conversation.endReason, by, now))
        val customerId = conversation.customerId ?: return
        val channel = conversations.find(tenantId, conversation.id)!!.channelName
        events.publish(DomainEvent(tenantId, "ConversationClosed", conversation.id, by, correlationId, mapOf("customerId" to customerId, "detail" to listOfNotNull(channel, disposition ?: conversation.endReason).joinToString(". "))))
    }
}
