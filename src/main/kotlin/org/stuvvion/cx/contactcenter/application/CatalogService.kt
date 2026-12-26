package org.stuvvion.cx.contactcenter.application

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.contactcenter.domain.ConfigKind
import org.stuvvion.cx.contactcenter.domain.ConfigVersion
import org.stuvvion.cx.contactcenter.domain.Configured
import org.stuvvion.cx.contactcenter.domain.DispositionPlan
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.FormPlan
import org.stuvvion.cx.contactcenter.domain.MAX_LEVELS
import org.stuvvion.cx.contactcenter.domain.PausePlan
import org.stuvvion.cx.contactcenter.domain.QueuePlan
import org.stuvvion.cx.contactcenter.domain.normalizedSkills
import org.stuvvion.cx.contactcenter.domain.path
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** Deja el rastro de lo que se configura y se supervisa. */
class ContactJournal(private val audit: AuditTrail, private val catalog: CatalogRepository, private val clock: Clock) {
    suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    /** La auditoría señala la versión; su contenido completo queda en el historial de versiones. */
    suspend fun configured(caller: Caller, actor: Actor, kind: ConfigKind, id: UUID, name: String, plan: Any, version: Long, created: Boolean) {
        catalog.appendVersion(caller.tenantId, kind, id, version, plan, actor.email, clock.instant())
        val type = "contact_${kind.name.lowercase()}"
        record(caller, actor, "$type.${if (created) "created" else "updated"}", type, id, if (created) null else mapOf("version" to version - 1), mapOf("name" to name, "version" to version))
    }
}

