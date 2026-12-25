package org.stuvvion.cx.contactcenter.application

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.contactcenter.api.ClosingAnswers
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.contactcenter.api.DispositionRef
import org.stuvvion.cx.contactcenter.api.FormFieldRef
import org.stuvvion.cx.contactcenter.api.FormRef
import org.stuvvion.cx.contactcenter.api.QueueRef
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.usableUnder
import org.stuvvion.cx.shared.domain.InvalidInputException

class ContactDeskService(private val catalog: CatalogRepository, private val desk: DeskRepository) : ContactDesk {
    override suspend fun queues(tenantId: UUID) = catalog.queues(tenantId).map { QueueRef(it.id, it.plan.name, it.plan.active, it.plan.agentIds) }

    override suspend fun queuesOf(tenantId: UUID, memberId: UUID): Set<UUID> {
        val skills = desk.skills(tenantId)[memberId].orEmpty()
        return catalog.queues(tenantId).filter { it.plan.active && memberId in it.plan.agentIds && skills.containsAll(it.plan.skills) }.map { it.id }.toSet()
    }

    override suspend fun checkIn(tenantId: UUID, memberId: UUID, now: Instant): Boolean {
        val agent = desk.lockAgent(tenantId, memberId, now)
        desk.seen(tenantId, memberId, now)
        return agent.state == AgentState.AVAILABLE
    }

    override suspend fun present(tenantId: UUID, now: Instant) = desk.seenSince(tenantId, now - PRESENCE)

    override suspend fun dispositionRoots(tenantId: UUID) = catalog.dispositions(tenantId).filter { it.plan.parentId == null }.map { it.id }.toSet()

    override suspend fun forms(tenantId: UUID, ids: Set<UUID>): List<FormRef> = if (ids.isEmpty()) emptyList() else catalog.forms(tenantId).filter { it.id in ids }
        .map { f -> FormRef(f.id, f.version, f.plan.name, f.plan.fields.map { FormFieldRef(it.key, it.label, it.type.name, it.required, it.options) }) }

    override suspend fun closing(tenantId: UUID, dispositionId: UUID, reason: String?, answers: Map<String, String>): ClosingAnswers {
        val plan = catalog.dispositions(tenantId).first { it.id == dispositionId }.plan
        val form = plan.formId?.let { id -> catalog.forms(tenantId).first { it.id == id } }
        if (form == null && answers.isNotEmpty()) throw InvalidInputException("Esta tipificación no tiene formulario.")
        return ClosingAnswers(plan.reason(reason), form?.id, form?.version, form?.plan?.answers(answers))
    }

    override suspend fun dispositions(tenantId: UUID, roots: Set<UUID>, day: LocalDate): List<DispositionRef> {
        return catalog.dispositions(tenantId).usableUnder(roots, day).map {
            DispositionRef(it.id, it.plan.parentId, it.plan.name, it.version, it.plan.result.name, it.plan.result == DispositionResult.SUCCESS, it.plan.result == DispositionResult.DO_NOT_CALL, it.plan.formId, it.plan.asksReason)
        }
    }

    private companion object { val PRESENCE: Duration = Duration.ofSeconds(90) }
}
