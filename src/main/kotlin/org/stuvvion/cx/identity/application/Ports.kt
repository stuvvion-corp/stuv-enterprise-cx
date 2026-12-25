package org.stuvvion.cx.identity.application

import java.util.UUID
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.Role

data class MemberFilter(val search: String? = null, val status: MemberStatus? = null, val roleId: UUID? = null)

interface MemberRepository {
    suspend fun find(tenantId: UUID, id: UUID): Member?
    suspend fun findBySubject(tenantId: UUID, subject: UUID): Member?
    suspend fun findByEmail(tenantId: UUID, email: String): Member?
    suspend fun page(tenantId: UUID, filter: MemberFilter, afterEmail: String?, limit: Int): List<Member>
    suspend fun othersWith(tenantId: UUID, permission: Permission, except: UUID): Int
    suspend fun peopleWith(tenantId: UUID, permission: Permission): List<PersonRef>
    suspend fun present(tenantId: UUID): Set<UUID>
    suspend fun insert(tenantId: UUID, member: Member)
    /** Guarda estado, nombre y sujeto. false si la versión ya no es la de [member]. */
    suspend fun update(tenantId: UUID, member: Member): Boolean
    suspend fun replaceRoles(tenantId: UUID, memberId: UUID, roleIds: Set<UUID>)
    suspend fun activeAdministrators(tenantId: UUID): Int
    /** Pone en fila los cambios que podrían dejar al tenant sin administrador. */
    suspend fun lockAdministration(tenantId: UUID)
}

interface RoleRepository {
    suspend fun all(tenantId: UUID): List<Role>
    suspend fun find(tenantId: UUID, id: UUID): Role?
    suspend fun insert(tenantId: UUID, role: Role)
    suspend fun update(tenantId: UUID, role: Role): Boolean
    suspend fun assignments(tenantId: UUID, id: UUID): Int
    suspend fun delete(tenantId: UUID, id: UUID)
}
