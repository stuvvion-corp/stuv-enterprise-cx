package org.stuvvion.cx.config

import java.time.Clock
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.stuvvion.cx.audit.application.AuditRecorder
import org.stuvvion.cx.configuration.adapter.R2dbcSettingRepository
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.omnichannel.api.Messaging
import org.stuvvion.cx.omnichannel.application.ChannelAdapters
import org.stuvvion.cx.omnichannel.application.ChannelRepository
import org.stuvvion.cx.omnichannel.application.ConversationRepository
import org.stuvvion.cx.omnichannel.application.MessagingService
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.outreach.application.BroadcastRepository
import org.stuvvion.cx.outreach.application.BroadcastService
import org.stuvvion.cx.outreach.application.OutreachRepository
import org.stuvvion.cx.outreach.application.OutreachService
import org.stuvvion.cx.outreach.application.Postman
import org.stuvvion.cx.outreach.application.PublicLinks
import org.stuvvion.cx.outreach.application.RecipientService
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction

/** Lo que se escribe a los clientes: envíos masivos, avisos y mensajes de reglas y flujos. */
@Configuration
class OutreachWiring {
    @Bean fun messaging(channels: ChannelRepository, conversations: ConversationRepository, adapters: ChannelAdapters, box: SecretBox, tx: TenantTransaction): Messaging = MessagingService(channels, conversations, adapters, box, tx)
    @Bean fun publicLinks(@Value("\${cx.public.url}") address: String) = PublicLinks(address)
    @Bean fun outreachService(items: OutreachRepository, messaging: Messaging, customers: Customers, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, links: PublicLinks, clock: Clock) =
        OutreachService(items, messaging, customers, institutions, access, audit, links, clock)
    @Bean fun broadcastService(
        broadcasts: BroadcastRepository, items: OutreachRepository, outreach: OutreachService, messaging: Messaging, customers: Customers, institutions: OrganizationService, settings: R2dbcSettingRepository, links: PublicLinks, access: AccessService, audit: AuditRecorder, clock: Clock,
    ) = BroadcastService(broadcasts, items, outreach, messaging, customers, institutions, settings, links, access, audit, clock)
    @Bean fun recipientService(items: OutreachRepository, broadcasts: BroadcastRepository, messaging: Messaging, customers: Customers, tx: TenantTransaction, clock: Clock) = RecipientService(items, broadcasts, messaging, customers, tx, clock)
    @Bean fun postman(
        broadcasts: BroadcastRepository, items: OutreachRepository, outreach: OutreachService, messaging: Messaging, customers: Customers, settings: R2dbcSettingRepository, links: PublicLinks, tx: TenantTransaction, clock: Clock,
    ) = Postman(broadcasts, items, outreach, messaging, customers, settings, links, tx, clock)
}
