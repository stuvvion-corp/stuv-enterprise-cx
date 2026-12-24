package org.stuvvion.cx.omnichannel.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.ChannelPlan
import org.stuvvion.cx.omnichannel.domain.ConfigKind
import org.stuvvion.cx.omnichannel.domain.ConfigVersion
import org.stuvvion.cx.omnichannel.domain.Configured
import org.stuvvion.cx.omnichannel.domain.TemplatePlan
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** Deja el rastro de lo que se configura y se atiende. Nunca el contenido de los mensajes. */
class ChannelJournal(private val audit: AuditTrail) {
    suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))
}

/** [hasSecret] = tiene clave guardada, que no se devuelve nunca. [simulated] = nada de lo que se envía sale de CX. [available] = el servidor tiene su adaptador. */
data class ChannelView(val channel: Channel, val hasSecret: Boolean, val simulated: Boolean, val available: Boolean, val webhook: Boolean)
data class ProviderView(val provider: String, val version: Int, val label: String, val kinds: Set<ChannelKind>, val fields: List<SettingField>, val simulated: Boolean, val webhook: Boolean)
data class QueueOption(val id: UUID, val name: String, val active: Boolean)

/** Canales y plantillas. Nada se borra: se desactiva. */
class ChannelConfigService(
    private val channels: ChannelRepository, private val adapters: ChannelAdapters, private val desk: ContactDesk, private val institutions: Institutions, private val box: SecretBox, private val gate: AccessGate,
    private val journal: ChannelJournal, private val clock: Clock,
) {
    suspend fun providers(caller: Caller): List<ProviderView> = gate.allowAny(caller, READERS) { adapters.all.map { ProviderView(it.provider, it.version, it.label, it.kinds, it.fields, it.simulated, it.webhook) } }

    /** Para configurar un canal hay que poder elegir colas, aunque no se supervise el Contact Center. */
    suspend fun queues(caller: Caller): List<QueueOption> = gate.allowAny(caller, READERS) { desk.queues(caller.tenantId).map { QueueOption(it.id, it.name, it.active) } }

    // ---- canales ----
    suspend fun channels(caller: Caller): List<ChannelView> = gate.allowAny(caller, READERS) { actor ->
        val scope = institutions.scope(caller, actor)
        val secrets = channels.secrets(caller.tenantId).keys
        channels.channels(caller.tenantId).filter { scope.sees(it.institutionId) }.map { view(it, it.id in secrets) }
    }

    suspend fun createChannel(caller: Caller, institutionId: UUID?, kind: ChannelKind, plan: ChannelPlan, secret: String?): ChannelView = gate.allow(caller, Permission.CHANNELS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        channels.lock(caller.tenantId)
        val channel = Channel(UUID.randomUUID(), institutionId, kind, checked(caller, kind, plan), 1)
        channels.insert(caller.tenantId, channel)
        saved(caller, actor, ConfigKind.CHANNEL, channel.id, channel.plan.name, channel.plan, 1)
        keep(caller, actor, channel, secret)
        view(channel, !secret.isNullOrEmpty())
    }

    /** [secret] null = deja la clave como está; vacía = la quita. */
    suspend fun updateChannel(caller: Caller, id: UUID, plan: ChannelPlan, version: Long, secret: String?): ChannelView = gate.allow(caller, Permission.CHANNELS_MANAGE) { actor ->
        channels.lock(caller.tenantId)
        val before = visible(caller, actor, id)
        val after = before.copy(plan = checked(caller, before.kind, plan), version = version)
        if (!channels.update(caller.tenantId, after)) throw staleVersion()
        saved(caller, actor, ConfigKind.CHANNEL, id, after.plan.name, after.plan, version + 1)
        keep(caller, actor, after, secret)
        view(after.copy(version = version + 1), id in channels.secrets(caller.tenantId))
    }

    private suspend fun checked(caller: Caller, kind: ChannelKind, plan: ChannelPlan): ChannelPlan {
        val checked = plan.checked(kind)
        if (checked.active) adapters.require(kind, checked.provider, checked.providerVersion).check(checked.settings)
        val queues = desk.queues(caller.tenantId).associateBy { it.id }
        val used = setOfNotNull(checked.queueId, checked.escalationQueueId) + checked.rules.map { it.queueId }
        if (!queues.keys.containsAll(used)) throw InvalidInputException("Alguna de las colas no existe.")
        if (checked.active && used.any { !queues.getValue(it).active }) throw InvalidInputException("Alguna de las colas está desactivada.")
        if (!desk.dispositionRoots(caller.tenantId).containsAll(checked.dispositionIds)) throw InvalidInputException("Elige tipificaciones principales que existan.")
        return checked
    }

    private suspend fun keep(caller: Caller, actor: Actor, channel: Channel, secret: String?) {
        if (secret == null) return
        if (secret.length > 1000 || secret.any { it.isISOControl() }) throw InvalidInputException("La clave admite hasta 1000 caracteres.")
        if (secret.isNotEmpty() && secret.length < 16) throw InvalidInputException("La clave necesita al menos 16 caracteres.")
        if (secret.isNotEmpty() && !box.ready) throw ConflictException("El servidor no puede guardar claves de canales. Falta configurar su clave de cifrado.")
        channels.saveSecret(caller.tenantId, channel.id, secret.takeIf { it.isNotEmpty() }?.let { box.seal(it, channel.id) })
        journal.record(caller, actor, "channel.secret_changed", "channel", channel.id, after = mapOf("hasSecret" to secret.isNotEmpty()))
    }

    // ---- plantillas ----
    suspend fun templates(caller: Caller): List<Configured<TemplatePlan>> = gate.allowAny(caller, READERS) { channels.templates(caller.tenantId) }

    /** [id] null = crear. */
    suspend fun saveTemplate(caller: Caller, id: UUID?, plan: TemplatePlan, version: Long): Configured<TemplatePlan> = gate.allow(caller, Permission.CHANNELS_MANAGE) { actor ->
        channels.lock(caller.tenantId)
        val checked = plan.checked()
        if (id != null && channels.templates(caller.tenantId).none { it.id == id }) throw NotFoundException("No existe esa plantilla.")
        val template = Configured(id ?: UUID.randomUUID(), checked, if (id == null) 1 else version + 1)
        if (id == null) channels.insertTemplate(caller.tenantId, template) else if (!channels.updateTemplate(caller.tenantId, template.copy(version = version))) throw staleVersion()
        saved(caller, actor, ConfigKind.TEMPLATE, template.id, checked.name, checked, template.version)
        template
    }

    suspend fun versions(caller: Caller, kind: ConfigKind, id: UUID): List<ConfigVersion> = gate.allowAny(caller, READERS) { actor ->
        if (kind == ConfigKind.CHANNEL) visible(caller, actor, id)
        channels.versions(caller.tenantId, kind, id).ifEmpty { throw NotFoundException("No existe esa configuración.") }
    }

    // ---- interno ----
    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Channel =
        channels.channel(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese canal.")

    private fun view(channel: Channel, hasSecret: Boolean): ChannelView {
        val adapter = adapters.find(channel.plan.provider, channel.plan.providerVersion)
        return ChannelView(channel, hasSecret, adapter?.simulated ?: false, adapter != null, adapter?.webhook ?: false)
    }

    private suspend fun saved(caller: Caller, actor: Actor, kind: ConfigKind, id: UUID, name: String, plan: Any, version: Long) {
        channels.appendVersion(caller.tenantId, kind, id, version, plan, actor.email, clock.instant())
        val type = if (kind == ConfigKind.CHANNEL) "channel" else "message_template"
        journal.record(caller, actor, "$type.${if (version == 1L) "created" else "updated"}", type, id, if (version == 1L) null else mapOf("version" to version - 1), mapOf("name" to name, "version" to version))
    }

    private companion object { val READERS = setOf(Permission.CHANNELS_MANAGE, Permission.CONTACT_SUPERVISE) }
}
