package org.stuvvion.cx.tenancy.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Membership
import org.stuvvion.cx.identity.api.Memberships
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.SecondStepNeed
import org.stuvvion.cx.identity.api.Standing
import org.stuvvion.cx.shared.application.ProfileDirectory
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.tenancy.domain.Tenant

interface TenantRepository {
    suspend fun find(id: UUID): Tenant?
    suspend fun insert(tenant: Tenant)
    suspend fun rename(id: UUID, name: String)
    /** ¿La organización fue autorizada desde la aplicación? Dentro de su propia transacción. */
    suspend fun authorized(id: UUID): Boolean
    suspend fun authorizations(): List<AuthorizedOrganization>
    suspend fun authorize(id: UUID, name: String, by: String, allowed: Boolean)
}

enum class AccessState { NOT_PROVISIONED, NOT_MEMBER, INVITED, SUSPENDED, ACTIVE }

/** Empresa que puede crear su espacio. [provisionedAt] null = todavía no lo ha hecho. */
data class AuthorizedOrganization(val id: UUID, val name: String, val by: String, val at: Instant, val revokedAt: Instant?, val provisionedAt: Instant?)

/**
 * Lo primero que pide el cliente al entrar: decide qué pantalla mostrar. [secondStep]: ENROLL = debe activar la verificación en dos pasos; VERIFY = debe escribir un código.
 * [companyCode]: debe volver a entrar con el proveedor de su empresa, usando ese código de espacio. Mientras falte alguno de los dos, las demás peticiones se rechazan.
 */
data class Workspace(
    val state: AccessState, val canProvision: Boolean = false, val tenantName: String? = null,
    val memberId: UUID? = null, val email: String? = null, val displayName: String? = null, val permissions: List<String> = emptyList(),
    val secondStep: SecondStepNeed = SecondStepNeed.NONE, val companyCode: String? = null,
    val locale: String? = null, val timezone: String? = null,
    /** Es la organización que opera CX: puede autorizar a otras empresas. */
    val operator: Boolean = false,
)

class TenantService(
    private val tenants: TenantRepository, private val memberships: Memberships, private val gate: AccessGate, private val profiles: ProfileDirectory,
    private val audit: AuditTrail, private val tx: TenantTransaction, private val clock: Clock, private val region: RegionalPolicy, private val allowedOrganizations: Set<UUID>, private val operator: UUID?,
) {
    suspend fun workspace(caller: Caller): Workspace {
        val known = tx.inTenant(caller.tenantId) { tenants.find(caller.tenantId)?.let { Known(it, memberships.standing(caller), region.locale(), region.timezone()) } }
            ?: return Workspace(AccessState.NOT_PROVISIONED, canProvision = caller.owner && allowed(caller.tenantId))
        val (tenant, standing, locale, timezone) = known
        standing.actor?.let { a ->
            return Workspace(AccessState.ACTIVE, false, tenant.name, a.memberId, a.email, a.displayName, a.permissions.map(Permission::code).sorted(), standing.secondStep, standing.companyCode, locale, timezone, caller.tenantId == operator)
        }
        if (standing.membership == Membership.SUSPENDED) return Workspace(AccessState.SUSPENDED, tenantName = tenant.name)
        val email = profiles.profileOf(caller).email.trim().lowercase()
        val invited = tx.inTenant(caller.tenantId) { memberships.isInvited(caller.tenantId, email) }
        return Workspace(if (invited) AccessState.INVITED else AccessState.NOT_MEMBER, tenantName = tenant.name, email = email)
    }

    private data class Known(val tenant: Tenant, val standing: Standing, val locale: String, val timezone: String)

    private suspend fun allowed(id: UUID) = id == operator || id in allowedOrganizations || tx.inTenant(id) { tenants.authorized(id) }

    // ---- empresas autorizadas ----
    suspend fun organizations(caller: Caller): List<AuthorizedOrganization> = operating(caller) { tenants.authorizations() }

    /** Quitar la autorización impide crear el espacio; no toca uno que ya existe. */
    suspend fun authorize(caller: Caller, id: UUID, name: String, allowed: Boolean): List<AuthorizedOrganization> = operating(caller) { actor ->
        val label = requiredText(name, "Nombre", 120)
        tenants.authorize(id, label, actor.email, allowed)
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, if (allowed) "organization.authorized" else "organization.revoked", "organization", id.toString(), after = mapOf("name" to label)))
        tenants.authorizations()
    }

    private suspend fun <T> operating(caller: Caller, action: suspend (Actor) -> T): T = gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
        if (operator == null || caller.tenantId != operator) throw ForbiddenOperationException("Solo la organización que opera STUV Enterprise CX autoriza a otras empresas.")
        action(actor)
    }

    suspend fun rename(caller: Caller, name: String): Workspace {
        gate.allow(caller, Permission.ORGANIZATION_MANAGE) { actor ->
            val before = tenants.find(caller.tenantId) ?: throw NotFoundException("No existe ese espacio.")
            val after = requiredText(name, "Nombre")
            tenants.rename(caller.tenantId, after)
            audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "tenant.renamed", "tenant", caller.tenantId.toString(), mapOf("name" to before.name), mapOf("name" to after)))
        }
        return workspace(caller)
    }

    /** La persona propietaria de una organización habilitada crea su espacio y queda como primera administradora. */
    suspend fun provision(caller: Caller): Workspace {
        if (!caller.owner) throw ForbiddenOperationException("Solo la persona propietaria de la organización puede crear el espacio.")
        if (!allowed(caller.tenantId)) throw ForbiddenOperationException("Tu organización no tiene STUV Enterprise CX habilitado.")
        val profile = profiles.profileOf(caller)
        if (!profile.emailVerified) throw ForbiddenOperationException("Verifica tu correo en tu cuenta STUVVION antes de continuar.")
        tx.inTenant(caller.tenantId) {
            if (tenants.find(caller.tenantId) != null) throw ConflictException("El espacio ya existe.")
            val tenant = Tenant(caller.tenantId, profile.organizationName, clock.instant())
            tenants.insert(tenant)
            val admin = memberships.enrollFirstAdministrator(caller, profile)
            audit.record(AuditEntry(caller.tenantId, admin.memberId, admin.email, caller.correlationId, "tenant.provisioned", "tenant", caller.tenantId.toString(), after = mapOf("name" to tenant.name)))
        }
        return workspace(caller)
    }
}
