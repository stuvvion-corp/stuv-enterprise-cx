package org.stuvvion.cx.growth.application

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.growth.domain.Activity
import org.stuvvion.cx.growth.domain.AutomationRule
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.RuleMessage
import org.stuvvion.cx.growth.domain.RulePlan
import org.stuvvion.cx.growth.domain.RuleTrigger
import org.stuvvion.cx.growth.domain.SaleStatus
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.outreach.api.Outreach
import org.stuvvion.cx.outreach.api.OutreachMessage
import org.stuvvion.cx.outreach.api.OutreachResult
import org.stuvvion.cx.outreach.api.Recipient
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

data class RuleView(val rule: AutomationRule, val campaignName: String?, val assigneeNames: List<String>)

interface AutomationRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<RuleView>
    suspend fun find(tenantId: UUID, id: UUID): AutomationRule?
    suspend fun insert(tenantId: UUID, rule: AutomationRule, at: Instant)
    suspend fun update(tenantId: UUID, rule: AutomationRule): Boolean
    /** Reglas activas de esa institución exacta, de la más antigua a la más nueva. */
    suspend fun active(tenantId: UUID, trigger: RuleTrigger, institutionId: UUID?): List<AutomationRule>
    /** Anota una aplicación y devuelve el turno que le toca, desde 0. */
    suspend fun nextTurn(tenantId: UUID, id: UUID): Long
    /** Se consulta sin tenant. */
    suspend fun tenantsWithIdleRules(): List<UUID>
    suspend fun idleRules(tenantId: UUID): List<AutomationRule>
    /** Leads abiertos que llevan quietos lo que dice [rule] y sobre los que aún no actuó por esa pausa. Quedan anotados. */
    suspend fun claimIdle(tenantId: UUID, rule: AutomationRule, at: Instant, limit: Int): List<UUID>
}

/** Reglas de automatización, vistas desde el panel. */
class AutomationService(
    private val rules: AutomationRepository, private val campaigns: CampaignRepository, private val institutions: Institutions, private val outreach: Outreach, private val gate: AccessGate, private val journal: GrowthJournal, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<RuleView> = gate.allow(caller, Permission.GROWTH_READ) { actor -> rules.all(caller.tenantId, institutions.scope(caller, actor)) }

    suspend fun create(caller: Caller, institutionId: UUID?, plan: RulePlan): AutomationRule = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val rule = AutomationRule(UUID.randomUUID(), institutionId, checked(caller, institutionId, plan, emptySet()), 0, 1)
        rules.insert(caller.tenantId, rule, clock.instant())
        journal.record(caller, actor, "automation_rule.created", "automation_rule", rule.id, null, snapshot(rule), "Se creó la regla")
        rule
    }

    suspend fun update(caller: Caller, id: UUID, plan: RulePlan, version: Long): AutomationRule = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = rules.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa regla.")
        val after = before.copy(plan = checked(caller, before.institutionId, plan, before.plan.assignees.toSet()), version = version)
        if (!rules.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "automation_rule.updated", "automation_rule", id, snapshot(before), snapshot(after), "Se editó la regla")
        after.copy(version = version + 1)
    }

    /** [known] ya estaban en la regla: si alguna perdió el acceso, aún se puede desactivar o editar el resto. */
    private suspend fun checked(caller: Caller, institutionId: UUID?, plan: RulePlan, known: Set<UUID>): RulePlan {
        val valid = plan.checked()
        valid.campaignId?.let { id ->
            val campaign = campaigns.find(caller.tenantId, id)
            if (campaign == null || campaign.institutionId != institutionId) throw InvalidInputException("No existe esa campaña en la institución de la regla.")
        }
        valid.message?.takeIf { valid.active }?.let { outreach.check(caller.tenantId, institutionId, it.channelId, it.templateId, FIELDS) }
        (valid.assignees - known).forEach { institutions.requireAssignable(caller.tenantId, it, institutionId) }
        return valid
    }

    private fun snapshot(r: AutomationRule) = mapOf(
        "name" to r.plan.name, "institutionId" to r.institutionId, "trigger" to r.plan.trigger.name, "campaignId" to r.plan.campaignId, "minScore" to r.plan.minScore, "assignees" to r.plan.assignees,
        "assignOwner" to r.plan.assignOwner, "task" to r.plan.task?.let { "${it.type.name}: ${it.subject} (+${it.days} días)" }, "message" to r.plan.message?.let { mapOf("channelId" to it.channelId, "templateId" to it.templateId, "purpose" to it.purpose.name) }, "active" to r.plan.active, "idleDays" to r.plan.idleDays,
    )

    companion object {
        /** Lo que la plantilla de un mensaje puede contar, además de los datos de siempre. */
        val FIELDS = setOf("interes", "producto", "valor")
    }
}

