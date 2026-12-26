package org.stuvvion.cx.revenue.application

import java.util.UUID
import org.stuvvion.cx.documents.api.DocumentOwner
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.NotFoundException

/** El contrato firmado y sus anexos. Son internos: el portal bancario no los muestra. */
class ContractDocuments(private val contracts: ContractRepository, private val institutions: Institutions) : DocumentSubject {
    override val type = SubjectType.CONTRACT
    override val readers = Reach.STAFF
    override val writers = setOf(Permission.REVENUE_CONTRACTS)

    override suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner {
        val contract = contracts.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese contrato.")
        return DocumentOwner(contract.institutionId, null)
    }
}
