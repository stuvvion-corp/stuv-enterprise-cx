package org.stuvvion.cx.outreach.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.customer.api.Audience
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.omnichannel.api.Messaging
import org.stuvvion.cx.omnichannel.api.SendChannel
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.outreach.domain.Broadcast
import org.stuvvion.cx.outreach.domain.BroadcastPlan
import org.stuvvion.cx.outreach.domain.BroadcastStatus
import org.stuvvion.cx.outreach.domain.Content
import org.stuvvion.cx.outreach.domain.MessageState
import org.stuvvion.cx.outreach.domain.OutreachItem
import org.stuvvion.cx.outreach.domain.fill
import org.stuvvion.cx.outreach.domain.letter
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.staleVersion

data class Preview(val subject: String?, val html: String?, val text: String)

/** Envíos masivos vistos desde el panel. Se escribe en borrador; al lanzarlo se prepara la lista con los permisos de ese momento, y se comprueban otra vez justo antes de cada mensaje. */
class BroadcastService(
    private val broadcasts: BroadcastRepository, private val items: OutreachRepository, private val outreach: OutreachService, private val messaging: Messaging, private val customers: Customers, private val institutions: Institutions, private val approvals: ApprovalPolicy,
    private val links: PublicLinks, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<BroadcastView> = gate.allow(caller, Permission.GROWTH_READ) { actor -> broadcasts.all(caller.tenantId, institutions.scope(caller, actor)) }
    suspend fun detail(caller: Caller, id: UUID): BroadcastView = gate.allow(caller, Permission.GROWTH_READ) { actor -> visible(caller, actor, id) }
    suspend fun clicks(caller: Caller, id: UUID): List<LinkClicks> = gate.allow(caller, Permission.GROWTH_READ) { actor -> visible(caller, actor, id); broadcasts.clicks(caller.tenantId, id) }

    /** Los canales y plantillas con que se puede escribir. */
    suspend fun channels(caller: Caller): List<SendChannel> = gate.allow(caller, Permission.GROWTH_READ) { actor -> institutions.scope(caller, actor).let { s -> messaging.channels(caller.tenantId).filter { s.sees(it.institutionId) } } }
    suspend fun templates(caller: Caller): List<TemplateOption> = gate.allowAny(caller, setOf(Permission.GROWTH_READ, Permission.CHANNELS_MANAGE, Permission.WORKFLOWS_READ)) { messaging.templates(caller.tenantId).map { TemplateOption(it.id, it.name, it.kinds, it.variables, it.ready) } }

    suspend fun create(caller: Caller, plan: BroadcastPlan): BroadcastView = gate.allow(caller, Permission.BROADCASTS_MANAGE) { actor ->
        val channel = channel(caller, actor, plan.channelId)
        val broadcast = Broadcast(UUID.randomUUID(), channel.institutionId, checked(caller, actor, channel, plan), BroadcastStatus.DRAFT, null, null, 0, actor.memberId, actor.email, null, clock.instant(), null, null, 1)
        broadcasts.insert(caller.tenantId, broadcast)
        record(caller, actor, "broadcast.created", broadcast)
        visible(caller, actor, broadcast.id)
    }

    suspend fun save(caller: Caller, id: UUID, plan: BroadcastPlan, version: Long): BroadcastView = changing(caller, id, version, Permission.BROADCASTS_MANAGE, "broadcast.updated") { actor, b ->
        if (b.status != BroadcastStatus.DRAFT) throw ConflictException("Solo se edita un borrador. Si está programado, devuélvelo a borrador.")
        val channel = channel(caller, actor, plan.channelId)
        b.copy(institutionId = channel.institutionId, plan = checked(caller, actor, channel, plan), editedBy = actor.memberId, editedEmail = actor.email)
    }

    /** [at] null = ahora. */
    suspend fun launch(caller: Caller, id: UUID, at: Instant?, version: Long): BroadcastView = changing(caller, id, version, Permission.BROADCASTS_SEND, "broadcast.launched") { actor, b ->
        if (b.status != BroadcastStatus.DRAFT) throw ConflictException("Este envío ya se lanzó.")
        if (approvals.secondPersonRequired() && b.editedBy == actor.memberId) throw ForbiddenOperationException("Otra persona tiene que lanzar lo que escribiste.")
        val now = clock.instant()
        if (at != null && (at <= now || at > now + Duration.ofDays(366))) throw InvalidInputException("Programa el envío para una fecha futura, dentro de un año como mucho.")
        val channel = channel(caller, actor, b.plan.channelId)
        checked(caller, actor, channel, b.plan)
        if (channel.kind == ContactChannel.EMAIL && b.plan.purpose != Purpose.SERVICE && !links.ready) throw ConflictException("El servidor no tiene configurada su dirección pública (CX_PUBLIC_URL), necesaria para que la gente pueda darse de baja.")
        if (customers.audience(caller, actor, b.plan.segmentId, channel.institutionId, channel.kind, b.plan.purpose).writable == 0L) throw ConflictException("Nadie de ese segmento tiene dirección y permiso para este canal.")
        b.copy(status = if (at == null) BroadcastStatus.PREPARING else BroadcastStatus.SCHEDULED, scheduledAt = at, launchedBy = actor.email, startedAt = if (at == null) now else null)
    }

    suspend fun pause(caller: Caller, id: UUID, version: Long): BroadcastView = changing(caller, id, version, Permission.BROADCASTS_SEND, "broadcast.paused") { _, b ->
        when (b.status) { BroadcastStatus.PREPARING, BroadcastStatus.SENDING -> b.copy(status = BroadcastStatus.PAUSED); BroadcastStatus.SCHEDULED -> b.copy(status = BroadcastStatus.DRAFT, scheduledAt = null, launchedBy = null); else -> throw ConflictException("Este envío no está en marcha.") }
    }

    /** Sigue donde estaba: preparar de nuevo no repite a nadie. */
    suspend fun resume(caller: Caller, id: UUID, version: Long): BroadcastView = changing(caller, id, version, Permission.BROADCASTS_SEND, "broadcast.resumed") { _, b ->
        if (b.status != BroadcastStatus.PAUSED) throw ConflictException("Este envío no está en pausa.")
        b.copy(status = BroadcastStatus.PREPARING)
    }

    /** Lo ya enviado no se puede retirar. */
    suspend fun cancel(caller: Caller, id: UUID, version: Long): BroadcastView = changing(caller, id, version, Permission.BROADCASTS_SEND, "broadcast.cancelled") { _, b ->
        if (b.status.finished) throw ConflictException("Este envío ya terminó.")
        items.skipPending(caller.tenantId, id, "Se canceló el envío")
        b.copy(status = BroadcastStatus.CANCELLED, finishedAt = clock.instant())
    }

    suspend fun audience(caller: Caller, segmentId: UUID, channelId: UUID, purpose: Purpose): Audience = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        val channel = channel(caller, actor, channelId)
        customers.audience(caller, actor, segmentId, channel.institutionId, channel.kind, purpose)
    }

    /** Cómo lo verá alguien llamado «Ana Pérez». */
    suspend fun preview(caller: Caller, channelId: UUID, content: Content): Preview = gate.allow(caller, Permission.GROWTH_READ) { actor -> channel(caller, actor, channelId).let { render(caller.tenantId, it, content.checked(it.kind, it.maxText), "Ana Pérez") } }

    /** Uno de prueba a la dirección que se indique. No cuenta en los resultados. */
    suspend fun test(caller: Caller, id: UUID, to: String) = gate.allow(caller, Permission.BROADCASTS_MANAGE) { actor ->
        val plan = visible(caller, actor, id).broadcast.plan
        val channel = channel(caller, actor, plan.channelId)
        val address = if (channel.kind == ContactChannel.EMAIL) normalizedEmail(to) else normalizedPhone(to)
        val shown = render(caller.tenantId, channel, plan.content, actor.displayName)
        val now = clock.instant()
        val values = plan.content.templateId?.let { templateValues(caller.tenantId, channel, plan.content, actor.displayName) }
        items.insert(
            caller.tenantId,
            OutreachItem(UUID.randomUUID(), null, channel.institutionId, channel.id, null, address, actor.displayName, Purpose.SERVICE, "Prueba de «${plan.name}»", null, shown.subject?.let { "[Prueba] $it".take(150) }, shown.text, shown.html, plan.content.templateId, values, MessageState.PENDING, null, 0, now, null, now),
        )
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "broadcast.tested", "broadcast", id.toString()))
    }

    // ---- interno ----
    private suspend fun render(tenantId: UUID, channel: SendChannel, content: Content, name: String): Preview {
        val company = items.company(tenantId, channel.institutionId)
        return when (channel.kind) {
            ContactChannel.EMAIL -> letter(content, OutreachService.standard(name, company), company, "https://ejemplo.invalid/baja") { _, url -> url }.let { Preview(it.subject, it.html, it.text) }
            ContactChannel.WHATSAPP -> Preview(null, null, messaging.templates(tenantId).first { it.id == content.templateId }.render(templateValues(tenantId, channel, content, name)))
            else -> Preview(null, null, fill(content.text.orEmpty(), OutreachService.standard(name, company)))
        }
    }

    private suspend fun templateValues(tenantId: UUID, channel: SendChannel, content: Content, name: String): Map<String, String> {
        val standard = OutreachService.standard(name, items.company(tenantId, channel.institutionId))
        return messaging.templates(tenantId).first { it.id == content.templateId }.variables.associateWith { v -> content.templateValues[v]?.let { fill(it, standard) } ?: standard[v].orEmpty() }
    }

    private suspend fun checked(caller: Caller, actor: Actor, channel: SendChannel, plan: BroadcastPlan): BroadcastPlan {
        val valid = plan.checked(channel.kind, channel.maxText)
        customers.audience(caller, actor, valid.segmentId, channel.institutionId, channel.kind, valid.purpose) // falla si no ve el segmento
        valid.content.templateId?.let { outreach.check(caller.tenantId, channel.institutionId, channel.id, it, valid.content.templateValues.keys) }
        return valid
    }

    private suspend fun channel(caller: Caller, actor: Actor, id: UUID): SendChannel =
        messaging.channels(caller.tenantId).find { it.id == id && it.active && institutions.scope(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("Elige un canal activo de WhatsApp, SMS o correo.")

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): BroadcastView =
        broadcasts.view(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.broadcast.institutionId) } ?: throw NotFoundException("No existe ese envío.")

    private suspend fun changing(caller: Caller, id: UUID, version: Long, permission: Permission, action: String, change: suspend (Actor, Broadcast) -> Broadcast): BroadcastView = gate.allow(caller, permission) { actor ->
        visible(caller, actor, id)
        val after = change(actor, broadcasts.lock(caller.tenantId, id)!!).copy(version = version)
        if (!broadcasts.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, action, after)
        visible(caller, actor, id)
    }

    /** Con el contenido: hay que poder saber qué se envió y con qué permiso. */
    private suspend fun record(caller: Caller, actor: Actor, action: String, b: Broadcast) = audit.record(
        AuditEntry(
            caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "broadcast", b.id.toString(),
            after = mapOf("name" to b.plan.name, "status" to b.status.name, "channelId" to b.plan.channelId, "segmentId" to b.plan.segmentId, "purpose" to b.plan.purpose.name, "subject" to b.plan.content.subject, "scheduledAt" to b.scheduledAt?.toString()),
        ),
    )
}

data class TemplateOption(val id: UUID, val name: String, val kinds: Set<ContactChannel>, val variables: List<String>, val ready: Boolean)
