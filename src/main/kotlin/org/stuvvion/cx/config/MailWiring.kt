package org.stuvvion.cx.config

import java.time.Clock
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.cx.audit.application.AuditRecorder
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.mail.adapter.MicrosoftAddresses
import org.stuvvion.cx.mail.adapter.MicrosoftHttp
import org.stuvvion.cx.mail.adapter.PasswordMailServers
import org.stuvvion.cx.mail.adapter.TextLetters
import org.stuvvion.cx.mail.api.ConnectedMail
import org.stuvvion.cx.mail.application.MailAccountRepository
import org.stuvvion.cx.mail.application.MailAccountService
import org.stuvvion.cx.mail.application.MailRelay
import org.stuvvion.cx.mail.application.MicrosoftMail
import org.stuvvion.cx.mail.application.PasswordMail
import org.stuvvion.cx.mail.domain.MailServer
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.notifications.application.Mailer
import org.stuvvion.cx.notifications.application.SharedMailer
import org.stuvvion.cx.notifications.application.WorkspaceMailer
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.shared.adapter.MailServers
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import tools.jackson.databind.json.JsonMapper

/** El correo propio de cada espacio y, para quien no tiene, el de STUVVION. */
@Configuration
class MailWiring {
    @Bean fun mailServers(@Value("\${cx.omnichannel.insecure-mail}") insecure: Boolean) = MailServers(insecure)
    @Bean fun passwordMail(servers: MailServers): PasswordMail = PasswordMailServers(servers)
    @Bean fun microsoftMail(
        web: WebClient.Builder, mapper: JsonMapper, servers: MailServers, clock: Clock, @Value("\${cx.mail.microsoft.client-id}") id: String, @Value("\${cx.mail.microsoft.client-secret}") secret: String, @Value("\${cx.public.url}") address: String,
        @Value("\${cx.mail.microsoft.login-url}") login: String, @Value("\${cx.mail.microsoft.graph-url}") graph: String, @Value("\${cx.mail.microsoft.smtp}") smtp: String, @Value("\${cx.mail.microsoft.imap}") imap: String,
    ): MicrosoftMail = MicrosoftHttp(ProviderHttp(web), mapper, servers, MicrosoftAddresses(login, graph, server(smtp), server(imap)), id, secret, address, clock)
    private fun server(text: String) = MailServer(text.substringBeforeLast(':'), text.substringAfterLast(':').toInt())

    @Bean fun mailRelay(accounts: MailAccountRepository, microsoft: MicrosoftMail, servers: PasswordMail, box: SecretBox, notices: Notices, tx: TenantTransaction, clock: Clock): MailRelay {
        val log = LoggerFactory.getLogger(MailRelay::class.java)
        return MailRelay(accounts, microsoft, servers, box, notices, tx, clock, CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> log.warn("mail account state not saved: {}", e.javaClass.name) }))
    }

    @Bean fun mailAccountService(
        accounts: MailAccountRepository, relay: MailRelay, microsoft: MicrosoftMail, servers: PasswordMail, institutions: OrganizationService, box: SecretBox, access: AccessService, audit: AuditRecorder, tx: TenantTransaction, clock: Clock,
        shared: SharedMailer, @Value("\${cx.omnichannel.insecure-mail}") insecure: Boolean,
    ) = MailAccountService(accounts, relay, microsoft, servers, TextLetters, institutions, box, access, audit, tx, clock, shared.enabled, insecure)

    @Bean fun workspaceMailer(own: ConnectedMail, shared: SharedMailer): Mailer = WorkspaceMailer(own, shared, TextLetters::write)
}
