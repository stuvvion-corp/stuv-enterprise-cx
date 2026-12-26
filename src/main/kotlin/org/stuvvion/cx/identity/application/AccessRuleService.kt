package org.stuvvion.cx.identity.application

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.domain.AccessRule
import org.stuvvion.cx.identity.domain.AccessRulePlan
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** Reglas por atributos: desde dónde, cuándo y cómo se puede usar un permiso. Restringen lo que ya dan los roles. */
class AccessRuleService(private val security: AccessSecurityRepository, private val roles: RoleRepository, private val access: AccessService, private val audit: AuditTrail, private val clock: Clock) {
    suspend fun all(caller: Caller): List<AccessRule> = access.allow(caller, Permission.SECURITY_READ) { security.rules(caller.tenantId) }

    suspend fun versions(caller: Caller, id: UUID): List<ConfigVersion> = access.allow(caller, Permission.SECURITY_READ) { security.ruleVersions(caller.tenantId, id) }

    suspend fun create(caller: Caller, name: String, plan: AccessRulePlan, active: Boolean): AccessRule = access.allow(caller, Permission.SECURITY_MANAGE) { actor ->
        if (security.rules(caller.tenantId).size >= MAX) throw ConflictException("Máximo $MAX reglas.")
        val rule = usable(caller, AccessRule(UUID.randomUUID(), name, plan, active, 1))
        security.insert(caller.tenantId, rule, actor.email, clock.instant())
        audit.record(actor.entry(caller, "access_rule.created", "access_rule", rule.id, after = snapshot(rule)))
        rule
    }

    suspend fun update(caller: Caller, id: UUID, name: String, plan: AccessRulePlan, active: Boolean, version: Long): AccessRule = access.allow(caller, Permission.SECURITY_MANAGE) { actor ->
        val before = security.rules(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa regla.")
        val after = usable(caller, AccessRule(id, name, plan, active, version))
        if (!security.update(caller.tenantId, after, actor.email, clock.instant())) throw staleVersion()
        audit.record(actor.entry(caller, "access_rule.updated", "access_rule", id, snapshot(before), snapshot(after)))
        after.copy(version = version + 1)
    }

    private suspend fun usable(caller: Caller, rule: AccessRule): AccessRule {
        val checked = rule.checked()
        val known = roles.all(caller.tenantId).map { it.id }.toSet()
        if (!known.containsAll(checked.plan.roles)) throw InvalidInputException("Alguno de los roles no existe.")
        if (!access.survives(caller, checked)) throw ConflictException("Con esta regla perderías ahora mismo el permiso para corregirla.")
        return checked
    }

    private fun snapshot(r: AccessRule) = mapOf(
        "name" to r.name, "active" to r.active, "permissions" to r.plan.permissions.sorted(), "roles" to r.plan.roles.map { it.toString() }, "networks" to r.plan.networks, "days" to r.plan.days.sorted(),
        "from" to r.plan.from, "to" to r.plan.to, "secondStepMinutes" to r.plan.secondStepMinutes, "companyOnly" to r.plan.companyOnly,
    )

    private companion object { const val MAX = 100 }
}
