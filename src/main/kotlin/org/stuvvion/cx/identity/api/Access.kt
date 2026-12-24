package org.stuvvion.cx.identity.api

import java.util.UUID
import org.stuvvion.cx.shared.application.Profile
import org.stuvvion.cx.shared.domain.Caller

/** Catálogo de permisos. El código es el que se guarda en los roles: no cambiarlo sin migrar. */
enum class Permission(val code: String, val description: String) {
    MEMBERS_READ("members.read", "Ver las personas y sus roles"),
    MEMBERS_MANAGE("members.manage", "Invitar, suspender y asignar roles a personas"),
    ROLES_READ("roles.read", "Ver los roles y sus permisos"),
    ROLES_MANAGE("roles.manage", "Crear, editar y eliminar roles"),
    ORGANIZATION_READ("organization.read", "Ver la estructura y las instituciones"),
    ORGANIZATION_MANAGE("organization.manage", "Editar la estructura, los equipos y las instituciones"),
    CONFIGURATION_READ("configuration.read", "Ver la configuración y su historial"),
    CONFIGURATION_MANAGE("configuration.manage", "Cambiar y revertir la configuración"),
    CONFIGURATION_APPROVE("configuration.approve", "Aprobar o rechazar cambios de configuración de otras personas"),
    AUDIT_READ("audit.read", "Consultar la auditoría");

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: String): Permission? = byCode[code]
    }
}

/** Persona activa en CX, con sus permisos vigentes en esta transacción. */
data class Actor(val memberId: UUID, val email: String, val displayName: String, val permissions: Set<Permission>)

/** Puerta de toda operación: abre la transacción del tenant, comprueba a la persona y su permiso y ejecuta. */
interface AccessGate {
    suspend fun <T> allow(caller: Caller, permission: Permission, action: suspend (Actor) -> T): T
}

enum class Membership { NONE, INVITED, ACTIVE, SUSPENDED }

/** [actor] solo existe cuando la persona está activa. */
data class Standing(val membership: Membership, val actor: Actor? = null)

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Directory {
    /** Personas activas, distintas de [except], que tienen [permission]. */
    suspend fun othersWith(tenantId: UUID, permission: Permission, except: UUID): Int
    /** La persona existe y no está suspendida. */
    suspend fun canLead(tenantId: UUID, memberId: UUID): Boolean
}

/** Para el contexto de tenants. Se llama dentro de su transacción. */
interface Memberships {
    suspend fun standing(caller: Caller): Standing
    suspend fun isInvited(tenantId: UUID, email: String): Boolean
    suspend fun enrollFirstAdministrator(caller: Caller, profile: Profile): Actor
}
