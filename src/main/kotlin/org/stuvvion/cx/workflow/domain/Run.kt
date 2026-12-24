package org.stuvvion.cx.workflow.domain

import java.time.Instant
import java.util.UUID

/** [plan] es el borrador; rige la versión [published], y solo si está [active]. [institutionId] null = para los datos de todas las instituciones. */
data class Workflow(
    val id: UUID, val institutionId: UUID?, val name: String, val plan: WorkflowPlan, val draftedBy: String, val published: Int?, val active: Boolean, val version: Long,
)

/** Una versión publicada no cambia: lo que se inició con ella termina con ella. */
data class PublishedVersion(val number: Int, val plan: WorkflowPlan, val draftedBy: String, val publishedBy: String, val publishedAt: Instant, val note: String)

enum class RunStatus { RUNNING, COMPLETED, FAILED, CANCELLED }

/**
 * [step] = el paso ya hecho cuyo final se espera: lo trae [signal], o el reloj al llegar [wakeAt]. null = todavía no empieza.
 * [depth] = cuántos flujos hay antes en la cadena que lo inició.
 */
data class Run(
    val id: UUID, val workflowId: UUID, val number: Int, val institutionId: UUID?, val customerId: UUID?, val eventId: UUID?, val entityType: String, val entityId: UUID,
    val facts: Map<String, String>, val depth: Int, val startedBy: String, val startedAt: Instant, val status: RunStatus, val step: String?, val workItemId: UUID?,
    val signal: Outcome?, val wakeAt: Instant?, val attempts: Int, val error: String?, val endedAt: Instant?,
)

data class RunEntry(val seq: Long, val step: String?, val text: String, val at: Instant, val actor: String)

enum class ApprovalStatus { PENDING, APPROVED, REJECTED, EXPIRED, CANCELLED }

data class Approval(
    val id: UUID, val runId: UUID, val institutionId: UUID?, val title: String, val text: String?, val approverIds: Set<UUID>, val status: ApprovalStatus, val requestedAt: Instant, val dueAt: Instant?,
    val decidedAt: Instant? = null, val decidedBy: String? = null, val note: String? = null,
)
