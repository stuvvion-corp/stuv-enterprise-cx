package org.stuvvion.cx.operations.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.documents.api.DocumentOwner
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.operations.domain.EntryKind
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException

/** Archivos de una tarea. Los que se suben como evidencia valen para las colas que la exigen. */
class TaskDocuments(private val tasks: TaskService, private val items: WorkItemRepository, private val clock: Clock) : DocumentSubject {
    override val type = SubjectType.TASK
    override val readers = setOf(Permission.TASKS_WORK, Permission.TASKS_SUPERVISE)
    override val writers = readers

    override suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner {
        val item = tasks.reachable(caller, actor, id)
        if (writing && item.status.closed) throw ConflictException("La tarea ya está cerrada.")
        return DocumentOwner(item.institutionId, item.customerId)
    }

    override suspend fun attached(caller: Caller, actor: Actor, id: UUID, name: String, evidence: Boolean) =
        items.append(caller.tenantId, id, if (evidence) EntryKind.EVIDENCE else EntryKind.NOTE, "Archivo: $name", clock.instant(), actor.email)
}
