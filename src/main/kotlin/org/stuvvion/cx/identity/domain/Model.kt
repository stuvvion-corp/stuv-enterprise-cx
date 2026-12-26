package org.stuvvion.cx.identity.domain

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.identity.api.Permission

enum class MemberStatus { INVITED, ACTIVE, SUSPENDED }

data class Role(val id: UUID, val name: String, val description: String, val system: Boolean, val storedPermissions: Set<Permission>, val version: Long) {
    /** El rol Administrador tiene siempre el catálogo completo. */
    val permissions: Set<Permission> get() = if (system) Permission.entries.toSet() else storedPermissions
}

/** [companySubject]: su sujeto lo puso CX al entrar con el proveedor de su empresa; cuando entre con su cuenta STUVVION se cambia por el de esta. */
data class Member(
    val id: UUID, val email: String, val displayName: String, val subject: UUID?, val status: MemberStatus,
    val createdAt: Instant, val activatedAt: Instant?, val version: Long, val roles: List<Role>,
    /** Una clave de API, no una persona. */
    val machine: Boolean = false,
    /** Su sujeto lo puso CX porque entró con el proveedor de su empresa. */
    val companySubject: Boolean = false,
) {
    val permissions: Set<Permission> get() = roles.flatMapTo(mutableSetOf()) { it.permissions }
    /** Puede entrar por primera vez con su cuenta STUVVION. */
    val joinable: Boolean get() = status == MemberStatus.INVITED || (status == MemberStatus.ACTIVE && companySubject)
    val administrator: Boolean get() = roles.any { it.system }
}
