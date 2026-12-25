package org.stuvvion.cx.backoffice.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.documents.api.DocumentOwner
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.NotFoundException

/** Respaldos de un caso, también después de resolverlo. */
class CaseDocuments(private val cases: CaseRepository, private val institutions: Institutions, private val clock: Clock) : DocumentSubject {
    override val type = SubjectType.CASE
    override val readers = Reach.STAFF + Permission.CASES_WORK
    override val writers = setOf(Permission.CASES_WORK)

    override suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner {
        val case = cases.find(caller.tenantId, id)?.case?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese caso.")
        return DocumentOwner(case.institutionId, case.customerId)
    }

    override suspend fun attached(caller: Caller, actor: Actor, id: UUID, name: String, evidence: Boolean) = cases.append(caller.tenantId, id, "Se adjuntó «$name»", clock.instant(), actor.email)
}

/** Guías firmadas y fotos de una entrega. */
class DeliveryDocuments(private val deliveries: DeliveryRepository, private val operations: OperationRepository, private val institutions: Institutions) : DocumentSubject {
    override val type = SubjectType.DELIVERY
    override val readers = Reach.STAFF
    override val writers = setOf(Permission.BACKOFFICE_OPERATE)

    override suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner {
        val operation = deliveries.find(caller.tenantId, id)?.let { operations.find(caller.tenantId, it.operationId) }?.operation
        if (operation == null || !institutions.scope(caller, actor).sees(operation.institutionId)) throw NotFoundException("No existe esa entrega.")
        return DocumentOwner(operation.institutionId, operation.customerId)
    }
}
