package org.stuvvion.cx.customer.application

import java.util.UUID
import org.stuvvion.cx.documents.api.DocumentOwner
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.NotFoundException

/** Documentos de la ficha: cédula, formularios firmados, comprobantes. */
class CustomerDocuments(private val customers: CustomerRepository, private val institutions: Institutions, private val events: EventPublisher) : DocumentSubject {
    override val type = SubjectType.CUSTOMER
    override val readers = setOf(Permission.CUSTOMERS_READ)
    override val writers = setOf(Permission.CUSTOMERS_MANAGE)

    override suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner {
        val found = customers.find(caller.tenantId, id)?.let { c -> c.mergedInto?.let { customers.find(caller.tenantId, it) } ?: c }
        if (found == null || !institutions.scope(caller, actor).sees(found.institutionId)) throw NotFoundException("No existe ese cliente.")
        return DocumentOwner(found.institutionId, found.id)
    }

    override suspend fun family(tenantId: UUID, id: UUID): Set<UUID> = customers.family(tenantId, id)

    override suspend fun attached(caller: Caller, actor: Actor, id: UUID, name: String, evidence: Boolean) =
        events.publish(DomainEvent(caller.tenantId, "DocumentAttached", id, actor.email, caller.correlationId, mapOf("customerId" to id, "detail" to name)))
}
