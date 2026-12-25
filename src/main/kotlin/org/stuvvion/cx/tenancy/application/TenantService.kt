package org.stuvvion.cx.tenancy.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Membership
import org.stuvvion.cx.identity.api.Memberships
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.SecondStepNeed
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
}

enum class AccessState { NOT_PROVISIONED, NOT_MEMBER, INVITED, SUSPENDED, ACTIVE }

/**
 * Lo primero que pide el cliente al entrar: decide qué pantalla mostrar. [secondStep]: ENROLL = debe activar la verificación en dos pasos; VERIFY = debe escribir un código.
 * [companyCode]: debe volver a entrar con el proveedor de su empresa, usando ese código de espacio. Mientras falte alguno de los dos, las demás peticiones se rechazan.
 */
data class Workspace(
    val state: AccessState, val canProvision: Boolean = false, val tenantName: String? = null,
    val memberId: UUID? = null, val email: String? = null, val displayName: String? = null, val permissions: List<String> = emptyList(),
    val secondStep: SecondStepNeed = SecondStepNeed.NONE, val companyCode: String? = null,
)

class TenantService(
    private val tenants: TenantRepository, private val memberships: Memberships, private val gate: AccessGate, private val profiles: ProfileDirectory,
    private val audit: AuditTrail, private val tx: TenantTransaction, private val clock: Clock, private val allowedOrganizations: Set<UUID>,
) {
    suspend fun workspace(caller: Caller): Workspace {
        val known = tx.inTenant(caller.tenantId) { tenants.find(caller.tenantId)?.let { it to memberships.standing(caller) } }
            ?: return Workspace(AccessState.NOT_PROVISIONED, canProvision = caller.owner && caller.tenantId in allowedOrganizations)
        val (tenant, standing) = known
        standing.actor?.let { a ->
            return Workspace(AccessState.ACTIVE, false, tenant.name, a.memberId, a.email, a.displayName, a.permissions.map(Permission::code).sorted(), standing.secondStep, standing.companyCode)
        }
        if (standing.membership == Membership.SUSPENDED) return Workspace(AccessState.SUSPENDED, tenantName = tenant.name)
        val email = profiles.profileOf(caller).email.trim().lowercase()
        val invited = tx.inTenant(caller.tenantId) { memberships.isInvited(caller.tenantId, email) }
        return Workspace(if (invited) AccessState.INVITED else AccessState.NOT_MEMBER, tenantName = tenant.name, email = email)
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
        if (caller.tenantId !in allowedOrganizations) throw ForbiddenOperationException("Tu organización no tiene STUV Enterprise CX habilitado.")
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
