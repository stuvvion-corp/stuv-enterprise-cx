package org.stuvvion.cx.workflow.application

import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.backoffice.api.Cases
import org.stuvvion.cx.backoffice.api.NewCase
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.integrations.api.Integrations
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.operations.api.NewTask
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.outreach.api.Outreach
import org.stuvvion.cx.outreach.api.OutreachMessage
import org.stuvvion.cx.outreach.api.OutreachResult
import org.stuvvion.cx.outreach.api.Recipient
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.workflow.domain.Approval
import org.stuvvion.cx.workflow.domain.ApprovalStatus
import org.stuvvion.cx.workflow.domain.Outcome
import org.stuvvion.cx.workflow.domain.Run
import org.stuvvion.cx.workflow.domain.RunStatus
import org.stuvvion.cx.workflow.domain.Step
import org.stuvvion.cx.workflow.domain.StepKind
import org.stuvvion.cx.workflow.domain.Trigger
import org.stuvvion.cx.workflow.domain.Triggers
import org.stuvvion.cx.workflow.domain.WorkflowPlan
import org.stuvvion.cx.workflow.domain.render

/**
 * Inicia los flujos que corresponden a cada evento y despierta a los que esperaban una tarea. Solo deja anotado el trabajo: lo hace [WorkflowRunner],
 * para que un flujo con problemas no retrase la entrega del evento a los demás módulos.
 */
class WorkflowStarter(private val workflows: WorkflowRepository, private val runs: RunRepository, private val clock: Clock) : EventConsumer {
    override val name = "workflow.starter"
    override val types = Triggers.all.map { it.type }.toSet() - setOf(Triggers.MANUAL, Triggers.SCHEDULE)

    override suspend fun handle(event: DomainEvent) {
        val now = clock.instant()
        if (event.type == Triggers.TASK_DONE || event.type == Triggers.TASK_CANCELLED) runs.lockWaitingFor(event.tenantId, event.entityId)?.let { run ->
            runs.update(event.tenantId, run.copy(signal = if (event.type == Triggers.TASK_DONE) Outcome.NEXT else Outcome.OTHERWISE, wakeAt = now))
        }
        val trigger = Triggers.of(event.type)!!
        val facts = trigger.facts.mapNotNull { f -> event.payload[f.key]?.toString()?.let { f.key to it } }.toMap()
        val depth = event.payload.id("runId")?.let { runs.find(event.tenantId, it) }?.let { it.run.depth + 1 } ?: 0
        for (workflow in workflows.live(event.tenantId, event.type, event.payload.id("institutionId"), event.occurredAt ?: now)) {
            if (!workflow.plan.condition.holds(facts)) continue
            start(event.tenantId, workflow, trigger, event.payload.id("institutionId"), event.payload.id("customerId"), event.id, event.entityId, facts, depth, event.actorEmail)
        }
    }

    suspend fun start(
        tenantId: UUID, workflow: LiveWorkflow, trigger: Trigger, institutionId: UUID?, customerId: UUID?, eventId: UUID?, entityId: UUID, facts: Map<String, String>, depth: Int, by: String,
    ): UUID? {
        val now = clock.instant()
        // Un flujo que crea tareas puede iniciar otros, o a sí mismo: la cadena se corta y queda a la vista.
        val looping = depth > MAX_DEPTH
        val run = Run(
            UUID.randomUUID(), workflow.id, workflow.number, institutionId, customerId, eventId, trigger.entityType, entityId, facts, depth, by, now, if (looping) RunStatus.FAILED else RunStatus.RUNNING,
            null, null, null, now.takeIf { !looping }, 0, "Se detuvo: hay más de $MAX_DEPTH flujos encadenados. Revisa si se inician unos a otros.".takeIf { looping }, now.takeIf { looping },
        )
        if (!runs.insert(tenantId, run)) return null
        runs.append(tenantId, run.id, null, "${trigger.label} (versión ${workflow.number}). ${workflow.plan.condition.explain(trigger, facts)}", now, by)
        run.error?.let { runs.append(tenantId, run.id, null, it, now, SYSTEM) }
        return run.id
    }

    private fun Map<String, Any?>.id(key: String) = this[key]?.let { UUID.fromString(it.toString()) }
}

