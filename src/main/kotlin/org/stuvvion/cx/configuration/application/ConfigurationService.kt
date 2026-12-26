package org.stuvvion.cx.configuration.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.domain.ChangeStatus
import org.stuvvion.cx.configuration.domain.ConfigChange
import org.stuvvion.cx.configuration.domain.SettingKey
import org.stuvvion.cx.configuration.domain.SettingVersion
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

interface SettingRepository {
    /** Versión vigente de cada clave que se haya cambiado alguna vez. */
    suspend fun current(tenantId: UUID): List<SettingVersion>
    suspend fun history(tenantId: UUID, key: String): List<SettingVersion>
    suspend fun append(tenantId: UUID, version: SettingVersion)
}

interface ConfigChangeRepository {
    suspend fun find(tenantId: UUID, id: UUID): ConfigChange?
    suspend fun pending(tenantId: UUID): List<ConfigChange>
    suspend fun recent(tenantId: UUID, limit: Int): List<ConfigChange>
    suspend fun insert(tenantId: UUID, change: ConfigChange)
    /** false si la solicitud ya no está pendiente. */
    suspend fun decide(tenantId: UUID, change: ConfigChange): Boolean
    /** Pone en fila los cambios de configuración del tenant. */
    suspend fun lock(tenantId: UUID)
}

/** [version] 0 = valor por defecto, nunca cambiado. [pending] = propuesta que espera aprobación. */
data class Setting(val key: String, val description: String, val value: Any, val version: Int, val pending: ConfigChange? = null)

