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
import org.stuvvion.cx.contactcenter.application.CatalogRepository
import org.stuvvion.cx.contactcenter.application.CatalogService
import org.stuvvion.cx.contactcenter.application.ContactCampaignRepository
import org.stuvvion.cx.contactcenter.application.ContactCampaignService
import org.stuvvion.cx.contactcenter.application.ContactJournal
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
import org.stuvvion.cx.organization.application.OrganizationRepository
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.shared.adapter.CallerArgumentResolver
import org.stuvvion.cx.shared.application.ProfileDirectory
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.tenancy.application.TenantRepository
import org.stuvvion.cx.tenancy.application.TenantService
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
        campaigns: ContactCampaignRepository, catalog: CatalogRepository, desk: DeskRepository, customers: Customers, institutions: OrganizationService, access: AccessService, journal: ContactJournal, clock: Clock,
    ) = ContactCampaignService(campaigns, catalog, desk, customers, institutions, access, journal, clock)
    @Bean fun deskService(
        desk: DeskRepository, campaigns: ContactCampaignRepository, catalog: CatalogRepository, customers: Customers, settings: R2dbcSettingRepository, institutions: OrganizationService,
        access: AccessService, journal: ContactJournal, events: EventPublisher, clock: Clock,
    ) = DeskService(desk, campaigns, catalog, customers, settings, institutions, access, journal, events, clock)
    @Bean fun supervisionService(
        supervision: SupervisionRepository, desk: DeskRepository, service: DeskService, catalog: CatalogRepository, customers: Customers, settings: R2dbcSettingRepository,
        institutions: OrganizationService, access: AccessService, journal: ContactJournal, clock: Clock,
    ) = SupervisionService(supervision, desk, service, catalog, customers, settings, institutions, access, journal, clock)
}
