package org.stuvvion.cx.outreach.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.omnichannel.api.Messaging
import org.stuvvion.cx.omnichannel.api.SendChannel
import org.stuvvion.cx.omnichannel.api.SentListener
import org.stuvvion.cx.omnichannel.api.SentStatus
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.outreach.api.Outreach
import org.stuvvion.cx.outreach.api.OutreachMessage
import org.stuvvion.cx.outreach.api.OutreachResult
import org.stuvvion.cx.outreach.api.Recipient
import org.stuvvion.cx.outreach.api.STANDARD_FIELDS
import org.stuvvion.cx.outreach.domain.MessageState
import org.stuvvion.cx.outreach.domain.Notice
import org.stuvvion.cx.outreach.domain.NoticeEvent
import org.stuvvion.cx.outreach.domain.OutreachItem
import org.stuvvion.cx.outreach.domain.fill
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.staleVersion

/** Direcciones públicas de los mensajes. Sin [base], el correo de publicidad no puede llevar baja y no sale. */
class PublicLinks(base: String) {
    private val base = base.trimEnd('/')
    val ready get() = base.isNotEmpty()
    fun unsubscribe(item: UUID): String? = if (ready) "$base/m/$item" else null
    fun click(item: UUID, number: Int) = "$base/m/$item/$number"
}