/** Aplica las reglas cuando llega su evento. Lo que hace no genera eventos nuevos, así que una regla nunca dispara otra. */
class AutomationRunner(
    private val rules: AutomationRepository, private val leads: LeadRepository, private val sales: SalesRepository, private val activities: ActivityRepository, private val institutions: Institutions, private val outreach: Outreach,
    private val region: RegionalPolicy, private val journal: GrowthJournal, private val clock: Clock,
) : EventConsumer {
    override val name = "growth.automation"
    override val types = RuleTrigger.entries.mapNotNull { it.event }.toSet()

    /** Sobre qué actúa la regla, tal como está ahora: el evento pudo tardar en llegar. */
    private data class Target(
        val id: UUID, val institutionId: UUID?, val campaignId: UUID?, val ownerId: UUID?, val lead: Lead? = null, val customerId: UUID? = null, val opportunityId: UUID? = null, val facts: Map<String, String?> = emptyMap(),
    )

    override suspend fun handle(event: DomainEvent) {
        val trigger = RuleTrigger.entries.first { it.event == event.type }
        var target = target(event.tenantId, trigger, event.entityId) ?: return
        for (rule in rules.active(event.tenantId, trigger, target.institutionId)) if (rule.plan.matches(target.campaignId, target.lead?.score)) target = run(event.tenantId, rule, target, event.id.toString())
    }

    /** Un lead que nadie ha tocado en los días de [rule]. */
    suspend fun idle(tenantId: UUID, rule: AutomationRule, leadId: UUID, at: Instant) {
        target(tenantId, RuleTrigger.LEAD_IDLE, leadId)?.let { run(tenantId, rule, it, "$leadId:${at.toEpochMilli()}") }
    }

    /** [occasion] distingue esta vez de otras: el mismo mensaje no sale dos veces por ella. */
    private suspend fun run(tenantId: UUID, rule: AutomationRule, target: Target, occasion: String): Target {
        rule.plan.message?.let { write(tenantId, occasion, rule, it, target) }
        return if (rule.plan.assignOwner || rule.plan.task != null) apply(tenantId, rule, target) else target.also { rules.nextTurn(tenantId, rule.id) }
    }

    private suspend fun target(tenantId: UUID, trigger: RuleTrigger, id: UUID): Target? = when (trigger) {
        RuleTrigger.LEAD_CREATED, RuleTrigger.LEAD_QUALIFIED, RuleTrigger.LEAD_IDLE ->
            leads.find(tenantId, id)?.lead?.takeIf { !it.status.closed }?.let { Target(id, it.institutionId, it.campaignId, it.ownerId, lead = it, facts = mapOf("interes" to it.interest)) }
        RuleTrigger.OPPORTUNITY_LOST -> sales.opportunity(tenantId, id)?.opportunity?.let { Target(id, it.institutionId, it.campaignId, it.ownerId, customerId = it.customerId, opportunityId = id, facts = mapOf("producto" to it.name, "valor" to it.amount.toPlainString())) }
        RuleTrigger.SALE_REGISTERED -> sales.sale(tenantId, id)?.sale?.takeIf { it.status == SaleStatus.REGISTERED }?.let { sale ->
            val owner = sale.opportunityId?.let { sales.opportunity(tenantId, it) }?.opportunity?.ownerId
            Target(id, sale.institutionId, sale.campaignId, owner, customerId = sale.customerId, opportunityId = sale.opportunityId, facts = mapOf("producto" to sale.product, "valor" to sale.amount.toPlainString()))
        }
    }

    /** Al lead se le contesta por lo que pidió; para ofrecerle algo hace falta que lo haya aceptado. Con un cliente manda su consentimiento. */
    private suspend fun write(tenantId: UUID, occasion: String, rule: AutomationRule, message: RuleMessage, target: Target) {
        val lead = target.lead
        val channel = outreach.channelOf(tenantId, message.channelId)
        val address = if (channel == ContactChannel.EMAIL) lead?.email else lead?.phone
        val sent = when {
            lead != null && message.purpose != Purpose.SERVICE && channel != null && channel !in lead.consentChannels -> OutreachResult.Skipped("No autorizó mensajes por este canal")
            else -> outreach.send(
                tenantId,
                OutreachMessage(
                    target.institutionId, message.channelId, message.templateId, message.purpose, Recipient(target.customerId, address, lead?.name), AutomationService.FIELDS.associateWith { target.facts[it] ?: "—" },
                    "Automatización: ${rule.plan.name}", "rule:${rule.id}:$occasion",
                ),
            )
        }
        journal.note(tenantId, target.id, "automatización «${rule.plan.name}»", when (sent) { is OutreachResult.Queued -> "Se le envió un mensaje"; is OutreachResult.Skipped -> "No se le escribió: ${sent.reason}" })
    }

    private suspend fun apply(tenantId: UUID, rule: AutomationRule, target: Target): Target {
        val by = "automatización «${rule.plan.name}»"
        val turn = rules.nextTurn(tenantId, rule.id)
        // Quien ya se ocupa sigue haciéndolo, salvo que haya perdido el acceso.
        val person = target.ownerId?.takeIf { institutions.sees(tenantId, it, target.institutionId) } ?: turnOf(tenantId, rule, target.institutionId, turn)
        if (person == null) {
            journal.note(tenantId, target.id, by, "No se aplicó: ninguna de sus personas tiene acceso")
            return target
        }
        var after = target
        if (rule.plan.assignOwner && target.lead != null && target.ownerId != person) {
            val lead = target.lead.copy(ownerId = person)
            if (!leads.update(tenantId, lead)) throw staleVersion() // alguien lo editó a la vez: el evento se reintenta
            after = target.copy(ownerId = person, lead = lead.copy(version = lead.version + 1))
            journal.note(tenantId, target.id, by, "Se asignó a ${leads.find(tenantId, target.id)?.ownerName}")
        }
        rule.plan.task?.let { task ->
            val due = LocalDate.ofInstant(clock.instant(), ZoneId.of(region.timezone())).plusDays(task.days.toLong())
            val activity = Activity(
                UUID.randomUUID(), target.institutionId, target.lead?.id, target.opportunityId, target.customerId, task.type, task.subject, due, person, null, clock.instant(), null,
            )
            activities.insert(tenantId, activity)
            journal.note(tenantId, activity.id, by, "Se programó")
            journal.note(tenantId, target.id, by, "Se programó «${task.subject}» para el $due")
        }
        return after
    }

    private suspend fun turnOf(tenantId: UUID, rule: AutomationRule, institutionId: UUID?, turn: Long): UUID? {
        val people = rule.plan.assignees
        return people.indices.map { people[((turn + it) % people.size).toInt()] }.firstOrNull { institutions.sees(tenantId, it, institutionId) }
    }
}

/** Repasa los leads que nadie atiende y les aplica sus reglas. */
class IdleLeads(private val rules: AutomationRepository, private val runner: AutomationRunner, private val tx: TenantTransaction, private val clock: Clock) {
    suspend fun sweep() {
        for (tenant in rules.tenantsWithIdleRules()) {
            for (rule in tx.inTenant(tenant) { rules.idleRules(tenant) }) {
                // Lote a lote: si uno falla, lo ya hecho queda hecho y lo demás se intenta en el siguiente repaso.
                do {
                    val at = clock.instant()
                    val claimed = tx.inTenant(tenant) { rules.claimIdle(tenant, rule, at, BATCH).onEach { runner.idle(tenant, rule, it, at) } }
                } while (claimed.size == BATCH)
            }
        }
    }

    private companion object { const val BATCH = 50 }
}
