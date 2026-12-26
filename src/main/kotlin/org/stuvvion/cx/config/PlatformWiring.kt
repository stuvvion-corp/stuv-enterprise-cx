package org.stuvvion.cx.config

import java.time.Clock
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.stuvvion.cx.audit.application.AuditRecorder
import org.stuvvion.cx.configuration.adapter.R2dbcSettingRepository
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.application.AccessChangeDesk
import org.stuvvion.cx.identity.application.AccessChangeRepository
import org.stuvvion.cx.identity.application.AccessChangeService
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.identity.application.ApiKeyRepository
import org.stuvvion.cx.identity.application.ApiKeyService
import org.stuvvion.cx.identity.application.MemberRepository
import org.stuvvion.cx.identity.application.MemberService
import org.stuvvion.cx.identity.application.RoleService
import org.stuvvion.cx.integrations.application.IntegrationRepository
import org.stuvvion.cx.integrations.application.IntegrationService
import org.stuvvion.cx.integrations.application.WebhookCourier
import org.stuvvion.cx.integrations.application.WebhookSender
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.notifications.application.Mailer
import org.stuvvion.cx.notifications.application.NoticeMailer
import org.stuvvion.cx.notifications.application.NoticeRepository
import org.stuvvion.cx.notifications.application.NoticeService
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.realtime.api.Signals
import org.stuvvion.cx.reports.application.ReportRepository
import org.stuvvion.cx.reports.application.ReportService
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.workflow.api.BusinessEvents
import tools.jackson.databind.json.JsonMapper

/** Avisos al equipo, integraciones, claves de API, aprobación de accesos y reportes. */
@Configuration
class PlatformWiring {
    @Bean fun noticeService(notices: NoticeRepository, access: AccessService, institutions: OrganizationService, events: EventPublisher, tx: TenantTransaction, clock: Clock, signals: Signals) =
        NoticeService(notices, access, access, institutions, events, tx, clock, signals)
    @Bean fun noticeMailer(notices: NoticeRepository, mailer: Mailer, @Value("\${cx.mail.app-url:}") appUrl: String) = NoticeMailer(notices, mailer, appUrl)
    @Bean fun integrationService(
        integrations: IntegrationRepository, institutions: OrganizationService, box: SecretBox, access: AccessService, audit: AuditRecorder, mapper: JsonMapper, clock: Clock, @Value("\${cx.integrations.allow-internal}") insecure: Boolean,
    ) = IntegrationService(integrations, institutions, box, BusinessEvents.labels, access, audit, mapper::writeValueAsString, clock, insecure)
    @Bean fun webhookCourier(integrations: IntegrationRepository, sender: WebhookSender, box: SecretBox, notices: Notices, tx: TenantTransaction, clock: Clock) = WebhookCourier(integrations, sender, box, notices, tx, clock)

    @Bean fun accessChangeDesk(changes: AccessChangeRepository, settings: R2dbcSettingRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = AccessChangeDesk(changes, settings, access, audit, clock)
    @Bean fun accessChangeService(changes: AccessChangeRepository, members: MemberService, roles: RoleService, access: AccessService, audit: AuditRecorder, clock: Clock) = AccessChangeService(changes, members, roles, access, audit, clock)
    @Bean fun apiKeyService(keys: ApiKeyRepository, members: MemberRepository, service: MemberService, access: AccessService, audit: AuditRecorder, clock: Clock) = ApiKeyService(keys, members, service, access, audit, clock)
    @Bean fun reportService(reports: ReportRepository, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = ReportService(reports, institutions, settings, access, audit, clock)
}