/** Comprueba permisos y deja en cola un mensaje a una persona. */
class OutreachService(
    private val items: OutreachRepository, private val messaging: Messaging, private val customers: Customers, private val institutions: Institutions, private val gate: AccessGate, private val audit: AuditTrail, private val links: PublicLinks, private val clock: Clock,
) : Outreach, EventConsumer, SentListener {
    // ---- para otros contextos ----
    override suspend fun check(tenantId: UUID, institutionId: UUID?, channelId: UUID, templateId: UUID, known: Set<String>) {
        val channel = messaging.channels(tenantId).find { it.id == channelId && it.active && it.institutionId == institutionId } ?: throw InvalidInputException("Elige un canal activo de la misma institución.")
        val template = messaging.templates(tenantId).find { it.id == templateId && channel.kind in it.kinds } ?: throw InvalidInputException("Elige una plantilla de ese canal.")
        if (!template.ready) throw InvalidInputException("La plantilla «${template.name}» está desactivada o WhatsApp aún no la aprobó.")
        template.variables.find { it !in known + STANDARD_FIELDS }?.let { throw InvalidInputException("La plantilla pide {{$it}}, que aquí no se conoce. Disponibles: ${(STANDARD_FIELDS + known).joinToString { f -> "{{$f}}" }}.") }
    }

    override suspend fun channelOf(tenantId: UUID, channelId: UUID): ContactChannel? = messaging.channels(tenantId).find { it.id == channelId && it.active }?.kind

    override suspend fun send(tenantId: UUID, message: OutreachMessage): OutreachResult {
        val channel = messaging.channels(tenantId).find { it.id == message.channelId && it.active } ?: return OutreachResult.Skipped("El canal está desactivado")
        val template = messaging.templates(tenantId).find { it.id == message.templateId && it.ready && channel.kind in it.kinds } ?: return OutreachResult.Skipped("La plantilla no está disponible")
        val target = message.recipient.customerId?.let { customers.writable(tenantId, it, channel.kind, message.purpose) ?: return OutreachResult.Skipped("El cliente ya no existe") }
        if (target != null && target.customer.institutionId != channel.institutionId) return OutreachResult.Skipped("El canal no es de la institución del cliente")
        val address = if (target != null) target.addresses.firstOrNull() else message.recipient.address
        if (address == null) return OutreachResult.Skipped(if (channel.kind == ContactChannel.EMAIL) "No tiene correo" else "No tiene teléfono")
        refusal(tenantId, channel, address, message.purpose, target?.consent, target != null)?.let { return OutreachResult.Skipped(it) }
        val name = target?.customer?.name ?: message.recipient.name
        val values = (standard(name, items.company(tenantId, channel.institutionId)) + message.values.mapValues { it.value.replace(Regex("\\s+"), " ").trim().take(300) }).filterKeys { it in template.variables }.mapValues { it.value.ifBlank { "—" } }
        val text = try { template.render(values) } catch (e: InvalidInputException) { return OutreachResult.Skipped(e.message!!) }
        val now = clock.instant()
        val item = OutreachItem(
            UUID.randomUUID(), null, channel.institutionId, channel.id, target?.customer?.id, address, name, message.purpose, message.source.take(150), message.key, (template.subject ?: template.name).takeIf { channel.kind == ContactChannel.EMAIL }?.let { fill(it, values) },
            text, null, template.id, values, MessageState.PENDING, null, 0, now, null, now,
        )
        return if (items.insert(tenantId, item)) OutreachResult.Queued(item.id) else OutreachResult.Skipped("Ya se había enviado")
    }

    /** Por qué no se le puede escribir ahora, o null. [known] = es un cliente, y su permiso es [consent]. */
    internal suspend fun refusal(tenantId: UUID, channel: SendChannel, address: String, purpose: Purpose, consent: Boolean?, known: Boolean): String? = when {
        known && (if (purpose == Purpose.SERVICE) consent == false else consent != true) -> "No autorizó mensajes por este canal"
        purpose != Purpose.SERVICE && channel.kind == ContactChannel.EMAIL && !links.ready -> "El servidor no tiene configurada su dirección pública, necesaria para la baja"
        else -> when (items.blocked(tenantId, channel.kind, address)) {
            BlockReason.BOUNCE -> "Los correos a esa dirección se devuelven"
            BlockReason.OPTOUT -> "Pidió no recibir más".takeIf { purpose != Purpose.SERVICE }
            null -> "Pidió no recibir más".takeIf { purpose != Purpose.SERVICE && messaging.optedOut(tenantId, channel.id, address) }
        }
    }

    // ---- avisos automáticos ----
    override val name = "outreach.notices"
    override val types = NoticeEvent.entries.map { it.event }.toSet()

    override suspend fun handle(event: DomainEvent) {
        val kind = NoticeEvent.entries.first { it.event == event.type }
        val customerId = (event.payload["customerId"] as? String)?.let(UUID::fromString) ?: return
        val institutionId = (event.payload["institutionId"] as? String)?.let(UUID::fromString)
        // La primera carga de una operación no es un cambio: avisar entonces sería escribir a todo el histórico.
        if (kind == NoticeEvent.OPERATION_STATUS && event.payload["previous"] == null) return
        for (notice in items.activeNotices(event.tenantId, kind, institutionId)) {
            if (notice.status != null && !notice.status.equals(event.payload["status"] as? String, ignoreCase = true)) continue
            send(event.tenantId, OutreachMessage(institutionId, notice.channelId, notice.templateId, Purpose.SERVICE, Recipient(customerId), kind.values(event.payload), "Aviso: ${kind.label}", "notice:${notice.id}:${event.id}"))
        }
    }

    suspend fun notices(caller: Caller): List<NoticeView> = gate.allowAny(caller, READERS) { actor -> items.notices(caller.tenantId, institutions.scope(caller, actor)) }

    suspend fun createNotice(caller: Caller, notice: Notice): Notice = gate.allow(caller, Permission.CHANNELS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, notice.institutionId)
        val checked = checked(caller, notice).copy(id = UUID.randomUUID(), version = 1)
        items.insert(caller.tenantId, checked)
        checked.also { record(caller, actor, "customer_notice.created", it) }
    }

    suspend fun updateNotice(caller: Caller, id: UUID, notice: Notice): Notice = gate.allow(caller, Permission.CHANNELS_MANAGE) { actor ->
        val before = items.notice(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese aviso.")
        val after = notice.copy(id = id, institutionId = before.institutionId).let { if (it.active) checked(caller, it) else it }
        if (!items.update(caller.tenantId, after)) throw staleVersion()
        after.copy(version = after.version + 1).also { record(caller, actor, "customer_notice.updated", it) }
    }

    private suspend fun checked(caller: Caller, notice: Notice): Notice {
        check(caller.tenantId, notice.institutionId, notice.channelId, notice.templateId, notice.event.fields)
        if (notice.status != null && notice.event != NoticeEvent.OPERATION_STATUS) throw InvalidInputException("El estado solo se elige en el aviso de cambio de estado de una operación.")
        return notice.copy(status = optionalText(notice.status, "Estado", 120))
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, n: Notice) = audit.record(
        AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "customer_notice", n.id.toString(), after = mapOf("event" to n.event.name, "status" to n.status, "channelId" to n.channelId, "templateId" to n.templateId, "active" to n.active)),
    )

    // ---- lo enviado ----
    suspend fun page(caller: Caller, broadcastId: UUID?, customerId: UUID?, status: MessageState?, after: UUID?, limit: Int): List<ItemView> = gate.allowAny(caller, setOf(Permission.CUSTOMERS_READ, Permission.GROWTH_READ)) { actor ->
        if (broadcastId == null && customerId == null && Permission.GROWTH_READ !in actor.permissions) throw ForbiddenOperationException("Elige un cliente.")
        items.page(caller.tenantId, institutions.scope(caller, actor), broadcastId, customerId?.let { customers.family(caller.tenantId, it) }, status, after, limit.coerceIn(1, 200))
    }

    /** Un correo devuelto no se vuelve a intentar con esa dirección. */
    override suspend fun changed(tenantId: UUID, channelId: UUID, reference: String, status: SentStatus, error: String?) {
        val item = items.lockSent(tenantId, channelId, reference) ?: return
        val next = MessageState.valueOf(status.name)
        if (!item.status.advancesTo(next)) return
        items.save(tenantId, item.copy(status = next, reason = error?.take(300), nextAttemptAt = null))
        if (next == MessageState.FAILED && messaging.channels(tenantId).find { it.id == channelId }?.kind == ContactChannel.EMAIL) items.block(tenantId, ContactChannel.EMAIL, item.address, BlockReason.BOUNCE, clock.instant())
    }

    companion object {
        private val READERS = setOf(Permission.CHANNELS_MANAGE, Permission.GROWTH_READ, Permission.BACKOFFICE_READ)
        internal fun standard(name: String?, company: String) = mapOf("nombre" to name.orEmpty(), "primer_nombre" to name.orEmpty().trim().substringBefore(' '), "empresa" to company)
    }
}

