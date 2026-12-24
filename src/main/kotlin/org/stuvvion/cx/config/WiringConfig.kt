package org.stuvvion.cx.config

import java.math.BigDecimal
import java.time.Clock
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.reactive.config.WebFluxConfigurer
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer
import org.stuvvion.cx.audit.application.AuditRecorder
import org.stuvvion.cx.audit.application.AuditRepository
import org.stuvvion.cx.audit.application.AuditService
import org.stuvvion.cx.configuration.adapter.R2dbcSettingRepository
import org.stuvvion.cx.configuration.application.ConfigChangeRepository
import org.stuvvion.cx.configuration.application.ConfigurationService
import org.stuvvion.cx.contactcenter.application.CallDeskService
import org.stuvvion.cx.contactcenter.application.CatalogRepository
import org.stuvvion.cx.contactcenter.application.CatalogService
import org.stuvvion.cx.contactcenter.application.ContactCampaignRepository
import org.stuvvion.cx.contactcenter.application.ContactCampaignService
import org.stuvvion.cx.contactcenter.application.ContactJournal
import org.stuvvion.cx.contactcenter.application.ContactPicker
import org.stuvvion.cx.contactcenter.application.DeskRepository
import org.stuvvion.cx.contactcenter.application.DeskService
import org.stuvvion.cx.contactcenter.application.SupervisionRepository
import org.stuvvion.cx.contactcenter.application.SupervisionService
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
import org.stuvvion.cx.growth.application.ActivityRepository
import org.stuvvion.cx.growth.application.ActivityService
import org.stuvvion.cx.growth.application.CampaignRepository
import org.stuvvion.cx.growth.application.CampaignService
import org.stuvvion.cx.growth.application.GrowthJournal
import org.stuvvion.cx.growth.application.HistoryRepository
import org.stuvvion.cx.growth.application.LeadRepository
import org.stuvvion.cx.growth.application.LeadService
import org.stuvvion.cx.growth.application.SalesRepository
import org.stuvvion.cx.growth.application.SalesService
import org.stuvvion.cx.growth.application.SummaryRepository
import org.stuvvion.cx.growth.application.SummaryService
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.identity.application.MemberRepository
import org.stuvvion.cx.identity.application.MemberService
import org.stuvvion.cx.identity.application.RoleRepository
import org.stuvvion.cx.identity.application.RoleService
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.operations.application.QueueService
import org.stuvvion.cx.operations.application.TaskService
import org.stuvvion.cx.operations.application.WorkItemRepository
import org.stuvvion.cx.operations.application.WorkQueueRepository
import org.stuvvion.cx.organization.application.OrganizationRepository
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.shared.adapter.CallerArgumentResolver
import org.stuvvion.cx.shared.application.ProfileDirectory
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.telecom.adapter.AesSecretBox
import org.stuvvion.cx.telecom.adapter.DiskRecordingStore
import org.stuvvion.cx.telecom.adapter.EslSwitch
import org.stuvvion.cx.telecom.adapter.NodeAddress
import org.stuvvion.cx.telecom.api.CallDesk
import org.stuvvion.cx.telecom.api.Telephony
import org.stuvvion.cx.telecom.application.CallRepository
import org.stuvvion.cx.telecom.application.PhoneService
import org.stuvvion.cx.telecom.application.RecordingRetention
import org.stuvvion.cx.telecom.application.RecordingStore
import org.stuvvion.cx.telecom.application.SecretBox
import org.stuvvion.cx.telecom.application.SwitchEvents
import org.stuvvion.cx.telecom.application.TelecomConfigRepository
import org.stuvvion.cx.telecom.application.TelecomConfigService
import org.stuvvion.cx.telecom.application.TelephonyService
import org.stuvvion.cx.telecom.application.VoiceDirectory
import org.stuvvion.cx.tenancy.application.TenantRepository
import org.stuvvion.cx.tenancy.application.TenantService
import org.stuvvion.cx.workflow.application.RunRepository
import org.stuvvion.cx.workflow.application.RunService
import org.stuvvion.cx.workflow.application.WorkflowRepository
import org.stuvvion.cx.workflow.application.WorkflowRunner
import org.stuvvion.cx.workflow.application.WorkflowService
import org.stuvvion.cx.workflow.application.WorkflowStarter
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.ToStringSerializer

/** La aplicación no conoce Spring: aquí se arma. */
@Configuration
class WiringConfig(private val callers: CallerArgumentResolver) : WebFluxConfigurer {
    override fun configureArgumentResolvers(configurer: ArgumentResolverConfigurer) = configurer.addCustomResolver(callers)

