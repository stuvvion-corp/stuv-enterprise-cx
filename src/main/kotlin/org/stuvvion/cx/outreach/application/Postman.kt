package org.stuvvion.cx.outreach.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.omnichannel.api.Messaging
import org.stuvvion.cx.omnichannel.api.Outbound
import org.stuvvion.cx.omnichannel.api.SendResult
import org.stuvvion.cx.outreach.domain.Broadcast
import org.stuvvion.cx.outreach.domain.BroadcastStatus
import org.stuvvion.cx.outreach.domain.MessageState
import org.stuvvion.cx.outreach.domain.OutreachItem
import org.stuvvion.cx.outreach.domain.fill
import org.stuvvion.cx.outreach.domain.letter
import org.stuvvion.cx.outreach.domain.plainLetter
import org.stuvvion.cx.shared.application.TenantTransaction

/**
 * Prepara las listas y envía lo pendiente, respetando el ritmo y el horario de cada envío. La llamada al proveedor va fuera de toda transacción:
 * si el servidor cae en medio, la reserva vence y se envía otra vez con la misma referencia.
 */
class Postman(
    private val broadcasts: BroadcastRepository, private val items: OutreachRepository, private val outreach: OutreachService, private val messaging: Messaging, private val customers: Customers, private val region: RegionalPolicy, private val links: PublicLinks,
    private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun round() {
        for (tenant in items.tenantsWithWork()) {
            val open = HashMap<UUID, Int>()
            for (b in tx.inTenant(tenant) { broadcasts.working(tenant, clock.instant()) }) prepared(tenant, b.id)?.let { open[b.id] = it }
            // Con tope, para que un espacio con mucho trabajo no deje esperando a los demás.
            val left = AtomicInteger(BATCH)
            val turn = Mutex()
            coroutineScope { repeat(PARALLEL) { launch { while (left.getAndDecrement() > 0 && deliverNext(tenant, turn, open)) Unit } } }
        }
    }

    /** Avanza un envío y devuelve cuántos mensajes suyos pueden salir ahora; null si ninguno. */
    private suspend fun prepared(tenantId: UUID, id: UUID): Int? = tx.inTenant(tenantId) {
        val now = clock.instant()
        var b = broadcasts.lock(tenantId, id) ?: return@inTenant null
        if (b.status == BroadcastStatus.SCHEDULED && b.scheduledAt!! <= now) b = b.copy(status = BroadcastStatus.PREPARING, startedAt = now)
        if (b.status == BroadcastStatus.PREPARING) b = listed(tenantId, b, now)
        if (b.status == BroadcastStatus.SENDING && broadcasts.view(tenantId, id)!!.progress.pending == 0L) b = b.copy(status = BroadcastStatus.DONE, finishedAt = now)
        broadcasts.advance(tenantId, b)
        if (b.status != BroadcastStatus.SENDING || b.plan.window?.openAt(now, ZoneId.of(region.timezone())) == false) return@inTenant null
        (b.plan.perMinute - broadcasts.sentSince(tenantId, id, now - Duration.ofMinutes(1))).takeIf { it > 0 }
    }

    private suspend fun listed(tenantId: UUID, b: Broadcast, now: Instant): Broadcast {
        val channel = messaging.channels(tenantId).find { it.id == b.plan.channelId && it.active } ?: return b.copy(status = BroadcastStatus.PAUSED)
        val page = customers.segmentWritable(tenantId, b.plan.segmentId, b.institutionId, channel.kind, b.plan.purpose, b.cursor, PAGE) ?: return b.copy(status = BroadcastStatus.PAUSED) // borraron el segmento
        var excluded = b.excluded
        for (w in page) {
            val address = w.addresses.firstOrNull()
            if (address == null || outreach.refusal(tenantId, channel, address, b.plan.purpose, w.consent, true) != null) { excluded++; continue }
            items.insert(tenantId, OutreachItem(UUID.randomUUID(), b.id, b.institutionId, channel.id, w.customer.id, address, w.customer.name, b.plan.purpose, b.plan.name, null, null, null, null, null, null, MessageState.PENDING, null, 0, now, null, now))
        }
        return b.copy(cursor = page.lastOrNull()?.customer?.id ?: b.cursor, excluded = excluded, status = if (page.size < PAGE) BroadcastStatus.SENDING else b.status)
    }

    private suspend fun deliverNext(tenantId: UUID, turn: Mutex, open: MutableMap<UUID, Int>): Boolean {
        // De uno en uno: así dos envíos a la vez no pasan del ritmo.
        val item = turn.withLock {
            tx.inTenant(tenantId) { items.claim(tenantId, open.filterValues { it > 0 }.keys, clock.instant(), clock.instant() + LEASE) }?.also { m -> m.broadcastId?.let { open[it] = open.getValue(it) - 1 } }
        } ?: return false
        val (outbound, refusal) = tx.inTenant(tenantId) { compose(tenantId, item) }
        val result = outbound?.let { messaging.send(tenantId, it) }
        tx.inTenant(tenantId) {
            val now = clock.instant()
            val current = items.lock(tenantId, item.id)!!
            when (result) {
                null -> items.save(tenantId, current.copy(status = MessageState.SKIPPED, reason = refusal, nextAttemptAt = null))
                is SendResult.Sent -> {
                    // El proveedor pudo avisar de la entrega antes de que terminara el envío.
                    val state = MessageState.valueOf(result.status.name)
                    items.save(tenantId, current.copy(status = if (current.status.advancesTo(state)) state else current.status, externalId = result.externalId, sentAt = now, nextAttemptAt = null, reason = null))
                }
                is SendResult.Refused -> if (current.status == MessageState.SENDING) {
                    val again = result.retry && current.attempts < MAX_ATTEMPTS
                    items.save(tenantId, current.copy(status = if (again) MessageState.PENDING else MessageState.FAILED, reason = result.reason.take(300), nextAttemptAt = if (again) now + Duration.ofSeconds(15L shl current.attempts) else null))
                }
            }
        }
        return true
    }

    /** El mensaje, o por qué ya no se le puede escribir: pudo darse de baja mientras esperaba. */
    private suspend fun compose(tenantId: UUID, item: OutreachItem): Pair<Outbound?, String?> {
        val channel = messaging.channels(tenantId).find { it.id == item.channelId && it.active } ?: return null to "El canal está desactivado"
        val target = item.customerId?.let { customers.writable(tenantId, it, channel.kind, item.purpose) ?: return null to "El cliente ya no existe" }
        if (target != null && item.address !in target.addresses) return null to "Esa dirección ya no es del cliente"
        outreach.refusal(tenantId, channel, item.address, item.purpose, target?.consent, target != null)?.let { return null to it }
        val company = items.company(tenantId, item.institutionId)
        val unsubscribe = links.unsubscribe(item.id).takeIf { item.purpose != Purpose.SERVICE && channel.kind == ContactChannel.EMAIL }
        val plan = item.broadcastId?.let { broadcasts.find(tenantId, it)!!.plan }
        if (plan == null) {
            val html = item.html ?: if (channel.kind == ContactChannel.EMAIL) plainLetter(item.subject.orEmpty(), item.body.orEmpty(), company, unsubscribe).html else null
            return Outbound(item.id, channel.id, item.address, item.subject, item.body.orEmpty(), html, item.templateId, item.templateValues.orEmpty(), unsubscribe) to null
        }
        val values = OutreachService.standard(item.name, company)
        val content = plan.content
        return when (channel.kind) {
            ContactChannel.EMAIL -> letter(content, values, company, unsubscribe) { n, url -> if (links.ready) links.click(item.id, n) else url }.let { Outbound(item.id, channel.id, item.address, it.subject, it.text, it.html, null, emptyMap(), unsubscribe) } to null
            ContactChannel.WHATSAPP -> {
                val template = messaging.templates(tenantId).find { it.id == content.templateId && it.ready } ?: return null to "La plantilla ya no está disponible"
                val filled = template.variables.associateWith { v -> (content.templateValues[v]?.let { fill(it, values) } ?: values[v]).orEmpty().ifBlank { "—" } }
                Outbound(item.id, channel.id, item.address, null, template.render(filled), null, template.id, filled, null) to null
            }
            else -> Outbound(item.id, channel.id, item.address, null, fill(content.text.orEmpty(), values), null, null, emptyMap(), null) to null
        }
    }

    private companion object {
        const val BATCH = 400
        const val PARALLEL = 4
        const val PAGE = 500
        const val MAX_ATTEMPTS = 5
        val LEASE: Duration = Duration.ofMinutes(3)
    }
}
