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

data class Member(
    val id: UUID, val email: String, val displayName: String, val subject: UUID?, val status: MemberStatus,
    val createdAt: Instant, val activatedAt: Instant?, val version: Long, val roles: List<Role>,
    /** Una clave de API, no una persona. */
    val machine: Boolean = false,
) {
    val permissions: Set<Permission> get() = roles.flatMapTo(mutableSetOf()) { it.permissions }
    val administrator: Boolean get() = roles.any { it.system }
}