    /** Los importes viajan como texto: un cliente que los lea como coma flotante perdería centavos. */
    @Bean fun moneyAsText() = JsonMapperBuilderCustomizer { it.addModule(SimpleModule().addSerializer(BigDecimal::class.java, ToStringSerializer.instance)) }

    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun auditRecorder(repository: AuditRepository, clock: Clock) = AuditRecorder(repository, clock)
    @Bean fun accessService(members: MemberRepository, roles: RoleRepository, audit: AuditRecorder, tx: TenantTransaction, clock: Clock) =
        AccessService(members, roles, audit, tx, clock)
    @Bean fun auditService(repository: AuditRepository, access: AccessService, recorder: AuditRecorder) = AuditService(repository, access, recorder)
    @Bean fun memberService(
        members: MemberRepository, roles: RoleRepository, policy: R2dbcSettingRepository, profiles: ProfileDirectory,
        access: AccessService, audit: AuditRecorder, tx: TenantTransaction, clock: Clock,
    ) = MemberService(members, roles, policy, profiles, access, audit, tx, clock)
    @Bean fun roleService(roles: RoleRepository, access: AccessService, audit: AuditRecorder) = RoleService(roles, access, audit)
    @Bean fun configurationService(settings: R2dbcSettingRepository, changes: ConfigChangeRepository, access: AccessService, audit: AuditRecorder, clock: Clock) =
        ConfigurationService(settings, changes, access, access, audit, clock)
    @Bean fun organizationService(repository: OrganizationRepository, access: AccessService, audit: AuditRecorder) = OrganizationService(repository, access, access, audit)
    @Bean fun tenantService(
        tenants: TenantRepository, access: AccessService, profiles: ProfileDirectory, audit: AuditRecorder, tx: TenantTransaction, clock: Clock,
        @Value("\${cx.provisioning.allowed-organizations:}") allowed: List<String>,
    ) = TenantService(tenants, access, access, profiles, audit, tx, clock, allowed.filter { it.isNotBlank() }.map { UUID.fromString(it.trim()) }.toSet())

