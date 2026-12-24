package org.stuvvion.cx.configuration.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.domain.SettingKey
import org.stuvvion.cx.configuration.domain.SettingVersion
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

interface SettingRepository {
    /** Versión vigente de cada clave que se haya cambiado alguna vez. */
    suspend fun current(tenantId: UUID): List<SettingVersion>
    suspend fun history(tenantId: UUID, key: String): List<SettingVersion>
    suspend fun append(tenantId: UUID, version: SettingVersion)
}

/** [version] 0 = valor por defecto, nunca cambiado. */
data class Setting(val key: String, val description: String, val value: Any, val version: Int)

class ConfigurationService(private val repository: SettingRepository, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock) {
    suspend fun all(caller: Caller): List<Setting> = gate.allow(caller, Permission.CONFIGURATION_READ) {
        val current = repository.current(caller.tenantId).associateBy { it.key }
        SettingKey.entries.map { Setting(it.key, it.description, current[it.key]?.value ?: it.defaultValue, current[it.key]?.version ?: 0) }
    }

    suspend fun history(caller: Caller, key: String): List<SettingVersion> = gate.allow(caller, Permission.CONFIGURATION_READ) {
        repository.history(caller.tenantId, setting(key).key)
    }

    suspend fun change(caller: Caller, key: String, value: Any?, expectedVersion: Int): Setting = gate.allow(caller, Permission.CONFIGURATION_MANAGE) { actor ->
        val setting = setting(key)
        write(caller, actor, setting, setting.normalize(value), expectedVersion, null)
    }

    /** Revertir no borra nada: crea una versión nueva con el valor antiguo. */
    suspend fun restore(caller: Caller, key: String, version: Int, expectedVersion: Int): Setting = gate.allow(caller, Permission.CONFIGURATION_MANAGE) { actor ->
        val setting = setting(key)
        val old = if (version == 0) setting.defaultValue
        else repository.history(caller.tenantId, setting.key).find { it.version == version }?.value ?: throw NotFoundException("No existe esa versión.")
        write(caller, actor, setting, setting.normalize(old), expectedVersion, version)
    }

    private fun setting(key: String) = SettingKey.of(key) ?: throw NotFoundException("No existe esa configuración.")

    private suspend fun write(caller: Caller, actor: Actor, key: SettingKey, value: Any, expectedVersion: Int, restoredFrom: Int?): Setting {
        val current = repository.current(caller.tenantId).find { it.key == key.key }
        if ((current?.version ?: 0) != expectedVersion) throw staleVersion()
        val next = SettingVersion(key.key, expectedVersion + 1, value, restoredFrom, actor.email, clock.instant())
        repository.append(caller.tenantId, next)
        audit.record(
            AuditEntry(
                caller.tenantId, actor.memberId, actor.email, caller.correlationId, if (restoredFrom == null) "setting.changed" else "setting.restored",
                "setting", key.key, mapOf("value" to (current?.value ?: key.defaultValue), "version" to expectedVersion), mapOf("value" to value, "version" to next.version),
            ),
        )
        return Setting(key.key, key.description, value, next.version)
    }
}