/** Colas, habilidades, formularios, tipificaciones y pausas. Nada se borra: se desactiva. */
class CatalogService(
    private val catalog: CatalogRepository, private val desk: DeskRepository, private val directory: Directory, private val gate: AccessGate, private val journal: ContactJournal,
) {
    // ---- colas y habilidades ----
    suspend fun queues(caller: Caller) = gate.allow(caller, Permission.CONTACT_SUPERVISE) { catalog.queues(caller.tenantId) }

    suspend fun createQueue(caller: Caller, plan: QueuePlan): Configured<QueuePlan> = create(caller, ConfigKind.QUEUE, { queue(caller, plan) }, { it.name }) { catalog.insertQueue(caller.tenantId, it) }

    suspend fun updateQueue(caller: Caller, id: UUID, plan: QueuePlan, version: Long): Configured<QueuePlan> =
        update(caller, ConfigKind.QUEUE, id, version, { catalog.queues(caller.tenantId) }, { queue(caller, plan) }, { it.name }) { catalog.updateQueue(caller.tenantId, it) }

    /** Quienes pueden atender y sus habilidades. */
    suspend fun agents(caller: Caller): List<AgentView> = gate.allow(caller, Permission.CONTACT_SUPERVISE) {
        val skills = desk.skills(caller.tenantId)
        directory.peopleWith(caller.tenantId, Permission.CONTACT_AGENT).map { AgentView(it.id, it.name, skills[it.id].orEmpty()) }
    }

    suspend fun changeSkills(caller: Caller, memberId: UUID, skills: Set<String>): AgentView = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        val person = directory.peopleWith(caller.tenantId, Permission.CONTACT_AGENT).find { it.id == memberId } ?: throw NotFoundException("Esa persona no atiende en el Contact Center.")
        val normalized = normalizedSkills(skills)
        val before = desk.skills(caller.tenantId)[memberId].orEmpty()
        desk.saveSkills(caller.tenantId, memberId, normalized)
        journal.record(caller, actor, "contact_agent.skills_changed", "member", memberId, mapOf("skills" to before), mapOf("skills" to normalized))
        AgentView(person.id, person.name, normalized)
    }

    private suspend fun queue(caller: Caller, plan: QueuePlan): QueuePlan {
        val known = directory.peopleWith(caller.tenantId, Permission.CONTACT_AGENT).map { it.id }.toSet()
        // Quien pierde el permiso sale de la cola al guardarla; añadir a alguien sin permiso es un error.
        val before = catalog.queues(caller.tenantId).flatMap { it.plan.agentIds }.toSet()
        if ((plan.agentIds - known - before).isNotEmpty()) throw InvalidInputException("Alguna de las personas no puede atender en el Contact Center. Revisa su rol.")
        return plan.checked().copy(agentIds = plan.agentIds intersect known)
    }

    // ---- formularios ----
    suspend fun forms(caller: Caller) = gate.allow(caller, Permission.CONTACT_SUPERVISE) { catalog.forms(caller.tenantId) }

    suspend fun createForm(caller: Caller, plan: FormPlan): Configured<FormPlan> = create(caller, ConfigKind.FORM, { plan.checked() }, { it.name }) { catalog.insertForm(caller.tenantId, it) }

    suspend fun updateForm(caller: Caller, id: UUID, plan: FormPlan, version: Long): Configured<FormPlan> = update(caller, ConfigKind.FORM, id, version, { catalog.forms(caller.tenantId) }, {
        if (!plan.active && catalog.dispositions(caller.tenantId).any { it.plan.active && it.plan.formId == id }) throw ConflictException("Hay tipificaciones activas que usan este formulario.")
        plan.checked()
    }, { it.name }) { catalog.updateForm(caller.tenantId, it) }

    // ---- tipificaciones ----
    suspend fun dispositions(caller: Caller) = gate.allow(caller, Permission.CONTACT_SUPERVISE) { catalog.dispositions(caller.tenantId) }

    suspend fun createDisposition(caller: Caller, plan: DispositionPlan): Configured<DispositionPlan> =
        create(caller, ConfigKind.DISPOSITION, { disposition(caller, plan) }, { it.name }) { catalog.insertDisposition(caller.tenantId, it) }

    suspend fun updateDisposition(caller: Caller, id: UUID, plan: DispositionPlan, version: Long): Configured<DispositionPlan> =
        update(caller, ConfigKind.DISPOSITION, id, version, { catalog.dispositions(caller.tenantId) }, { before ->
            if (before.parentId != plan.parentId) throw InvalidInputException("Una tipificación no cambia de lugar. Crea otra y desactiva esta.")
            disposition(caller, plan)
        }, { it.name }) { catalog.updateDisposition(caller.tenantId, it) }

    private suspend fun disposition(caller: Caller, plan: DispositionPlan): DispositionPlan {
        plan.parentId?.let { id ->
            val parent = catalog.dispositions(caller.tenantId).find { it.id == id } ?: throw InvalidInputException("No existe la tipificación principal.")
            if (catalog.dispositions(caller.tenantId).path(parent.id).size >= MAX_LEVELS) throw InvalidInputException("Las tipificaciones admiten hasta $MAX_LEVELS niveles.")
        }
        if (plan.active && plan.formId != null && catalog.forms(caller.tenantId).none { it.id == plan.formId && it.plan.active }) throw InvalidInputException("El formulario no existe o está inactivo.")
        return plan.checked()
    }

    // ---- pausas ----
    suspend fun pauses(caller: Caller) = gate.allow(caller, Permission.CONTACT_SUPERVISE) { catalog.pauses(caller.tenantId) }

    suspend fun createPause(caller: Caller, plan: PausePlan): Configured<PausePlan> = create(caller, ConfigKind.PAUSE, { plan.checked() }, { it.name }) { catalog.insertPause(caller.tenantId, it) }

    suspend fun updatePause(caller: Caller, id: UUID, plan: PausePlan, version: Long): Configured<PausePlan> =
        update(caller, ConfigKind.PAUSE, id, version, { catalog.pauses(caller.tenantId) }, { plan.checked() }, { it.name }) { catalog.updatePause(caller.tenantId, it) }

    /** Tipificaciones y pausas habituales para empezar. Solo si el espacio no tiene ninguna. */
    suspend fun createSuggested(caller: Caller) = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        catalog.lock(caller.tenantId)
        if (catalog.dispositions(caller.tenantId).isNotEmpty() || catalog.pauses(caller.tenantId).isNotEmpty()) throw ConflictException("Ya hay tipificaciones o pausas.")
        SUGGESTED_PAUSES.forEach { plan -> add(caller, actor, ConfigKind.PAUSE, plan, plan.name) { catalog.insertPause(caller.tenantId, it) } }
        SUGGESTED_DISPOSITIONS.forEach { (plan, children) ->
            val parent = add(caller, actor, ConfigKind.DISPOSITION, plan, plan.name) { catalog.insertDisposition(caller.tenantId, it) }
            children.forEach { name -> add(caller, actor, ConfigKind.DISPOSITION, plan.copy(parentId = parent.id, name = name), name) { catalog.insertDisposition(caller.tenantId, it) } }
        }
    }

    suspend fun versions(caller: Caller, kind: ConfigKind, id: UUID): List<ConfigVersion> = gate.allow(caller, Permission.CONTACT_SUPERVISE) {
        if (kind == ConfigKind.CAMPAIGN) throw NotFoundException("No existe esa configuración.")
        catalog.versions(caller.tenantId, kind, id).ifEmpty { throw NotFoundException("No existe esa configuración.") }
    }

    // ---- interno ----
    private suspend fun <P : Any> create(caller: Caller, kind: ConfigKind, check: suspend () -> P, name: (P) -> String, insert: suspend (Configured<P>) -> Unit): Configured<P> =
        gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
            catalog.lock(caller.tenantId)
            val plan = check()
            add(caller, actor, kind, plan, name(plan), insert)
        }

    private suspend fun <P : Any> add(caller: Caller, actor: Actor, kind: ConfigKind, plan: P, name: String, insert: suspend (Configured<P>) -> Unit): Configured<P> {
        val created = Configured(UUID.randomUUID(), plan, 1)
        insert(created)
        journal.configured(caller, actor, kind, created.id, name, plan, 1, created = true)
        return created
    }

    private suspend fun <P : Any> update(
        caller: Caller, kind: ConfigKind, id: UUID, version: Long, all: suspend () -> List<Configured<P>>, check: suspend (P) -> P, name: (P) -> String, save: suspend (Configured<P>) -> Boolean,
    ): Configured<P> = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        catalog.lock(caller.tenantId)
        val before = all().find { it.id == id } ?: throw NotFoundException("No existe esa configuración.")
        val plan = check(before.plan)
        if (!save(Configured(id, plan, version))) throw staleVersion()
        journal.configured(caller, actor, kind, id, name(plan), plan, version + 1, created = false)
        Configured(id, plan, version + 1)
    }

    private companion object {
        val SUGGESTED_PAUSES = listOf(PausePlan("Descanso", 15), PausePlan("Almuerzo", 60), PausePlan("Capacitación"), PausePlan("Reunión"), PausePlan("Problema técnico"))
        val SUGGESTED_DISPOSITIONS = listOf(
            DispositionPlan(name = "Venta", category = "Contacto efectivo", result = DispositionResult.SUCCESS) to emptyList(),
            DispositionPlan(name = "Consulta resuelta", category = "Contacto efectivo", result = DispositionResult.SUCCESS) to emptyList(),
            DispositionPlan(name = "Volver a llamar", category = "Contacto efectivo", result = DispositionResult.CALLBACK) to emptyList(),
            DispositionPlan(name = "No le interesa", category = "Contacto efectivo", result = DispositionResult.REFUSED) to listOf("Precio", "Ya tiene el producto", "No confía", "Otro motivo"),
            DispositionPlan(name = "Pide que no le llamen", category = "Contacto efectivo", result = DispositionResult.DO_NOT_CALL) to emptyList(),
            DispositionPlan(name = "No contesta", category = "Sin contacto", result = DispositionResult.NOT_REACHED) to emptyList(),
            DispositionPlan(name = "Ocupado", category = "Sin contacto", result = DispositionResult.NOT_REACHED, retryMinutes = 30) to emptyList(),
            DispositionPlan(name = "Número equivocado", category = "Sin contacto", result = DispositionResult.WRONG_NUMBER) to emptyList(),
        )
    }
}
