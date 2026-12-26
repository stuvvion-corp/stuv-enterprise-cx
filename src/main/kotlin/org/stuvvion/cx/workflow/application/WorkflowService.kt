package org.stuvvion.cx.workflow.application

import java.time.Clock
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.integrations.api.Integrations
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.outreach.api.Outreach
import org.stuvvion.cx.outreach.api.STANDARD_FIELDS
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion
import org.stuvvion.cx.workflow.domain.Outcome
import org.stuvvion.cx.workflow.domain.PublishedVersion
import org.stuvvion.cx.workflow.domain.Simulation
import org.stuvvion.cx.workflow.domain.StepKind
import org.stuvvion.cx.workflow.domain.Trigger
import org.stuvvion.cx.workflow.domain.Triggers
import org.stuvvion.cx.workflow.domain.Workflow
import org.stuvvion.cx.workflow.domain.WorkflowPlan
import org.stuvvion.cx.workflow.domain.simulate

/** Lo que se puede elegir al construir un flujo. */
data class BuilderOptions(val triggers: List<Trigger>, val queues: Map<UUID, String>, val approvers: List<PersonRef>, val integrations: Map<UUID, String>)
data class StartableWorkflow(val id: UUID, val name: String)

/** Diseño y publicación. Lo que se edita es un borrador; lo que rige es siempre una versión publicada, que ya no cambia. */
class WorkflowService(
    private val workflows: WorkflowRepository, private val starter: WorkflowStarter, private val tasks: Tasks, private val customers: Customers, private val institutions: Institutions,
    private val directory: Directory, private val outreach: Outreach, private val integrations: Integrations, private val policy: ApprovalPolicy, private val region: RegionalPolicy, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun options(caller: Caller): BuilderOptions = gate.allow(caller, Permission.WORKFLOWS_READ) {
        BuilderOptions(Triggers.all, tasks.queues(caller.tenantId), directory.peopleWith(caller.tenantId, Permission.APPROVALS_DECIDE), integrations.usable(caller.tenantId, null))
    }

    suspend fun all(caller: Caller): List<Workflow> = gate.allow(caller, Permission.WORKFLOWS_READ) { actor -> workflows.all(caller.tenantId, institutions.scope(caller, actor)) }

    suspend fun versions(caller: Caller, id: UUID): List<PublishedVersion> = gate.allow(caller, Permission.WORKFLOWS_READ) { actor -> workflows.versions(caller.tenantId, visible(caller, actor, id).id) }

    suspend fun create(caller: Caller, name: String, institutionId: UUID?, plan: WorkflowPlan): Workflow = gate.allow(caller, Permission.WORKFLOWS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        requireReach(caller, actor, institutionId)
        val workflow = Workflow(UUID.randomUUID(), institutionId, requiredText(name, "Nombre", 80), checked(caller, plan, institutionId), actor.email, null, false, 1)
        workflows.insert(caller.tenantId, workflow)
        record(caller, actor, "workflow.created", workflow, null)
        workflow
    }

    /** Cambia el borrador. Lo publicado sigue igual hasta volver a publicar. */
    suspend fun save(caller: Caller, id: UUID, name: String, plan: WorkflowPlan, version: Long): Workflow = gate.allow(caller, Permission.WORKFLOWS_MANAGE) { actor ->
        val before = editable(caller, actor, id)
        update(caller, actor, "workflow.drafted", before, before.copy(name = requiredText(name, "Nombre", 80), plan = checked(caller, plan, before.institutionId), draftedBy = actor.email, version = version))
    }

    /** Deja en el borrador el contenido de una versión anterior; para que rija hay que publicarlo. */
    suspend fun restore(caller: Caller, id: UUID, number: Int, version: Long): Workflow = gate.allow(caller, Permission.WORKFLOWS_MANAGE) { actor ->
        val before = editable(caller, actor, id)
        val old = workflows.version(caller.tenantId, id, number) ?: throw NotFoundException("No existe esa versión.")
        update(caller, actor, "workflow.restored", before, before.copy(plan = checked(caller, old.plan, before.institutionId), draftedBy = actor.email, version = version))
    }

    /** Publica el borrador y lo activa. Lo que ya estaba en marcha termina con la versión con que empezó. */
    suspend fun publish(caller: Caller, id: UUID, note: String, version: Long): Workflow = gate.allow(caller, Permission.WORKFLOWS_PUBLISH) { actor ->
        val before = editable(caller, actor, id)
        if (before.version != version) throw staleVersion()
        if (policy.secondPersonRequired() && before.draftedBy == actor.email) throw ForbiddenOperationException("Este espacio exige que publique otra persona, no quien hizo el último cambio.")
        val plan = checked(caller, before.plan, before.institutionId)
        val number = (before.published ?: 0) + 1
        workflows.append(caller.tenantId, id, PublishedVersion(number, plan, before.draftedBy, actor.email, clock.instant(), requiredText(note, "Qué cambia", 300)))
        workflows.setTimer(caller.tenantId, id, next(plan))
        update(caller, actor, "workflow.published", before, before.copy(plan = plan, published = number, active = true))
    }

    /** Apagarlo impide que se inicie de nuevo; lo que está en marcha continúa. */
    suspend fun activate(caller: Caller, id: UUID, active: Boolean, version: Long): Workflow = gate.allow(caller, Permission.WORKFLOWS_PUBLISH) { actor ->
        val before = editable(caller, actor, id)
        if (before.published == null) throw ConflictException("Primero hay que publicar el flujo.")
        workflows.setTimer(caller.tenantId, id, if (active) next(workflows.version(caller.tenantId, id, before.published)!!.plan) else null)
        update(caller, actor, if (active) "workflow.activated" else "workflow.deactivated", before, before.copy(active = active, version = version))
    }

    /** Dice qué haría un plan con esos datos, sin hacer nada. */
    suspend fun simulate(caller: Caller, plan: WorkflowPlan, facts: Map<String, String>, outcomes: Map<String, Outcome>): Simulation =
        gate.allow(caller, Permission.WORKFLOWS_READ) { plan.checked().simulate(facts, outcomes) }

    // ---- inicio manual ----
    suspend fun startable(caller: Caller, customerId: UUID): List<StartableWorkflow> = gate.allowAny(caller, STARTERS) { actor ->
        val customer = customer(caller, actor, customerId)
        workflows.live(caller.tenantId, Triggers.MANUAL, customer.institutionId, clock.instant()).map { StartableWorkflow(it.id, it.name) }
    }

    suspend fun start(caller: Caller, id: UUID, customerId: UUID, reason: String): UUID = gate.allowAny(caller, STARTERS) { actor ->
        val customer = customer(caller, actor, customerId)
        val workflow = workflows.live(caller.tenantId, Triggers.MANUAL, customer.institutionId, clock.instant()).find { it.id == id } ?: throw NotFoundException("Ese flujo no está activo para este cliente.")
        val facts = mapOf("customer" to customer.name, "reason" to requiredText(reason, "Motivo", 300))
        if (!workflow.plan.condition.holds(facts)) throw ConflictException("No se cumple la condición de inicio del flujo.")
        val run = starter.start(caller.tenantId, workflow, Triggers.of(Triggers.MANUAL)!!, customer.institutionId, customer.id, null, customer.id, facts, 0, actor.email)!!
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "workflow.started", "workflow_run", run.toString(), null, mapOf("workflowId" to id, "customerId" to customer.id)))
        run
    }

    // ---- interno ----
    private suspend fun next(plan: WorkflowPlan) = plan.schedule?.nextAfter(clock.instant(), ZoneId.of(region.timezone()))

    private suspend fun customer(caller: Caller, actor: Actor, id: UUID) =
        customers.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw InvalidInputException("No existe ese cliente.")

    private suspend fun checked(caller: Caller, plan: WorkflowPlan, institutionId: UUID?): WorkflowPlan {
        val valid = plan.checked()
        val queues = tasks.queues(caller.tenantId)
        val approvers = directory.peopleWith(caller.tenantId, Permission.APPROVALS_DECIDE).map { it.id }.toSet()
        for (step in valid.steps) {
            if (step.queueId != null && step.queueId !in queues) throw InvalidInputException("Paso «${step.title}»: la cola de trabajo no existe o está inactiva.")
            step.message?.let { outreach.check(caller.tenantId, institutionId, it.channelId, it.templateId, it.values.keys + STANDARD_FIELDS) }
            if ((step.memberIds - directory.present(caller.tenantId)).isNotEmpty()) throw InvalidInputException("Paso «${step.title}»: alguna de las personas ya no tiene acceso.")
            if (step.integrationId != null && step.integrationId !in integrations.usable(caller.tenantId, institutionId)) throw InvalidInputException("Paso «${step.title}»: la integración no existe, está desactivada o es de otra institución.")
            if (step.kind == StepKind.APPROVAL && (step.approverIds - approvers).isNotEmpty()) throw InvalidInputException("Paso «${step.title}»: alguna de las personas no puede aprobar. Revisa su rol.")
        }
        return valid
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Workflow =
        workflows.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese flujo.")

    private suspend fun editable(caller: Caller, actor: Actor, id: UUID) = visible(caller, actor, id).also { requireReach(caller, actor, it.institutionId) }

    /** Un flujo sin institución actúa sobre los datos de todas: solo lo toca quien las ve todas. */
    private suspend fun requireReach(caller: Caller, actor: Actor, institutionId: UUID?) {
        if (institutionId == null && !institutions.scope(caller, actor).all) throw ForbiddenOperationException("Este flujo alcanza a todas las instituciones y tú no las ves todas. Elige una institución.")
    }

    private suspend fun update(caller: Caller, actor: Actor, action: String, before: Workflow, after: Workflow): Workflow {
        if (!workflows.update(caller.tenantId, after)) throw staleVersion()
        return after.copy(version = after.version + 1).also { record(caller, actor, action, it, before) }
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, after: Workflow, before: Workflow?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "workflow", after.id.toString(), before?.let(::snapshot), snapshot(after)))

    private fun snapshot(w: Workflow) = mapOf("name" to w.name, "trigger" to w.plan.trigger, "steps" to w.plan.steps.size, "published" to w.published, "active" to w.active, "version" to w.version)

    private companion object { val STARTERS = setOf(Permission.TASKS_WORK, Permission.WORKFLOWS_MANAGE) }
}
