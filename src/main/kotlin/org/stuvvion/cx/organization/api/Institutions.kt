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
}