/** Avanza las ejecuciones pendientes. Cada una va en su propia transacción: lo que hace un paso y el avance se guardan juntos, o ninguno. */
class WorkflowRunner(
    private val workflows: WorkflowRepository, private val runs: RunRepository, private val starter: WorkflowStarter, private val tasks: Tasks, private val cases: Cases, private val outreach: Outreach, private val notices: Notices,
    private val integrations: Integrations, private val region: RegionalPolicy, private val events: EventPublisher, private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun drain() {
        for (tenant in workflows.tenantsWithDueTimers()) while (tx.inTenant(tenant) { startNext(tenant) }) Unit
        for (tenant in runs.tenantsWithDueRuns()) {
            // Con tope, para que un espacio con mucho trabajo no deje esperando a los demás.
            var advanced = 0
            while (advanced < BATCH && advanceNext(tenant)) advanced++
        }
    }

    /** Inicia el siguiente flujo de calendario que ya toca. Si CX estuvo parado, lo que se perdió se hace una sola vez. */
    private suspend fun startNext(tenantId: UUID): Boolean {
        val now = clock.instant()
        val id = workflows.dueTimer(tenantId, now) ?: return false
        val workflow = workflows.find(tenantId, id)!!
        val live = workflows.live(tenantId, Triggers.SCHEDULE, workflow.institutionId, now).find { it.id == id }
        val zone = ZoneId.of(region.timezone())
        workflows.setTimer(tenantId, id, live?.plan?.schedule?.nextAfter(now, zone))
        if (live != null) {
            val today = LocalDate.ofInstant(now, zone)
            val facts = mapOf("date" to today.toString(), "day" to today.dayOfMonth.toString())
            if (live.plan.condition.holds(facts)) starter.start(tenantId, live, Triggers.of(Triggers.SCHEDULE)!!, workflow.institutionId, null, null, id, facts, 0, SYSTEM)
        }
        return true
    }

    private suspend fun advanceNext(tenantId: UUID): Boolean {
        var current: Run? = null
        return try {
            tx.inTenant(tenantId) {
                val run = runs.lockDue(tenantId, clock.instant())
                current = run
                if (run != null) advance(tenantId, run)
                run != null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failed = current ?: throw e
            tx.inTenant(tenantId) { failed(tenantId, failed.id, e) }
            true
        }
    }

    private suspend fun advance(tenantId: UUID, start: Run) {
        val workflow = workflows.find(tenantId, start.workflowId)!!
        val plan = workflows.version(tenantId, start.workflowId, start.number)!!.plan
        val by = "Flujo «${workflow.name}»"
        var run = start
        var step: Step? = if (run.step == null) plan.steps.first() else resume(tenantId, plan, run)
        run = run.copy(workItemId = null, signal = null, attempts = 0)
        while (step != null) {
            run = run.copy(step = step.key)
            val outcome = try {
                execute(tenantId, plan, run, step, by) ?: return
            } catch (e: CxException) {
                throw ConflictException("Paso «${step.title}»: ${e.message}")
            }
            step = plan.after(step, outcome)
        }
        val now = clock.instant()
        runs.update(tenantId, run.copy(status = RunStatus.COMPLETED, wakeAt = null, endedAt = now))
        runs.append(tenantId, run.id, null, "Terminó", now, SYSTEM)
    }

    /** Qué sigue después de una espera. */
    private suspend fun resume(tenantId: UUID, plan: WorkflowPlan, run: Run): Step? {
        val step = plan.step(run.step!!)
        val outcome = run.signal ?: if (step.kind == StepKind.APPROVAL) Outcome.TIMEOUT else Outcome.NEXT
        val now = clock.instant()
        val text = when (step.kind) {
            StepKind.APPROVAL -> if (run.signal == null) "Nadie decidió a tiempo" else null // la decisión ya quedó escrita, con su autor
            StepKind.TASK -> if (outcome == Outcome.NEXT) "La tarea se completó" else "La tarea se canceló"
            else -> "Terminó la espera"
        }
        if (step.kind == StepKind.APPROVAL && run.signal == null) runs.closeApproval(tenantId, run.id, ApprovalStatus.EXPIRED, now)
        text?.let { runs.append(tenantId, run.id, step.key, it, now, SYSTEM) }
        return plan.after(step, outcome)
    }

    /** null = hay que esperar; la ejecución ya quedó guardada. */
    private suspend fun execute(tenantId: UUID, plan: WorkflowPlan, run: Run, step: Step, by: String): Outcome? {
        val now = clock.instant()
        val title = render(step.title, run.facts, 160)
        val text = step.text?.let { render(it, run.facts, 2000) }
        suspend fun log(text: String) = runs.append(tenantId, run.id, step.key, "$title: $text", now, SYSTEM)
        when (step.kind) {
            StepKind.DECISION -> {
                val yes = step.condition!!.holds(run.facts)
                log(step.condition.explain(plan.trigger(), run.facts) + if (yes) ". Se cumple" else ". No se cumple")
                return if (yes) Outcome.NEXT else Outcome.OTHERWISE
            }
            StepKind.TASK -> {
                val task = tasks.open(tenantId, NewTask(run.institutionId, step.queueId!!, title, text, step.priority!!, run.customerId, run.entityType, run.entityId, run.id, by, run.id.toString()))
                log(if (step.wait) "se creó la tarea y se espera a que se cierre" else "se creó la tarea")
                if (!step.wait) return Outcome.NEXT
                runs.update(tenantId, run.copy(workItemId = task, wakeAt = null))
            }
            StepKind.APPROVAL -> {
                val due = step.minutes?.let { now + Duration.ofMinutes(it.toLong()) }
                val approval = Approval(UUID.randomUUID(), run.id, run.institutionId, title, text, step.approverIds, ApprovalStatus.PENDING, now, due)
                runs.insert(tenantId, approval)
                val subject = NoticeSubject("workflow_approval", approval.id)
                if (step.approverIds.isEmpty()) notices.tellThoseWith(tenantId, Permission.APPROVALS_DECIDE, run.institutionId, "Hay algo por aprobar: $title", subject)
                else notices.tell(tenantId, step.approverIds, "Hay algo por aprobar: $title", subject)
                log("se pidió aprobación")
                runs.update(tenantId, run.copy(wakeAt = due))
            }
            StepKind.WAIT -> {
                log("espera de ${step.minutes} minutos")
                runs.update(tenantId, run.copy(wakeAt = now + Duration.ofMinutes(step.minutes!!.toLong())))
            }
            StepKind.NOTE -> {
                if (run.customerId == null) log("no se anotó, porque no hay un cliente identificado")
                else {
                    events.publish(DomainEvent(tenantId, "WorkflowNote", run.id, by, run.id.toString(), mapOf("customerId" to run.customerId, "detail" to text)))
                    log("se anotó en el historial del cliente")
                }
                return Outcome.NEXT
            }
            StepKind.ESCALATE -> {
                val done = tasks.escalate(tenantId, run.entityId, step.priority, step.queueId, title, by)
                log(if (done) "se escaló la tarea" else "no hizo falta: la tarea ya estaba cerrada")
                return Outcome.NEXT
            }
            StepKind.MESSAGE -> {
                val message = step.message!!
                val result = if (run.customerId == null) OutreachResult.Skipped("no hay un cliente identificado") else outreach.send(
                    tenantId,
                    OutreachMessage(run.institutionId, message.channelId, message.templateId, message.purpose, Recipient(run.customerId), message.values.mapValues { render(it.value, run.facts, 500) }, by, "flujo:${run.id}:${step.key}"),
                )
                log(if (result is OutreachResult.Skipped) "no se escribió: ${result.reason}" else "se puso el mensaje en cola")
                return if (result is OutreachResult.Skipped && step.otherwise != null) Outcome.OTHERWISE else Outcome.NEXT
            }
            StepKind.NOTIFY -> {
                notices.tell(tenantId, step.memberIds, text!!, if (run.entityType == "workflow") null else NoticeSubject(run.entityType, run.entityId))
                log("se avisó al equipo")
                return Outcome.NEXT
            }
            StepKind.WEBHOOK -> {
                val data = mapOf("workflow" to by, "step" to title, "text" to text, "entityType" to run.entityType, "customerId" to run.customerId, "institutionId" to run.institutionId, "facts" to run.facts)
                log(if (integrations.send(tenantId, step.integrationId!!, "workflow.step", run.entityId, data)) "se puso el envío en cola" else "no se envió: la integración está desactivada")
                return Outcome.NEXT
            }
            StepKind.CASE -> {
                if (run.customerId == null) log("no se abrió, porque no hay un cliente identificado")
                else {
                    val operation = run.entityId.takeIf { run.entityType == "bank_operation" }
                    val number = cases.open(tenantId, NewCase(run.customerId, operation, step.caseKind!!, title.take(120), text, step.priority!!, step.queueId, run.id, by, run.id.toString()))
                    log("se abrió el caso $number")
                }
                return Outcome.NEXT
            }
        }
        return null
    }

    /** Un error de negocio no se arregla solo: espera a una persona. Los demás se reintentan. */
    private suspend fun failed(tenantId: UUID, id: UUID, e: Exception) {
        val run = runs.lock(tenantId, id)?.takeIf { it.status == RunStatus.RUNNING } ?: return
        val now = clock.instant()
        val attempts = run.attempts + 1
        if (e !is CxException && attempts < MAX_ATTEMPTS) return runs.update(tenantId, run.copy(attempts = attempts, wakeAt = now + Duration.ofSeconds(5L shl attempts)))
        // De un error inesperado, solo el tipo: su mensaje podría llevar datos personales.
        val error = if (e is CxException) e.message!! else "Error interno (${e.javaClass.simpleName})"
        runs.update(tenantId, run.copy(status = RunStatus.FAILED, attempts = attempts, error = error, wakeAt = null, endedAt = now))
        runs.append(tenantId, id, run.step, "Falló: $error", now, SYSTEM)
    }

    private companion object {
        const val BATCH = 100
        const val MAX_ATTEMPTS = 5
    }
}

internal const val SYSTEM = "sistema"
private const val MAX_DEPTH = 5
