package org.stuvvion.cx.contactcenter.application

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.contactcenter.api.DispositionRef
import org.stuvvion.cx.contactcenter.api.QueueRef
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.DispositionResult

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

    override suspend fun dispositions(tenantId: UUID, roots: Set<UUID>, day: LocalDate): List<DispositionRef> {
        val usable = catalog.dispositions(tenantId).filter { it.plan.usableOn(day) }
        val valid = usable.filter { it.id in roots }.map { it.id }.toSet()
        return usable.filter { it.id in valid || it.plan.parentId in valid }.map {
            DispositionRef(it.id, it.plan.parentId, it.plan.name, it.version, it.plan.result.name, it.plan.result == DispositionResult.SUCCESS, it.plan.result == DispositionResult.DO_NOT_CALL)
        }
    }

    private companion object { val PRESENCE: Duration = Duration.ofSeconds(90) }
}
