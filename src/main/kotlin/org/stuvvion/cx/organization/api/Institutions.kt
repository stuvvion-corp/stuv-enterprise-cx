package org.stuvvion.cx.organization.api

import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Institutions {
    suspend fun scope(caller: Caller, actor: Actor): InstitutionScope
    /** Falla si [institutionId] no existe, está inactiva o queda fuera del alcance de quien actúa. */
    suspend fun requireUsable(caller: Caller, actor: Actor, institutionId: UUID?)
    /** Falla si [memberId] no puede hacerse cargo de algo de [institutionId]. */
    suspend fun requireAssignable(tenantId: UUID, memberId: UUID, institutionId: UUID?)
    /** ¿Puede [memberId] atender a clientes de [institutionId]? */
    suspend fun sees(tenantId: UUID, memberId: UUID, institutionId: UUID?): Boolean
    /** Personas no suspendidas que pueden atender a clientes de [institutionId]. Lo mismo que [sees], en una consulta. */
    suspend fun seenBy(tenantId: UUID, institutionId: UUID?): Set<UUID>
}

data class InstitutionRef(val id: UUID, val name: String)

/** Quién está autorizado en cada institución, para el portal bancario. Se llama dentro de la transacción del tenant. */
interface InstitutionAccess {
    /** Instituciones activas al alcance de quien actúa. */
    suspend fun usable(caller: Caller, actor: Actor): List<InstitutionRef>
    /** Instituciones de cada persona autorizada en alguna, también las inactivas. */
    suspend fun membersByInstitution(tenantId: UUID): Map<UUID, Set<UUID>>
    /** Autoriza a la persona en [institutionIds], todas al alcance de quien actúa. */
    suspend fun authorize(caller: Caller, actor: Actor, memberId: UUID, institutionIds: Set<UUID>)
}

data class AssignedCampaign(val id: UUID, val institutionId: UUID, val name: String, val active: Boolean)

/** Lo implementa cada contexto que tiene campañas. Se llama dentro de la transacción del tenant. */
interface AssignedCampaigns {
    /** Las campañas de [institutionIds]; nunca las propias del espacio. */
    suspend fun assignedTo(tenantId: UUID, institutionIds: Set<UUID>): List<AssignedCampaign>
}