class ConfigurationService(
    private val repository: SettingRepository, private val changes: ConfigChangeRepository, private val directory: Directory,
    private val locks: Locks, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) : LockTarget {
    suspend fun all(caller: Caller): List<Setting> = gate.allow(caller, Permission.CONFIGURATION_READ) {
        val current = repository.current(caller.tenantId).associateBy { it.key }
        val pending = changes.pending(caller.tenantId).associateBy { it.key }
        SettingKey.entries.map { Setting(it.key, it.description, current[it.key]?.value ?: it.defaultValue, current[it.key]?.version ?: 0, pending[it.key]) }
    }

    suspend fun history(caller: Caller, key: String): List<SettingVersion> = gate.allow(caller, Permission.CONFIGURATION_READ) {
        repository.history(caller.tenantId, setting(key).key)
    }

    suspend fun changes(caller: Caller): List<ConfigChange> = gate.allow(caller, Permission.CONFIGURATION_READ) { changes.recent(caller.tenantId, 100) }

    suspend fun change(caller: Caller, key: String, value: Any?, expectedVersion: Int): Setting = gate.allow(caller, Permission.CONFIGURATION_MANAGE) { actor ->
        val setting = setting(key)
        submit(caller, actor, setting, setting.normalize(value), expectedVersion, null)
    }

    /** Revertir no borra nada: crea una versión nueva con el valor antiguo. */
    suspend fun restore(caller: Caller, key: String, version: Int, expectedVersion: Int): Setting = gate.allow(caller, Permission.CONFIGURATION_MANAGE) { actor ->
        val setting = setting(key)
        val old = if (version == 0) setting.defaultValue
        else repository.history(caller.tenantId, setting.key).find { it.version == version }?.value ?: throw NotFoundException("No existe esa versión.")
        submit(caller, actor, setting, setting.normalize(old), expectedVersion, version)
    }

    /** Quien propone no puede aprobar su propio cambio. */
    suspend fun approve(caller: Caller, id: UUID): ConfigChange = gate.allow(caller, Permission.CONFIGURATION_APPROVE) { actor ->
        changes.lock(caller.tenantId)
        val change = pendingChange(caller, id)
        if (change.requestedBy == actor.memberId) throw ForbiddenOperationException("No puedes aprobar tu propio cambio.")
        val setting = setting(change.key)
        requireOwnSecondStep(caller, actor, setting, change.value)
        write(caller, actor, setting, setting.normalize(change.value), change.baseVersion, change.restoredFrom, change.requestedByEmail, actor.email)
        decide(caller, actor, change, ChangeStatus.APPROVED, null)
    }

    suspend fun reject(caller: Caller, id: UUID, note: String): ConfigChange = gate.allow(caller, Permission.CONFIGURATION_APPROVE) { actor ->
        val change = pendingChange(caller, id)
        if (change.requestedBy == actor.memberId) throw ForbiddenOperationException("Tu propio cambio se retira, no se rechaza.")
        decide(caller, actor, change, ChangeStatus.REJECTED, requiredText(note, "Motivo", 300))
    }

    suspend fun withdraw(caller: Caller, id: UUID): ConfigChange = gate.allow(caller, Permission.CONFIGURATION_MANAGE) { actor ->
        val change = pendingChange(caller, id)
        if (change.requestedBy != actor.memberId) throw ForbiddenOperationException("Solo quien propuso el cambio puede retirarlo.")
        decide(caller, actor, change, ChangeStatus.WITHDRAWN, null)
    }

    private fun setting(key: String) = SettingKey.of(key) ?: throw NotFoundException("No existe esa configuración.")

    override val lockKind get() = LockKind.RESOURCE
    override val lockType get() = "setting"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.CONFIGURATION_MANAGE)
        return setting(id).let { Lockable(it.key, it.description.take(200)) }
    }

    private suspend fun pendingChange(caller: Caller, id: UUID): ConfigChange {
        val change = changes.find(caller.tenantId, id) ?: throw NotFoundException("No existe esa solicitud.")
        if (change.status != ChangeStatus.PENDING) throw ConflictException("La solicitud ya se resolvió.")
        return change
    }

    private suspend fun decide(caller: Caller, actor: Actor, change: ConfigChange, status: ChangeStatus, note: String?): ConfigChange {
        val decided = change.copy(status = status, decidedByEmail = actor.email, decidedAt = clock.instant(), note = note)
        if (!changes.decide(caller.tenantId, decided)) throw ConflictException("La solicitud ya se resolvió.")
        record(caller, actor, "setting.change_${status.name.lowercase()}", change.key, after = mapOf("value" to change.value, "requestedBy" to change.requestedByEmail, "note" to note))
        return decided
    }

    /** Quien lo exige lo tiene funcionando: así se sabe que el servidor puede guardarlo y nadie se deja fuera a sí mismo. */
    private suspend fun requireOwnSecondStep(caller: Caller, actor: Actor, key: SettingKey, value: Any) {
        if (key == SettingKey.SECOND_STEP && value != key.defaultValue && !directory.secondStepActive(caller.tenantId, actor.memberId)) throw ConflictException("Activa primero tu propia verificación en dos pasos.")
    }

    /** Aplica el cambio, o lo deja propuesto si el espacio exige aprobación. */
    private suspend fun submit(caller: Caller, actor: Actor, key: SettingKey, value: Any, expectedVersion: Int, restoredFrom: Int?): Setting {
        locks.requireFree(caller, actor, lockType, key.key)
        changes.lock(caller.tenantId)
        val current = repository.current(caller.tenantId).associateBy { it.key }
        val version = current[key.key]?.version ?: 0
        if (version != expectedVersion) throw staleVersion()
        val approval = current[SettingKey.APPROVAL_REQUIRED.key]?.value == true
        val enabling = key == SettingKey.APPROVAL_REQUIRED && value == true
        // Sin una segunda persona que apruebe, el espacio quedaría sin poder cambiar su configuración.
        if ((approval || enabling) && directory.othersWith(caller.tenantId, Permission.CONFIGURATION_APPROVE, actor.memberId) == 0) {
            throw ConflictException("Hace falta otra persona activa que pueda aprobar cambios. Dale ese permiso a alguien primero.")
        }
        requireOwnSecondStep(caller, actor, key, value)
        if (!approval) return write(caller, actor, key, value, expectedVersion, restoredFrom, actor.email, null)
        if (changes.pending(caller.tenantId).any { it.key == key.key }) throw ConflictException("Ya hay un cambio pendiente para esta configuración.")
        val change = ConfigChange(UUID.randomUUID(), key.key, value, expectedVersion, restoredFrom, ChangeStatus.PENDING, actor.memberId, actor.email, clock.instant())
        changes.insert(caller.tenantId, change)
        record(caller, actor, "setting.change_requested", key.key, after = mapOf("value" to value, "version" to expectedVersion))
        return Setting(key.key, key.description, current[key.key]?.value ?: key.defaultValue, version, change)
    }

    private suspend fun write(
        caller: Caller, actor: Actor, key: SettingKey, value: Any, expectedVersion: Int, restoredFrom: Int?, author: String, approver: String?,
    ): Setting {
        val current = repository.current(caller.tenantId).find { it.key == key.key }
        if ((current?.version ?: 0) != expectedVersion) throw ConflictException("La configuración cambió desde que se propuso. Vuelve a cargarla.")
        val next = SettingVersion(key.key, expectedVersion + 1, value, restoredFrom, author, clock.instant(), approver)
        repository.append(caller.tenantId, next)
        record(
            caller, actor, if (restoredFrom == null) "setting.changed" else "setting.restored", key.key,
            mapOf("value" to (current?.value ?: key.defaultValue), "version" to expectedVersion), mapOf("value" to value, "version" to next.version),
        )
        return Setting(key.key, key.description, value, next.version)
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, key: String, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "setting", key, before, after))
}
