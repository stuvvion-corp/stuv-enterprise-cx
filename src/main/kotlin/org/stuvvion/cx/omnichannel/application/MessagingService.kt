package org.stuvvion.cx.omnichannel.application

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.stuvvion.cx.omnichannel.api.Messaging
import org.stuvvion.cx.omnichannel.api.Outbound
import org.stuvvion.cx.omnichannel.api.SendChannel
import org.stuvvion.cx.omnichannel.api.SendResult
import org.stuvvion.cx.omnichannel.api.SendTemplate
import org.stuvvion.cx.omnichannel.api.SentStatus
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.CxException

class MessagingService(
    private val channels: ChannelRepository, private val conversations: ConversationRepository, private val adapters: ChannelAdapters, private val box: SecretBox, private val tx: TenantTransaction,
) : Messaging {
    override suspend fun channels(tenantId: UUID): List<SendChannel> = channels.channels(tenantId).mapNotNull { c -> c.kind.consent?.let { SendChannel(c.id, it, c.plan.name, c.institutionId, c.plan.active, c.kind.maxText) } }

    override suspend fun templates(tenantId: UUID): List<SendTemplate> = channels.templates(tenantId).map { t ->
        val p = t.plan
        SendTemplate(t.id, p.name, p.kinds.mapNotNull { it.consent }.toSet(), p.subject, p.variables, p.active && (ChannelKind.WHATSAPP !in p.kinds || (p.approved && p.externalName != null)), p::render)
    }

    override suspend fun optedOut(tenantId: UUID, channelId: UUID, address: String): Boolean = conversations.optedOut(tenantId, channelId, address)

    override suspend fun send(tenantId: UUID, message: Outbound): SendResult {
        val (outgoing, adapter) = tx.inTenant(tenantId) {
            val channel = channels.channel(tenantId, message.channelId)
            val adapter = channel?.takeIf { it.plan.active }?.let { adapters.find(it.plan.provider, it.plan.providerVersion) } as? MessagingAdapter ?: return@inTenant null
            val template = message.templateId?.let { id -> channels.templates(tenantId).find { it.id == id }?.plan }?.let { p -> p.externalName?.let { name -> OutgoingTemplate(name, p.language, p.variables.map { message.templateValues[it].orEmpty() }) } }
            val keys = channels.secrets(tenantId)[channel.id]?.takeIf { box.ready }?.let { ChannelKeys.unpack(box.open(it, channel.id)) } ?: ChannelKeys.NONE
            Outgoing(ChannelSite(tenantId, channel.institutionId), message.reference, channel.kind, channel.id, channel.plan.settings, keys, message.to, message.subject, message.text, template, html = message.html, unsubscribe = message.unsubscribe) to adapter
        } ?: return SendResult.Refused("El canal está desactivado o su proveedor no está disponible", false)
        return try {
            when (val result = withTimeoutOrNull(TIMEOUT) { adapter.send(outgoing) }) {
                null -> SendResult.Refused("El proveedor no respondió a tiempo", true)
                is Delivery.Accepted -> SendResult.Sent(result.externalId, SentStatus.valueOf(result.status.name))
                is Delivery.Rejected -> SendResult.Refused(result.reason, result.retry)
            }
        } catch (e: CancellationException) { throw e } catch (e: CxException) { SendResult.Refused(e.message!!, false) } catch (e: Exception) { SendResult.Refused("Falló la conexión con el proveedor (${e.javaClass.simpleName})", true) }
    }

    private companion object { const val TIMEOUT = 60_000L }
}
