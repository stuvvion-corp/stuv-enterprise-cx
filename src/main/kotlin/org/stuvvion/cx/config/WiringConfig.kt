package org.stuvvion.cx.config

import java.time.Clock
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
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

/** La aplicación no conoce Spring: aquí se arma. */
@Configuration
class WiringConfig(private val callers: CallerArgumentResolver) : WebFluxConfigurer {
    override fun configureArgumentResolvers(configurer: ArgumentResolverConfigurer) = configurer.addCustomResolver(callers)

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
}
