package org.stuvvion.cx.config

import java.math.BigDecimal
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.math.max
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.ReactiveTransactionManager
import org.springframework.web.reactive.config.WebFluxConfigurer
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer
import org.stuvvion.cx.audit.api.AuditSignals
import org.stuvvion.cx.audit.application.AuditRecorder
import org.stuvvion.cx.audit.application.AuditRepository
import org.stuvvion.cx.audit.application.AuditService
import org.stuvvion.cx.backoffice.api.BankOperations
import org.stuvvion.cx.backoffice.api.OperationHistories
import org.stuvvion.cx.backoffice.application.BackofficeJournal
import org.stuvvion.cx.backoffice.application.CaseRepository
import org.stuvvion.cx.backoffice.application.CaseService
import org.stuvvion.cx.backoffice.application.DeliveryRepository
import org.stuvvion.cx.backoffice.application.DeliveryService
import org.stuvvion.cx.backoffice.application.OperationRepository
import org.stuvvion.cx.backoffice.application.OperationService
import org.stuvvion.cx.backoffice.application.ReconciliationRepository
import org.stuvvion.cx.backoffice.application.ReconciliationService
import org.stuvvion.cx.backoffice.application.StatusRepository
import org.stuvvion.cx.backoffice.application.StatusService
import org.stuvvion.cx.banking.application.PortalService
import org.stuvvion.cx.configuration.adapter.R2dbcSettingRepository
import org.stuvvion.cx.configuration.application.ConfigChangeRepository
import org.stuvvion.cx.configuration.application.ConfigurationService
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.contactcenter.application.CallDeskService
import org.stuvvion.cx.contactcenter.application.CatalogRepository
import org.stuvvion.cx.contactcenter.application.CatalogService
import org.stuvvion.cx.contactcenter.application.ContactCampaignRepository
import org.stuvvion.cx.contactcenter.application.ContactCampaignService
import org.stuvvion.cx.contactcenter.application.ContactDeskService
import org.stuvvion.cx.contactcenter.application.ContactJournal
import org.stuvvion.cx.contactcenter.application.ContactPicker
import org.stuvvion.cx.contactcenter.application.DeskRepository
import org.stuvvion.cx.contactcenter.application.DeskService
import org.stuvvion.cx.contactcenter.application.SupervisionRepository
import org.stuvvion.cx.contactcenter.application.SupervisionService
import org.stuvvion.cx.contactcenter.application.Teamwork
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.application.CustomerRepository
import org.stuvvion.cx.customer.application.CustomerService
import org.stuvvion.cx.customer.application.MatchRepository
import org.stuvvion.cx.customer.application.SegmentRepository
import org.stuvvion.cx.customer.application.TimelineConsumer
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.events.application.EventDispatcher
import org.stuvvion.cx.events.application.EventRepository
import org.stuvvion.cx.events.application.FailedEventService
import org.stuvvion.cx.events.application.OutboxPublisher
import org.stuvvion.cx.growth.api.Sales
import org.stuvvion.cx.growth.application.ActivityRepository
import org.stuvvion.cx.growth.application.ActivityService
import org.stuvvion.cx.growth.application.AutomationRepository
import org.stuvvion.cx.growth.application.AutomationRunner
import org.stuvvion.cx.growth.application.AutomationService
import org.stuvvion.cx.growth.application.CampaignRepository
import org.stuvvion.cx.growth.application.CampaignService
import org.stuvvion.cx.growth.application.DnsRecords
import org.stuvvion.cx.growth.application.DomainRepository
import org.stuvvion.cx.growth.application.DomainService
import org.stuvvion.cx.growth.application.GrowthJournal
import org.stuvvion.cx.growth.application.HistoryRepository
import org.stuvvion.cx.growth.application.IdleLeads
import org.stuvvion.cx.growth.application.JourneyRepository
import org.stuvvion.cx.growth.application.JourneyService
import org.stuvvion.cx.growth.application.LandingRepository
import org.stuvvion.cx.growth.application.LandingService
import org.stuvvion.cx.growth.application.LeadRepository
import org.stuvvion.cx.growth.application.LeadService
import org.stuvvion.cx.growth.application.PreviewLinks
import org.stuvvion.cx.growth.application.PublicLandingService
import org.stuvvion.cx.growth.application.SalesRepository
import org.stuvvion.cx.growth.application.SalesService
import org.stuvvion.cx.growth.application.SummaryRepository
import org.stuvvion.cx.growth.application.SummaryService
import org.stuvvion.cx.identity.adapter.HmacCompanyTokens
import org.stuvvion.cx.identity.application.AccessChangeDesk
import org.stuvvion.cx.identity.application.AccessRuleService
import org.stuvvion.cx.identity.application.AccessSecurityRepository
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.identity.application.CompanyTokens
import org.stuvvion.cx.identity.application.MemberRepository
import org.stuvvion.cx.identity.application.MemberService
import org.stuvvion.cx.identity.application.OidcClient
import org.stuvvion.cx.identity.application.RoleRepository
import org.stuvvion.cx.identity.application.RoleService
import org.stuvvion.cx.identity.application.SecondStepService
import org.stuvvion.cx.identity.application.SpaceDirectory
import org.stuvvion.cx.identity.application.SsoService
import org.stuvvion.cx.identity.application.SsoSettings
import org.stuvvion.cx.ingestion.adapter.ClamAvScanner
import org.stuvvion.cx.ingestion.adapter.LocalFileTools
import org.stuvvion.cx.ingestion.adapter.MailIntake
import org.stuvvion.cx.ingestion.adapter.SftpIntake
import org.stuvvion.cx.ingestion.adapter.SftpPull
import org.stuvvion.cx.ingestion.adapter.SshKeyCheck
import org.stuvvion.cx.ingestion.application.BatchRepository
import org.stuvvion.cx.ingestion.application.BatchService
import org.stuvvion.cx.ingestion.application.BatchWorker
import org.stuvvion.cx.ingestion.application.ChannelSecrets
import org.stuvvion.cx.ingestion.application.ChannelService
import org.stuvvion.cx.ingestion.application.FileTools
import org.stuvvion.cx.ingestion.application.IngestionDirectory
import org.stuvvion.cx.ingestion.application.IntakeChannelRepository
import org.stuvvion.cx.ingestion.application.IntakeService
import org.stuvvion.cx.ingestion.application.MalwareScanner
import org.stuvvion.cx.ingestion.application.Spool
import org.stuvvion.cx.ingestion.application.TemplateRepository
import org.stuvvion.cx.ingestion.application.TemplateService
import org.stuvvion.cx.integrations.application.IntegrationService
import org.stuvvion.cx.intelligence.adapter.ClaudeModel
import org.stuvvion.cx.intelligence.adapter.WhisperTranscriber
import org.stuvvion.cx.intelligence.application.AiDesk
import org.stuvvion.cx.intelligence.application.AiUseRepository
import org.stuvvion.cx.intelligence.application.Analyst
import org.stuvvion.cx.intelligence.application.AssistantService
import org.stuvvion.cx.intelligence.application.DashboardService
import org.stuvvion.cx.intelligence.application.DialogueRepository
import org.stuvvion.cx.intelligence.application.FindingRepository
import org.stuvvion.cx.intelligence.application.FindingService
import org.stuvvion.cx.intelligence.application.LanguageModel
import org.stuvvion.cx.intelligence.application.LeadModelRepository
import org.stuvvion.cx.intelligence.application.Listener
import org.stuvvion.cx.intelligence.application.MetricRepository
import org.stuvvion.cx.intelligence.application.Observatory
import org.stuvvion.cx.intelligence.application.PredictionService
import org.stuvvion.cx.intelligence.application.QualityRepository
import org.stuvvion.cx.intelligence.application.QualityService
import org.stuvvion.cx.intelligence.application.SpeechService
import org.stuvvion.cx.intelligence.application.Transcriber
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.application.LockGuard
import org.stuvvion.cx.locks.application.LockRepository
import org.stuvvion.cx.locks.application.LockService
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.notifications.application.InvitationNotifier
import org.stuvvion.cx.mail.api.ConnectedMail
import org.stuvvion.cx.notifications.application.Mailer
import org.stuvvion.cx.omnichannel.adapter.DiskAttachmentStore
import org.stuvvion.cx.omnichannel.adapter.LinkVideoAdapter
import org.stuvvion.cx.omnichannel.adapter.ConnectedMailAdapter
import org.stuvvion.cx.omnichannel.adapter.MailboxAdapter
import org.stuvvion.cx.omnichannel.adapter.MetaGraph
import org.stuvvion.cx.omnichannel.adapter.MetaInboxAdapter
import org.stuvvion.cx.omnichannel.adapter.SimulatedAdapter
import org.stuvvion.cx.omnichannel.adapter.TwilioSmsAdapter
import org.stuvvion.cx.omnichannel.adapter.WebChatAdapter
import org.stuvvion.cx.omnichannel.adapter.WhatsAppAdapter
import org.stuvvion.cx.omnichannel.api.SentListener
import org.stuvvion.cx.omnichannel.application.AttachmentStore
import org.stuvvion.cx.omnichannel.application.ChannelAdapters
import org.stuvvion.cx.omnichannel.application.ChannelConfigService
import org.stuvvion.cx.omnichannel.application.ChannelDirectory
import org.stuvvion.cx.omnichannel.application.ChannelJournal
import org.stuvvion.cx.omnichannel.application.ChannelRepository
import org.stuvvion.cx.omnichannel.application.Collector
import org.stuvvion.cx.omnichannel.application.ConversationCloser
import org.stuvvion.cx.omnichannel.application.ConversationRepository
import org.stuvvion.cx.omnichannel.application.ConversationService
import org.stuvvion.cx.omnichannel.application.Courier
import org.stuvvion.cx.omnichannel.application.Intake
import org.stuvvion.cx.omnichannel.application.Keeper
import org.stuvvion.cx.omnichannel.application.LiveChannels
import org.stuvvion.cx.omnichannel.application.LiveConversation
import org.stuvvion.cx.omnichannel.application.LiveInbox
import org.stuvvion.cx.omnichannel.application.RateLimiter
import org.stuvvion.cx.omnichannel.application.WebChatService
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.operations.api.WorkCalendar
import org.stuvvion.cx.operations.application.QueueService
import org.stuvvion.cx.operations.application.TaskService
import org.stuvvion.cx.operations.application.WorkItemRepository
import org.stuvvion.cx.operations.application.WorkQueueRepository
import org.stuvvion.cx.operations.application.WorkforceRepository
import org.stuvvion.cx.operations.application.WorkforceService
import org.stuvvion.cx.organization.api.AssignedCampaigns
import org.stuvvion.cx.organization.application.OrganizationRepository
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.outreach.application.OutreachService
import org.stuvvion.cx.privacy.api.FileEraser
import org.stuvvion.cx.privacy.application.PrivacyRepository
import org.stuvvion.cx.privacy.application.PrivacyService
import org.stuvvion.cx.privacy.application.PrivacySweeper
import org.stuvvion.cx.realtime.api.LiveSource
import org.stuvvion.cx.realtime.application.LiveHub
import org.stuvvion.cx.revenue.application.BillingRepository
import org.stuvvion.cx.revenue.application.BillingService
import org.stuvvion.cx.revenue.application.ContractRepository
import org.stuvvion.cx.revenue.application.ContractService
import org.stuvvion.cx.revenue.application.ElectronicRepository
import org.stuvvion.cx.revenue.application.LedgerRepository
import org.stuvvion.cx.revenue.application.LedgerService
import org.stuvvion.cx.revenue.application.RatingService
import org.stuvvion.cx.revenue.application.RevenueJournal
import org.stuvvion.cx.revenue.application.SettlementService
import org.stuvvion.cx.security.api.Alerts
import org.stuvvion.cx.security.application.AlertRecorder
import org.stuvvion.cx.security.application.SecurityDesk
import org.stuvvion.cx.security.application.SecurityRepository
import org.stuvvion.cx.security.application.SecurityWatch
import org.stuvvion.cx.shared.adapter.AesContentVault
import org.stuvvion.cx.shared.adapter.AesSecretBox
import org.stuvvion.cx.shared.adapter.CallerArgumentResolver
import org.stuvvion.cx.shared.adapter.Databases
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.adapter.R2dbcContentKeys
import org.stuvvion.cx.shared.application.ContentVault
import org.stuvvion.cx.shared.application.FileGuard
import org.stuvvion.cx.shared.application.ProfileDirectory
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.telecom.adapter.DiskRecordingStore
import org.stuvvion.cx.telecom.adapter.EslSwitch
import org.stuvvion.cx.telecom.adapter.GoogleSpeech
import org.stuvvion.cx.telecom.adapter.NodeAddress
import org.stuvvion.cx.telecom.api.CallDesk
import org.stuvvion.cx.telecom.api.Telephony
import org.stuvvion.cx.telecom.application.CallRepository
import org.stuvvion.cx.telecom.application.CallerJourney
import org.stuvvion.cx.telecom.application.PhoneService
import org.stuvvion.cx.telecom.application.RecordingRetention
import org.stuvvion.cx.telecom.application.RecordingSealer
import org.stuvvion.cx.telecom.application.RecordingStore
import org.stuvvion.cx.telecom.application.SpeechMaker
import org.stuvvion.cx.telecom.application.SwitchEvents
import org.stuvvion.cx.telecom.application.TelecomConfigRepository
import org.stuvvion.cx.telecom.application.TelecomConfigService
import org.stuvvion.cx.telecom.application.TelephonyService
import org.stuvvion.cx.telecom.application.TurnServers
import org.stuvvion.cx.telecom.application.VoiceDirectory
import org.stuvvion.cx.telecom.application.VoicemailService
import org.stuvvion.cx.tenancy.application.TenantRepository
import org.stuvvion.cx.tenancy.application.TenantService
import org.stuvvion.cx.workflow.application.RunRepository
import org.stuvvion.cx.workflow.application.RunService
import org.stuvvion.cx.workflow.application.WorkflowRepository
import org.stuvvion.cx.workflow.application.WorkflowRunner
import org.stuvvion.cx.workflow.application.WorkflowService
import org.stuvvion.cx.workflow.application.WorkflowStarter
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.ToStringSerializer

