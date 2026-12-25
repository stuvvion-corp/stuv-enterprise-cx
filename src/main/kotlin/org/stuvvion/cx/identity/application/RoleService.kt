package org.stuvvion.cx.identity.application

import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.domain.Role
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

class RoleService(private val roles: RoleRepository, private val changes: AccessChangeDesk, private val gate: AccessGate, private val audit: AuditTrail) {
    suspend fun all(caller: Caller): List<Role> = gate.allow(caller, Permission.ROLES_READ) { roles.all(caller.tenantId) }

    suspend fun create(caller: Caller, name: String, description: String, codes: Set<String>): Role = gate.allow(caller, Permission.ROLES_MANAGE) { actor ->
        val role = Role(UUID.randomUUID(), requiredText(name, "Nombre", 60), description(description), false, owned(actor, codes), 1)
        requireFreeName(caller, role)
        roles.insert(caller.tenantId, role)
        audit.record(actor.entry(caller, "role.created", "role", role.id, after = snapshot(role)))
        role
    }

    suspend fun update(caller: Caller, id: UUID, name: String, description: String, codes: Set<String>, version: Long): Submitted<Role> = gate.allow(caller, Permission.ROLES_MANAGE) { actor ->
        if (!changes.required()) return@allow Submitted(apply(caller, actor, id, name, description, codes, version), false)
        val before = editable(caller, actor, id)
        if (before.version != version) throw staleVersion()
        val content = AccessContent(name = requiredText(name, "Nombre", 60), description = description(description), permissions = owned(actor, codes).map { it.code }.toSet())
        requireFreeName(caller, before.copy(name = content.name))
        changes.propose(caller, actor, AccessChangeKind.ROLE, id, before.name, before.permissions.map { it.code }, content.permissions.toList(), content, version)
        Submitted(before, true)
    }

    /** Dentro de una transacción ya autorizada. */
    internal suspend fun apply(caller: Caller, actor: Actor, id: UUID, name: String, description: String, codes: Set<String>, version: Long): Role {
        val before = editable(caller, actor, id)
        val role = before.copy(name = requiredText(name, "Nombre", 60), description = description(description), storedPermissions = owned(actor, codes), version = version)
        requireFreeName(caller, role)
        if (!roles.update(caller.tenantId, role)) throw staleVersion()
        audit.record(actor.entry(caller, "role.updated", "role", id, snapshot(before), snapshot(role)))
        return role.copy(version = version + 1)
    }

    suspend fun delete(caller: Caller, id: UUID) = gate.allow(caller, Permission.ROLES_MANAGE) { actor ->
        val role = editable(caller, actor, id)
        val used = roles.assignments(caller.tenantId, id)
        if (used > 0) throw ConflictException("El rol está asignado a $used persona(s). Cámbiales el rol antes de eliminarlo.")
        roles.delete(caller.tenantId, id)
        audit.record(actor.entry(caller, "role.deleted", "role", id, before = snapshot(role)))
    }

    private suspend fun editable(caller: Caller, actor: Actor, id: UUID): Role {
        val role = roles.find(caller.tenantId, id) ?: throw NotFoundException("No existe ese rol.")
        if (role.system) throw ConflictException("El rol Administrador no se puede modificar.")
        if (!actor.permissions.containsAll(role.permissions)) throw ForbiddenOperationException("Ese rol tiene permisos que tú no tienes.")
        return role
    }

    private fun owned(actor: Actor, codes: Set<String>): Set<Permission> {
        if (codes.isEmpty()) throw InvalidInputException("Elige al menos un permiso.")
        val permissions = codes.mapTo(mutableSetOf()) { Permission.of(it) ?: throw InvalidInputException("No existe el permiso «${it.take(60)}».") }
        if (!actor.permissions.containsAll(permissions)) throw ForbiddenOperationException("No puedes conceder permisos que tú no tienes.")
        return permissions
    }

    private suspend fun requireFreeName(caller: Caller, role: Role) {
        if (roles.all(caller.tenantId).any { it.id != role.id && it.name.equals(role.name, ignoreCase = true) }) throw ConflictException("Ya existe un rol con ese nombre.")
    }

    private fun description(value: String) = if (value.isBlank()) "" else requiredText(value, "Descripción", 300)
    private fun snapshot(r: Role) = mapOf("name" to r.name, "description" to r.description, "permissions" to r.permissions.map { it.code }.sorted())
}