/** Lo que hace quien recibe el mensaje, sin sesión. El identificador del mensaje es la llave: nadie más lo conoce. */
class RecipientService(private val items: OutreachRepository, private val broadcasts: BroadcastRepository, private val messaging: Messaging, private val customers: Customers, private val tx: TenantTransaction, private val clock: Clock) {
    /** A quién dejaría de escribirle; null si el enlace no vale. */
    suspend fun company(id: UUID): String? = on(id) { tenant, item -> items.company(tenant, item.institutionId) }

    suspend fun unsubscribe(id: UUID): String? = on(id) { tenant, item ->
        val now = clock.instant()
        if (item.unsubscribedAt == null) {
            items.save(tenant, item.copy(unsubscribedAt = now))
            val channel = messaging.channels(tenant).find { it.id == item.channelId }
            if (channel != null) {
                items.block(tenant, channel.kind, item.address, BlockReason.OPTOUT, now)
                item.customerId?.let { customers.find(tenant, it) }?.let { customers.optOut(tenant, it.id, channel.kind, setOf(Purpose.MARKETING, Purpose.SALES), "Se dio de baja desde un mensaje: ${item.source}", "la propia persona") }
            }
        }
        items.company(tenant, item.institutionId)
    }

    /** A dónde lleva el enlace [number] del mensaje. */
    suspend fun open(id: UUID, number: Int): String? = on(id) { tenant, item ->
        item.broadcastId?.let { broadcasts.find(tenant, it) }?.plan?.content?.links?.getOrNull(number)?.also { items.clicked(tenant, item, number, clock.instant()) }
    }

    private suspend fun <T> on(id: UUID, action: suspend (UUID, OutreachItem) -> T?): T? {
        val tenant = items.tenantOf(id) ?: return null
        return tx.inTenant(tenant) { items.lock(tenant, id)?.let { action(tenant, it) } }
    }
}