/** La aplicación no conoce Spring: aquí se arma. */
@Configuration
@EnableScheduling
class WiringConfig(private val callers: CallerArgumentResolver) : WebFluxConfigurer {
    override fun configureArgumentResolvers(configurer: ArgumentResolverConfigurer) = configurer.addCustomResolver(callers)

    /** Los importes viajan como texto: un cliente que los lea como coma flotante perdería centavos. */
    @Bean fun moneyAsText() = JsonMapperBuilderCustomizer { it.addModule(SimpleModule().addSerializer(BigDecimal::class.java, ToStringSerializer.instance)) }

    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun auditRecorder(repository: AuditRepository, clock: Clock) = AuditRecorder(repository, clock)
    @Bean fun accessService(members: MemberRepository, roles: RoleRepository, security: AccessSecurityRepository, settings: R2dbcSettingRepository, audit: AuditRecorder, tx: TenantTransaction, clock: Clock) =
        AccessService(members, roles, security, settings, settings, settings, audit, tx, clock)
    @Bean fun secondStepService(access: AccessService, security: AccessSecurityRepository, box: SecretBox, audit: AuditRecorder, clock: Clock) = SecondStepService(access, security, box, audit, clock)
    @Bean fun accessRuleService(security: AccessSecurityRepository, roles: RoleRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = AccessRuleService(security, roles, access, audit, clock)
    @Bean fun companyTokens(box: SecretBox, clock: Clock): CompanyTokens = HmacCompanyTokens(box, clock)
    @Bean fun ssoService(
        access: AccessService, members: MemberRepository, joining: MemberService, security: AccessSecurityRepository, spaces: SpaceDirectory, oidc: OidcClient, tokens: CompanyTokens, box: SecretBox, audit: AuditRecorder,
        tx: TenantTransaction, clock: Clock, @Value("\${cx.public.url}") publicUrl: String, @Value("\${cx.cors.allowed-origins:}") origins: List<String>, @Value("\${cx.sso.insecure}") insecure: Boolean,
    ) = SsoService(access, members, joining, security, spaces, oidc, tokens, box, SsoSettings(publicUrl, origins.map { it.trim() }.filter { it.isNotEmpty() }.toSet(), insecure), audit, tx, clock)
    @Bean fun auditService(repository: AuditRepository, access: AccessService, recorder: AuditRecorder) = AuditService(repository, access, recorder)
    @Bean fun memberService(
        members: MemberRepository, roles: RoleRepository, security: AccessSecurityRepository, policy: R2dbcSettingRepository, profiles: ProfileDirectory, changes: AccessChangeDesk,
        locks: LockGuard, access: AccessService, audit: AuditRecorder, events: EventPublisher, tx: TenantTransaction, clock: Clock,
    ) = MemberService(members, roles, security, policy, profiles, changes, locks, access, audit, events, tx, clock)
    @Bean fun invitationNotifier(access: AccessService, mailer: Mailer, @Value("\${cx.mail.app-url:}") appUrl: String) = InvitationNotifier(access, mailer, appUrl)
    @Bean fun roleService(roles: RoleRepository, changes: AccessChangeDesk, access: AccessService, audit: AuditRecorder) = RoleService(roles, changes, access, audit)
    @Bean fun configurationService(settings: R2dbcSettingRepository, changes: ConfigChangeRepository, locks: LockGuard, access: AccessService, audit: AuditRecorder, clock: Clock) =
        ConfigurationService(settings, changes, access, locks, access, audit, clock)
    @Bean fun organizationService(repository: OrganizationRepository, access: AccessService, audit: AuditRecorder) = OrganizationService(repository, access, access, audit)
    @Bean fun tenantService(
        tenants: TenantRepository, access: AccessService, profiles: ProfileDirectory, audit: AuditRecorder, tx: TenantTransaction, clock: Clock, settings: R2dbcSettingRepository,
        @Value("\${cx.provisioning.allowed-organizations:}") allowed: List<String>, @Value("\${cx.provisioning.operator}") operator: String,
    ) = TenantService(tenants, access, access, profiles, audit, tx, clock, settings, allowed.filter { it.isNotBlank() }.map { UUID.fromString(it.trim()) }.toSet(), operator.takeIf { it.isNotBlank() }?.let { UUID.fromString(it.trim()) })

    // ---- alertas, incidentes y bloqueos ----
    @Bean fun alertRecorder(repository: SecurityRepository, clock: Clock) = AlertRecorder(repository, clock)
    @Bean fun securityWatch(signals: AuditSignals, alerts: Alerts, tx: TenantTransaction, clock: Clock) = SecurityWatch(signals, alerts, tx, clock)
    @Bean fun securityDesk(repository: SecurityRepository, calendar: WorkCalendar, settings: R2dbcSettingRepository, access: AccessService, audit: AuditRecorder, clock: Clock) =
        SecurityDesk(repository, access, calendar, settings, access, audit, clock)
    @Bean fun lockGuard(repository: LockRepository, alerts: Alerts, tx: TenantTransaction, clock: Clock) = LockGuard(repository, alerts, tx, clock)
    /** Lo que se puede bloquear es cada servicio que implementa [LockTarget]. */
    @Bean fun lockService(guard: LockGuard, repository: LockRepository, targets: List<LockTarget>, access: AccessService, alerts: Alerts, audit: AuditRecorder, clock: Clock) = LockService(guard, repository, targets, access, alerts, audit, clock)

    // ---- protección de datos ----
    /** Cada almacén de archivos en disco implementa [FileEraser]. */
    @Bean fun privacySweeper(repository: PrivacyRepository, erasers: List<FileEraser>, settings: R2dbcSettingRepository, locks: LockGuard, tx: TenantTransaction) = PrivacySweeper(repository, erasers, settings, locks, tx)
    @Bean fun privacyService(
        repository: PrivacyRepository, customers: Customers, institutions: OrganizationService, settings: R2dbcSettingRepository, locks: LockGuard, sweeper: PrivacySweeper, access: AccessService, audit: AuditRecorder, clock: Clock,
    ) = PrivacyService(repository, customers, institutions, access, settings, locks, sweeper, access, audit, clock)

    // ---- eventos ----
    @Bean fun eventPublisher(repository: EventRepository, clock: Clock) = OutboxPublisher(repository, clock)
    @Bean fun eventDispatcher(repository: EventRepository, consumers: List<EventConsumer>, tx: TenantTransaction, clock: Clock) = EventDispatcher(repository, consumers, tx, clock)
    @Bean fun failedEventService(repository: EventRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = FailedEventService(repository, access, audit, clock)

    // ---- clientes ----
    @Bean fun customerService(
        customers: CustomerRepository, matches: MatchRepository, segments: SegmentRepository, institutions: OrganizationService, locks: LockGuard, access: AccessService, audit: AuditRecorder, clock: Clock,
    ) = CustomerService(customers, matches, segments, institutions, locks, access, audit, clock)
    @Bean fun timelineConsumer(customers: CustomerRepository) = TimelineConsumer(customers)

    // ---- growth ----
    @Bean fun growthJournal(audit: AuditRecorder, history: HistoryRepository, events: EventPublisher, clock: Clock) = GrowthJournal(audit, history, events, clock)
    @Bean fun campaignService(campaigns: CampaignRepository, institutions: OrganizationService, locks: LockGuard, access: AccessService, journal: GrowthJournal) = CampaignService(campaigns, institutions, locks, access, journal)
    @Bean fun salesService(sales: SalesRepository, customers: Customers, institutions: OrganizationService, access: AccessService, journal: GrowthJournal, clock: Clock) =
        SalesService(sales, customers, institutions, access, journal, clock)
    @Bean fun leadService(
        leads: LeadRepository, campaigns: CampaignRepository, sales: SalesService, customers: Customers, settings: R2dbcSettingRepository,
        institutions: OrganizationService, access: AccessService, journal: GrowthJournal, activities: ActivityRepository, clock: Clock,
    ) = LeadService(leads, campaigns, sales, customers, settings, institutions, access, journal, activities, clock)
    @Bean fun activityService(
        activities: ActivityRepository, leads: LeadRepository, sales: SalesRepository, customers: Customers, institutions: OrganizationService, access: AccessService, journal: GrowthJournal, clock: Clock,
    ) = ActivityService(activities, leads, sales, customers, institutions, access, journal, clock)
    @Bean fun summaryService(repository: SummaryRepository, settings: R2dbcSettingRepository, institutions: OrganizationService, access: AccessService, clock: Clock) =
        SummaryService(repository, settings, institutions, access, clock)
    @Bean fun journeyService(journeys: JourneyRepository, leads: LeadRepository, customers: Customers, institutions: OrganizationService, access: AccessService, clock: Clock) = JourneyService(journeys, leads, customers, institutions, access, clock)
    @Bean fun previewLinks(box: SecretBox, clock: Clock) = PreviewLinks(box, clock)
    @Bean fun landingService(
        pages: LandingRepository, campaigns: CampaignRepository, domains: DomainRepository, previews: PreviewLinks, institutions: OrganizationService, access: AccessService, journal: GrowthJournal, clock: Clock,
    ) = LandingService(pages, campaigns, domains, previews, institutions, access, journal, clock)
    @Bean fun domainService(domains: DomainRepository, pages: LandingRepository, records: DnsRecords, institutions: OrganizationService, access: AccessService, journal: GrowthJournal, tx: TenantTransaction, clock: Clock) =
        DomainService(domains, pages, records, institutions, access, journal, tx, clock)
    @Bean fun idleLeads(rules: AutomationRepository, runner: AutomationRunner, tx: TenantTransaction, clock: Clock) = IdleLeads(rules, runner, tx, clock)
    @Bean fun publicLandingService(
        pages: LandingRepository, leads: LeadRepository, domains: DomainRepository, previews: PreviewLinks, settings: R2dbcSettingRepository, journal: GrowthJournal, tx: TenantTransaction, clock: Clock,
    ) = PublicLandingService(pages, leads, domains, previews, settings, settings, journal, tx, clock)
    @Bean fun automationService(rules: AutomationRepository, campaigns: CampaignRepository, institutions: OrganizationService, outreach: OutreachService, access: AccessService, journal: GrowthJournal, clock: Clock) =
        AutomationService(rules, campaigns, institutions, outreach, access, journal, clock)
    @Bean fun automationRunner(
        rules: AutomationRepository, leads: LeadRepository, sales: SalesRepository, activities: ActivityRepository, institutions: OrganizationService, outreach: OutreachService, settings: R2dbcSettingRepository, journal: GrowthJournal, clock: Clock,
    ) = AutomationRunner(rules, leads, sales, activities, institutions, outreach, settings, journal, clock)

    // ---- contact center ----
    @Bean fun contactJournal(audit: AuditRecorder, catalog: CatalogRepository, clock: Clock) = ContactJournal(audit, catalog, clock)
    @Bean fun catalogService(catalog: CatalogRepository, desk: DeskRepository, access: AccessService, journal: ContactJournal) = CatalogService(catalog, desk, access, access, journal)
    @Bean fun contactCampaignService(
        campaigns: ContactCampaignRepository, catalog: CatalogRepository, desk: DeskRepository, customers: Customers, institutions: OrganizationService, locks: LockGuard, access: AccessService, journal: ContactJournal,
        telephony: Telephony, settings: R2dbcSettingRepository, clock: Clock,
    ) = ContactCampaignService(campaigns, catalog, desk, customers, institutions, locks, access, journal, telephony, settings, clock)
    @Bean fun deskService(
        desk: DeskRepository, campaigns: ContactCampaignRepository, catalog: CatalogRepository, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService,
        access: AccessService, journal: ContactJournal, events: EventPublisher, picker: ContactPicker, telephony: Telephony, team: Teamwork, clock: Clock,
    ) = DeskService(desk, campaigns, catalog, customers, settings, institutions, access, journal, events, picker, telephony, team, clock)
    @Bean fun teamwork(desk: DeskRepository, telephony: Telephony) = Teamwork(desk, telephony)
    @Bean fun supervisionService(
        supervision: SupervisionRepository, desk: DeskRepository, service: DeskService, catalog: CatalogRepository, customers: Customers, settings: R2dbcSettingRepository,
        institutions: OrganizationService, access: AccessService, journal: ContactJournal, telephony: Telephony, clock: Clock,
    ) = SupervisionService(supervision, desk, service, catalog, customers, settings, institutions, access, journal, telephony, clock)
    @Bean fun contactPicker(desk: DeskRepository, customers: Customers) = ContactPicker(desk, customers)
    @Bean fun callDesk(desk: DeskRepository, campaigns: ContactCampaignRepository, picker: ContactPicker, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService, telephony: Telephony, team: Teamwork, clock: Clock) =
        CallDeskService(desk, campaigns, picker, customers, settings, institutions, telephony, team, clock)

    // ---- operaciones ----
    @Bean fun workQueueService(queues: WorkQueueRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = QueueService(queues, access, access, audit, clock)
    @Bean fun taskService(
        items: WorkItemRepository, queues: WorkQueueRepository, workforce: WorkforceRepository, customers: Customers, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService,
        notices: Notices, audit: AuditRecorder, events: EventPublisher, tx: TenantTransaction, clock: Clock,
    ) = TaskService(items, queues, workforce, customers, institutions, access, settings, access, notices, audit, events, tx, clock)
    @Bean fun workforceService(
        workforce: WorkforceRepository, queues: WorkQueueRepository, tasks: TaskService, access: AccessService, settings: R2dbcSettingRepository, notices: Notices, audit: AuditRecorder, clock: Clock,
    ) = WorkforceService(workforce, queues, tasks, access, settings, access, notices, audit, clock)

    // ---- workflow ----
    @Bean fun workflowStarter(workflows: WorkflowRepository, runs: RunRepository, clock: Clock) = WorkflowStarter(workflows, runs, clock)
    @Bean fun workflowRunner(workflows: WorkflowRepository, runs: RunRepository, starter: WorkflowStarter, tasks: Tasks, cases: CaseService, outreach: OutreachService, notices: Notices, integrations: IntegrationService, settings: R2dbcSettingRepository, events: EventPublisher, tx: TenantTransaction, clock: Clock) =
        WorkflowRunner(workflows, runs, starter, tasks, cases, outreach, notices, integrations, settings, events, tx, clock)
    @Bean fun workflowService(
        workflows: WorkflowRepository, starter: WorkflowStarter, tasks: Tasks, customers: Customers, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, outreach: OutreachService, integrations: IntegrationService,
        audit: AuditRecorder, clock: Clock,
    ) = WorkflowService(workflows, starter, tasks, customers, institutions, access, outreach, integrations, settings, settings, access, audit, clock)
    @Bean fun runService(workflows: WorkflowRepository, runs: RunRepository, tasks: Tasks, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock) =
        RunService(workflows, runs, tasks, institutions, access, audit, clock)

    // ---- back office ----
    @Bean fun backofficeJournal(audit: AuditRecorder, events: EventPublisher) = BackofficeJournal(audit, events)
    @Bean fun operationStatusService(statuses: StatusRepository, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, journal: BackofficeJournal, clock: Clock) =
        StatusService(statuses, institutions, settings, access, journal, clock)
    @Bean fun operationService(
        operations: OperationRepository, statuses: StatusRepository, deliveries: DeliveryRepository, sales: Sales, customers: Customers, tasks: Tasks, institutions: OrganizationService, settings: R2dbcSettingRepository,
        locks: LockGuard, access: AccessService, journal: BackofficeJournal, tx: TenantTransaction, clock: Clock,
    ) = OperationService(operations, statuses, deliveries, sales, customers, tasks, institutions, settings, locks, access, journal, tx, clock)
    @Bean fun deliveryService(
        deliveries: DeliveryRepository, operations: OperationRepository, statuses: StatusRepository, service: OperationService, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService,
        journal: BackofficeJournal, clock: Clock,
    ) = DeliveryService(deliveries, operations, statuses, service, institutions, settings, access, journal, clock)
    @Bean fun caseService(
        cases: CaseRepository, operations: OperationRepository, customers: Customers, tasks: Tasks, institutions: OrganizationService, access: AccessService, journal: BackofficeJournal, clock: Clock,
    ) = CaseService(cases, operations, customers, tasks, institutions, access, journal, clock)
    @Bean fun reconciliationService(
        repository: ReconciliationRepository, sales: Sales, institutions: OrganizationService, settings: R2dbcSettingRepository, locks: LockGuard, access: AccessService, journal: BackofficeJournal, tx: TenantTransaction, clock: Clock,
    ) = ReconciliationService(repository, sales, institutions, settings, locks, access, journal, tx, clock)

    // ---- ingresos ----
    @Bean fun revenueJournal(audit: AuditRecorder, events: EventPublisher) = RevenueJournal(audit, events)
    @Bean fun ratingService(ledger: LedgerRepository, contracts: ContractRepository, histories: OperationHistories, settings: R2dbcSettingRepository, journal: RevenueJournal, tx: TenantTransaction, clock: Clock) =
        RatingService(ledger, contracts, histories, settings, journal, tx, clock)
    @Bean fun contractService(
        contracts: ContractRepository, ledger: LedgerRepository, rating: RatingService, histories: OperationHistories, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, journal: RevenueJournal, clock: Clock,
    ) = ContractService(contracts, ledger, rating, histories, institutions, settings, access, journal, clock)
    @Bean fun ledgerService(ledger: LedgerRepository, rating: RatingService, institutions: OrganizationService, access: AccessService, tx: TenantTransaction) = LedgerService(ledger, rating, institutions, access, tx)
    @Bean fun billingService(
        billing: BillingRepository, electronic: ElectronicRepository, ledger: LedgerRepository, contracts: ContractRepository, rating: RatingService, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, journal: RevenueJournal, clock: Clock,
    ) = BillingService(billing, electronic, ledger, contracts, rating, institutions, settings, access, journal, clock)
    @Bean fun settlementService(
        billing: BillingRepository, ledger: LedgerRepository, contracts: ContractRepository, rating: RatingService, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, journal: RevenueJournal, clock: Clock,
    ) = SettlementService(billing, ledger, contracts, rating, institutions, settings, access, journal, clock)

    // ---- inteligencia ----
    @Bean fun dashboardService(metrics: MetricRepository, settings: R2dbcSettingRepository, institutions: OrganizationService, access: AccessService, clock: Clock) = DashboardService(metrics, settings, institutions, access, clock)
    @Bean fun findingService(findings: FindingRepository, tasks: Tasks, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock) = FindingService(findings, tasks, institutions, access, audit, clock)
    @Bean fun predictionService(models: LeadModelRepository, institutions: OrganizationService, access: AccessService) = PredictionService(models, institutions, access)
    @Bean fun languageModel(@Value("\${cx.ai.key}") key: String, @Value("\${cx.ai.model}") model: String, @Value("\${cx.ai.url}") url: String, mapper: JsonMapper): LanguageModel = ClaudeModel(key, model, url, mapper)
    @Bean fun transcriber(
        web: WebClient.Builder, @Value("\${cx.transcription.url}") url: String, @Value("\${cx.transcription.key}") key: String, @Value("\${cx.transcription.model}") model: String, @Value("\${cx.transcription.language}") language: String,
    ): Transcriber = WhisperTranscriber(web, url, key, model, language)
    @Bean fun aiDesk(model: LanguageModel, uses: AiUseRepository, settings: R2dbcSettingRepository, tx: TenantTransaction, clock: Clock) = AiDesk(model, uses, settings, settings, tx, clock)
    @Bean fun assistantService(
        conversations: ConversationService, calls: SupervisionService, dialogues: DialogueRepository, ai: AiDesk, uses: AiUseRepository, model: LanguageModel, transcriber: Transcriber, settings: R2dbcSettingRepository,
        institutions: OrganizationService, access: AccessService,
    ) = AssistantService(conversations, calls, dialogues, ai, uses, model, transcriber, settings, institutions, access)
    @Bean fun speechService(dialogues: DialogueRepository, calls: SupervisionService, settings: R2dbcSettingRepository, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock) =
        SpeechService(dialogues, calls, settings, institutions, access, audit, clock)
    @Bean fun qualityService(
        quality: QualityRepository, dialogues: DialogueRepository, calls: SupervisionService, desk: ContactDesk, ai: AiDesk, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock,
    ) = QualityService(quality, dialogues, calls, desk, ai, institutions, access, audit, clock)
    @Bean fun listener(
        metrics: MetricRepository, dialogues: DialogueRepository, quality: QualityRepository, uses: AiUseRepository, transcriber: Transcriber, telephony: Telephony, settings: R2dbcSettingRepository, tx: TenantTransaction, clock: Clock,
    ) = Listener(metrics, dialogues, quality, uses, transcriber, telephony, settings, settings, tx, clock)
    @Bean fun analyst(
        metrics: MetricRepository, observatory: Observatory, findings: FindingRepository, models: LeadModelRepository, settings: R2dbcSettingRepository, events: EventPublisher, tx: TenantTransaction, clock: Clock,
    ) = Analyst(metrics, observatory, findings, models, settings, events, tx, clock)

    // ---- telefonía ----
    @Bean fun secretBox(@Value("\${cx.telephony.key}") key: String, @Value("\${cx.keys.previous}") previous: List<String>): SecretBox = AesSecretBox(key, previous)
    @Bean fun contentVault(box: SecretBox, db: DatabaseClient, databases: Databases, manager: ReactiveTransactionManager): ContentVault = AesContentVault(box.ready, R2dbcContentKeys(db, databases, manager, box))
    @Bean fun recordingStore(@Value("\${cx.telephony.recordings-dir}") directory: String, vault: ContentVault) = DiskRecordingStore(directory, vault)
    @Bean fun voiceSwitch(
        @Value("\${cx.telephony.nodes}") nodes: String, @Value("\${cx.telephony.esl-password}") password: String, @Value("\${cx.telephony.node-recordings-dir}") recordings: String,
        @Value("\${cx.telephony.music}") music: String, clock: Clock,
    ) = EslSwitch(nodes.split(';').filter { it.isNotBlank() }.map(NodeAddress::parse), password, recordings, music, clock)
    @Bean fun telephonyService(calls: CallRepository, config: TelecomConfigRepository, switch: EslSwitch, store: RecordingStore, clock: Clock) = TelephonyService(calls, config, switch, store, clock)
    @Bean fun callerJourney(calls: CallRepository, config: TelecomConfigRepository, desk: CallDesk, switch: EslSwitch, store: RecordingStore, settings: R2dbcSettingRepository, clock: Clock) =
        CallerJourney(calls, config, desk, switch, store, settings, clock)
    @Bean fun switchEvents(
        calls: CallRepository, config: TelecomConfigRepository, voices: VoiceDirectory, telephony: TelephonyService, desk: CallDesk, switch: EslSwitch, journey: CallerJourney, notices: Notices, tx: TenantTransaction,
        clock: Clock,
    ) = SwitchEvents(calls, config, voices, telephony, desk, switch, journey, notices, tx, clock)
    @Bean fun phoneService(
        calls: CallRepository, config: TelecomConfigRepository, telephony: TelephonyService, switch: EslSwitch, box: SecretBox, voices: VoiceDirectory, access: AccessService, tx: TenantTransaction, audit: AuditRecorder,
        clock: Clock, @Value("\${cx.telephony.ice-servers}") ice: List<String>, @Value("\${cx.telephony.turn-urls}") turn: List<String>,
        @Value("\${cx.telephony.turn-secret}") turnSecret: String,
    ) = PhoneService(calls, config, telephony, switch, box, voices, access, access, tx, audit, clock, ice.filter { it.isNotBlank() }, TurnServers(turn.filter { it.isNotBlank() }, turnSecret))
    @Bean fun telecomConfigService(
        config: TelecomConfigRepository, calls: CallRepository, telephony: TelephonyService, desk: CallDesk, switch: EslSwitch, box: SecretBox, voices: VoiceDirectory, access: AccessService, audit: AuditRecorder,
        clock: Clock, @Value("\${cx.telephony.allow-private-carriers}") allowPrivate: Boolean, store: RecordingStore, speech: SpeechMaker,
    ) = TelecomConfigService(config, calls, telephony, desk, switch, box, voices, access, audit, clock, allowPrivate, store, speech)
    @Bean fun voicemailService(calls: CallRepository, store: RecordingStore, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock) =
        VoicemailService(calls, store, institutions, access, audit, clock)
    @Bean fun speechMaker(
        web: WebClient.Builder, mapper: JsonMapper, @Value("\${cx.speech.google-url}") url: String, @Value("\${cx.speech.google-key}") key: String, @Value("\${cx.speech.voice}") voice: String,
    ): SpeechMaker = GoogleSpeech(ProviderHttp(web), mapper, url, key, voice)
    @Bean fun recordingRetention(calls: CallRepository, store: RecordingStore, voices: VoiceDirectory, settings: R2dbcSettingRepository, tx: TenantTransaction, clock: Clock) =
        RecordingRetention(calls, store, voices, settings, tx, clock)

    @Bean fun recordingSealer(calls: CallRepository, store: RecordingStore, vault: ContentVault, voices: VoiceDirectory, tx: TenantTransaction, clock: Clock) = RecordingSealer(calls, store, vault, voices, tx, clock)

    // ---- omnicanal ----
    @Bean fun contactDesk(catalog: CatalogRepository, desk: DeskRepository): ContactDesk = ContactDeskService(catalog, desk)
    /** Un proveedor nuevo es otro adaptador en esta lista. */
    @Bean fun channelAdapters(
        mapper: JsonMapper, clock: Clock, web: WebClient.Builder, @Value("\${cx.omnichannel.simulator}") simulator: Boolean, @Value("\${cx.public.url}") address: String, @Value("\${cx.omnichannel.meta-url}") meta: String,
        @Value("\${cx.omnichannel.twilio-url}") twilio: String, @Value("\${cx.omnichannel.insecure-mail}") insecureMail: Boolean, connected: ConnectedMail,
    ): ChannelAdapters {
        val graph = MetaGraph(ProviderHttp(web), mapper, meta)
        return ChannelAdapters(
            listOfNotNull(
                WebChatAdapter(), LinkVideoAdapter(), WhatsAppAdapter(graph), MetaInboxAdapter(graph, instagram = false), MetaInboxAdapter(graph, instagram = true), TwilioSmsAdapter(ProviderHttp(web), twilio, address),
                MailboxAdapter(insecureMail), ConnectedMailAdapter(connected), if (simulator) SimulatedAdapter(mapper, clock) else null,
            ),
        )
    }
    @Bean fun collector(
        channels: ChannelRepository, adapters: ChannelAdapters, directory: ChannelDirectory, intake: Intake, box: SecretBox, tx: TenantTransaction, clock: Clock, @Value("\${cx.omnichannel.mail-interval}") interval: Duration,
    ) = Collector(channels, adapters, directory, intake, box, tx, clock, interval)
    @Bean fun attachmentStore(@Value("\${cx.omnichannel.attachments-dir}") directory: String, vault: ContentVault) = DiskAttachmentStore(directory, vault)
    @Bean fun channelJournal(audit: AuditRecorder) = ChannelJournal(audit)
    @Bean fun channelConfigService(
        channels: ChannelRepository, adapters: ChannelAdapters, desk: ContactDesk, institutions: OrganizationService, box: SecretBox, access: AccessService, journal: ChannelJournal, clock: Clock,
    ) = ChannelConfigService(channels, adapters, desk, institutions, box, access, journal, clock)
    @Bean fun intake(
        channels: ChannelRepository, conversations: ConversationRepository, adapters: ChannelAdapters, directory: ChannelDirectory, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService,
        store: AttachmentStore, box: SecretBox, access: AccessService, journal: ChannelJournal, guard: FileGuard, listeners: List<SentListener>, tx: TenantTransaction, clock: Clock,
    ) = Intake(channels, conversations, adapters, directory, customers, settings, institutions, store, box, access, journal, guard, listeners, tx, clock)
    @Bean fun courier(
        channels: ChannelRepository, conversations: ConversationRepository, adapters: ChannelAdapters, directory: ChannelDirectory, intake: Intake, store: AttachmentStore, box: SecretBox, tx: TenantTransaction, clock: Clock,
    ) = Courier(channels, conversations, adapters, directory, intake, store, box, tx, clock)
    @Bean fun conversationCloser(conversations: ConversationRepository, events: EventPublisher, clock: Clock) = ConversationCloser(conversations, events, clock)
    @Bean fun keeper(
        channels: ChannelRepository, conversations: ConversationRepository, directory: ChannelDirectory, desk: ContactDesk, access: AccessService, institutions: OrganizationService, closer: ConversationCloser,
        store: AttachmentStore, tx: TenantTransaction, clock: Clock,
    ) = Keeper(channels, conversations, directory, desk, access, institutions, closer, store, tx, clock)
    @Bean fun conversationService(
        channels: ChannelRepository, conversations: ConversationRepository, adapters: ChannelAdapters, desk: ContactDesk, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService,
        closer: ConversationCloser, store: AttachmentStore, access: AccessService, journal: ChannelJournal, guard: FileGuard, clock: Clock,
    ) = ConversationService(channels, conversations, adapters, desk, customers, access, settings, settings, institutions, closer, store, access, journal, guard, clock)
    @Bean fun webChatService(
        channels: ChannelRepository, conversations: ConversationRepository, directory: ChannelDirectory, intake: Intake, store: AttachmentStore, settings: R2dbcSettingRepository, guard: FileGuard, tx: TenantTransaction, clock: Clock,
    ) = WebChatService(channels, conversations, directory, intake, store, settings, RateLimiter(clock), guard, tx, clock)

    // ---- tiempo real ----
    @Bean fun liveInbox(conversations: ConversationService) = LiveInbox(conversations)
    @Bean fun liveConversation(conversations: ConversationService) = LiveConversation(conversations)
    @Bean fun liveChannels(conversations: ConversationService) = LiveChannels(conversations)
    /** Se pide tarde: los repositorios avisan por aquí y las fuentes los usan. */
    @Bean fun liveHub(sources: ObjectProvider<LiveSource>) = LiveHub { sources.toList() }

    // ---- ingesta de datos ----
    @Bean fun spool(@Value("\${cx.ingestion.spool-dir}") directory: String, @Value("\${cx.ingestion.max-file-mb}") megabytes: Long) = Spool(Path.of(directory), megabytes * 1_048_576)
    @Bean fun fileTools(spool: Spool): FileTools = LocalFileTools(spool.maxBytes)
    @Bean fun malwareScanner(@Value("\${cx.ingestion.clamav}") address: String, spool: Spool): MalwareScanner = ClamAvScanner(address, spool)
    /** La misma clave del servidor que protege las troncales. */
    @Bean fun channelSecrets(box: SecretBox) = object : ChannelSecrets {
        override val ready get() = box.ready
        override fun seal(text: String, owner: UUID) = box.seal(text, owner)
        override fun open(sealed: ByteArray, owner: UUID) = box.open(sealed, owner)
    }
    @Bean fun intakeService(batches: BatchRepository, audit: AuditRecorder, spool: Spool, clock: Clock) = IntakeService(batches, audit, spool, clock)
    @Bean fun templateService(templates: TemplateRepository, files: FileTools, spool: Spool, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock) =
        TemplateService(templates, files, spool, institutions, access, access, audit, clock)
    @Bean fun batchService(
        batches: BatchRepository, templates: TemplateRepository, intake: IntakeService, spool: Spool, institutions: OrganizationService, locks: LockGuard, access: AccessService, tx: TenantTransaction, audit: AuditRecorder, clock: Clock,
    ) = BatchService(batches, templates, intake, spool, institutions, locks, access, tx, audit, clock)
    @Bean fun channelService(
        channels: IntakeChannelRepository, batches: BatchRepository, templates: TemplateRepository, directory: IngestionDirectory, intake: IntakeService, spool: Spool, secrets: ChannelSecrets, institutions: OrganizationService,
        access: AccessService, tx: TenantTransaction, audit: AuditRecorder, clock: Clock,
    ) = ChannelService(channels, batches, templates, directory, intake, spool, secrets, SshKeyCheck(), institutions, access, tx, audit, clock)
    @Bean fun batchWorker(
        batches: BatchRepository, templates: TemplateRepository, directory: IngestionDirectory, intake: IntakeService, files: FileTools, scanner: MalwareScanner, customers: Customers, operations: BankOperations, events: EventPublisher, audit: AuditRecorder,
        spool: Spool, tx: TenantTransaction, clock: Clock, @Value("\${cx.ingestion.max-rows}") maxRows: Int,
    ): BatchWorker {
        val log = LoggerFactory.getLogger(BatchWorker::class.java)
        return BatchWorker(batches, templates, directory, intake, files, scanner, customers, operations, events, audit, spool, tx, clock, maxRows) { log.error("batch step failed: {}", it.javaClass.name) }
    }
    @Bean fun sftpIntake(
        channels: ChannelService, spool: Spool, @Value("\${cx.ingestion.spool-dir}") directory: String, @Value("\${cx.ingestion.sftp-port}") port: Int, @Value("\${cx.ingestion.sftp-host-key}") hostKey: String,
    ) = SftpIntake(channels, Path.of(directory, "sftp"), Path.of(hostKey), port, spool.maxBytes)
    @Bean fun mailIntake(
        channels: ChannelService, repository: IntakeChannelRepository, directory: IngestionDirectory, secrets: ChannelSecrets, spool: Spool, tx: TenantTransaction, clock: Clock,
        @Value("\${cx.ingestion.mail-interval}") interval: Duration, @Value("\${cx.ingestion.insecure-mail}") insecure: Boolean,
    ) = MailIntake(channels, repository, directory, secrets, spool, tx, clock, interval, insecure)
    @Bean fun sftpPull(
        channels: ChannelService, repository: IntakeChannelRepository, directory: IngestionDirectory, secrets: ChannelSecrets, spool: Spool, tx: TenantTransaction, clock: Clock,
        @Value("\${cx.ingestion.pull-interval}") interval: Duration, @Value("\${cx.ingestion.allow-internal-sftp}") internal: Boolean,
    ) = SftpPull(channels, repository, directory, secrets, spool, tx, clock, interval, internal)

    // ---- portal bancario ----
    @Bean fun portalService(institutions: OrganizationService, members: MemberService, campaigns: List<AssignedCampaigns>, access: AccessService) = PortalService(institutions, members, campaigns, access)
}