    // ---- eventos ----
    @Bean fun eventPublisher(repository: EventRepository, clock: Clock) = OutboxPublisher(repository, clock)
    @Bean fun eventDispatcher(repository: EventRepository, consumers: List<EventConsumer>, tx: TenantTransaction, clock: Clock) = EventDispatcher(repository, consumers, tx, clock)
    @Bean fun failedEventService(repository: EventRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = FailedEventService(repository, access, audit, clock)

    // ---- clientes ----
    @Bean fun customerService(
        customers: CustomerRepository, matches: MatchRepository, segments: SegmentRepository, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock,
    ) = CustomerService(customers, matches, segments, institutions, access, audit, clock)
    @Bean fun timelineConsumer(customers: CustomerRepository) = TimelineConsumer(customers)

    // ---- growth ----
    @Bean fun growthJournal(audit: AuditRecorder, history: HistoryRepository, events: EventPublisher, clock: Clock) = GrowthJournal(audit, history, events, clock)
    @Bean fun campaignService(campaigns: CampaignRepository, institutions: OrganizationService, access: AccessService, journal: GrowthJournal) = CampaignService(campaigns, institutions, access, journal)
    @Bean fun salesService(sales: SalesRepository, customers: Customers, institutions: OrganizationService, access: AccessService, journal: GrowthJournal, clock: Clock) =
        SalesService(sales, customers, institutions, access, journal, clock)
    @Bean fun leadService(
        leads: LeadRepository, campaigns: CampaignRepository, sales: SalesService, customers: Customers, settings: R2dbcSettingRepository,
        institutions: OrganizationService, access: AccessService, journal: GrowthJournal, clock: Clock,
    ) = LeadService(leads, campaigns, sales, customers, settings, institutions, access, journal, clock)
    @Bean fun activityService(
        activities: ActivityRepository, leads: LeadRepository, sales: SalesRepository, customers: Customers, institutions: OrganizationService, access: AccessService, journal: GrowthJournal, clock: Clock,
    ) = ActivityService(activities, leads, sales, customers, institutions, access, journal, clock)
    @Bean fun summaryService(repository: SummaryRepository, settings: R2dbcSettingRepository, institutions: OrganizationService, access: AccessService, clock: Clock) =
        SummaryService(repository, settings, institutions, access, clock)

    // ---- contact center ----
    @Bean fun contactJournal(audit: AuditRecorder, catalog: CatalogRepository, clock: Clock) = ContactJournal(audit, catalog, clock)
    @Bean fun catalogService(catalog: CatalogRepository, desk: DeskRepository, access: AccessService, journal: ContactJournal) = CatalogService(catalog, desk, access, access, journal)
    @Bean fun contactCampaignService(
        campaigns: ContactCampaignRepository, catalog: CatalogRepository, desk: DeskRepository, customers: Customers, institutions: OrganizationService, access: AccessService, journal: ContactJournal,
        telephony: Telephony, clock: Clock,
    ) = ContactCampaignService(campaigns, catalog, desk, customers, institutions, access, journal, telephony, clock)
    @Bean fun deskService(
        desk: DeskRepository, campaigns: ContactCampaignRepository, catalog: CatalogRepository, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService,
        access: AccessService, journal: ContactJournal, events: EventPublisher, picker: ContactPicker, telephony: Telephony, clock: Clock,
    ) = DeskService(desk, campaigns, catalog, customers, settings, institutions, access, journal, events, picker, telephony, clock)
    @Bean fun supervisionService(
        supervision: SupervisionRepository, desk: DeskRepository, service: DeskService, catalog: CatalogRepository, customers: Customers, settings: R2dbcSettingRepository,
        institutions: OrganizationService, access: AccessService, journal: ContactJournal, telephony: Telephony, clock: Clock,
    ) = SupervisionService(supervision, desk, service, catalog, customers, settings, institutions, access, journal, telephony, clock)
    @Bean fun contactPicker(desk: DeskRepository, customers: Customers) = ContactPicker(desk, customers)
    @Bean fun callDesk(desk: DeskRepository, campaigns: ContactCampaignRepository, picker: ContactPicker, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService, telephony: Telephony, clock: Clock) =
        CallDeskService(desk, campaigns, picker, customers, settings, institutions, telephony, clock)

    // ---- operaciones ----
    @Bean fun workQueueService(queues: WorkQueueRepository, access: AccessService, audit: AuditRecorder, clock: Clock) = QueueService(queues, access, access, audit, clock)
    @Bean fun taskService(
        items: WorkItemRepository, queues: WorkQueueRepository, customers: Customers, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, audit: AuditRecorder,
        events: EventPublisher, tx: TenantTransaction, clock: Clock,
    ) = TaskService(items, queues, customers, institutions, access, settings, access, audit, events, tx, clock)

    // ---- workflow ----
    @Bean fun workflowStarter(workflows: WorkflowRepository, runs: RunRepository, clock: Clock) = WorkflowStarter(workflows, runs, clock)
    @Bean fun workflowRunner(workflows: WorkflowRepository, runs: RunRepository, tasks: Tasks, events: EventPublisher, tx: TenantTransaction, clock: Clock) = WorkflowRunner(workflows, runs, tasks, events, tx, clock)
    @Bean fun workflowService(
        workflows: WorkflowRepository, starter: WorkflowStarter, tasks: Tasks, customers: Customers, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService,
        audit: AuditRecorder, clock: Clock,
    ) = WorkflowService(workflows, starter, tasks, customers, institutions, access, settings, access, audit, clock)
    @Bean fun runService(workflows: WorkflowRepository, runs: RunRepository, tasks: Tasks, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock) =
        RunService(workflows, runs, tasks, institutions, access, audit, clock)

    // ---- telefonía ----
    @Bean fun secretBox(@Value("\${cx.telephony.key}") key: String): SecretBox = AesSecretBox(key)
    @Bean fun recordingStore(@Value("\${cx.telephony.recordings-dir}") directory: String): RecordingStore = DiskRecordingStore(directory)
    @Bean fun voiceSwitch(
        @Value("\${cx.telephony.nodes}") nodes: String, @Value("\${cx.telephony.esl-password}") password: String, @Value("\${cx.telephony.node-recordings-dir}") recordings: String,
        @Value("\${cx.telephony.music}") music: String, clock: Clock,
    ) = EslSwitch(nodes.split(';').filter { it.isNotBlank() }.map(NodeAddress::parse), password, recordings, music, clock)
    @Bean fun telephonyService(calls: CallRepository, config: TelecomConfigRepository, switch: EslSwitch, store: RecordingStore, clock: Clock) = TelephonyService(calls, config, switch, store, clock)
    @Bean fun switchEvents(
        calls: CallRepository, config: TelecomConfigRepository, voices: VoiceDirectory, telephony: TelephonyService, desk: CallDesk, switch: EslSwitch, tx: TenantTransaction, clock: Clock,
    ) = SwitchEvents(calls, config, voices, telephony, desk, switch, tx, clock)
    @Bean fun phoneService(
        calls: CallRepository, config: TelecomConfigRepository, telephony: TelephonyService, switch: EslSwitch, box: SecretBox, voices: VoiceDirectory, access: AccessService, tx: TenantTransaction, audit: AuditRecorder,
        clock: Clock, @Value("\${cx.telephony.ice-servers}") ice: List<String>,
    ) = PhoneService(calls, config, telephony, switch, box, voices, access, access, tx, audit, clock, ice.filter { it.isNotBlank() })
    @Bean fun telecomConfigService(
        config: TelecomConfigRepository, calls: CallRepository, telephony: TelephonyService, desk: CallDesk, switch: EslSwitch, box: SecretBox, voices: VoiceDirectory, access: AccessService, audit: AuditRecorder,
        clock: Clock, @Value("\${cx.telephony.allow-private-carriers}") allowPrivate: Boolean,
    ) = TelecomConfigService(config, calls, telephony, desk, switch, box, voices, access, audit, clock, allowPrivate)
    @Bean fun recordingRetention(calls: CallRepository, store: RecordingStore, voices: VoiceDirectory, settings: R2dbcSettingRepository, tx: TenantTransaction, clock: Clock) =
        RecordingRetention(calls, store, voices, settings, tx, clock)
}
