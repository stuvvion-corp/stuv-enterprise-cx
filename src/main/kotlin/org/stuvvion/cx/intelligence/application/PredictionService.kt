package org.stuvvion.cx.intelligence.application

import java.util.UUID
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.intelligence.domain.readableReason
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.NotFoundException

/** Probabilidad de que un lead se convierta. Ordena el trabajo; no califica, no descarta y no cambia el puntaje por reglas. */
class PredictionService(private val models: LeadModelRepository, private val institutions: Institutions, private val gate: AccessGate) {
    /** El último entrenamiento de cada institución que la persona ve, sirviera o no. */
    suspend fun models(caller: Caller): List<LeadModelView> = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        val scope = institutions.scope(caller, actor)
        models.current(caller.tenantId).filter { scope.sees(it.institutionId) }
    }

    /** Leads abiertos, del más al menos probable. */
    suspend fun ranked(caller: Caller, limit: Int): List<LeadPrediction> = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        models.ranked(caller.tenantId, institutions.scope(caller, actor), limit.coerceIn(1, 200)).readable(caller.tenantId)
    }

    suspend fun of(caller: Caller, leadId: UUID): LeadPrediction = gate.allow(caller, Permission.GROWTH_READ) { actor ->
        val found = models.of(caller.tenantId, leadId)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("Ese lead no tiene probabilidad calculada.")
        listOf(found).readable(caller.tenantId).single()
    }

    private suspend fun List<LeadPrediction>.readable(tenantId: UUID): List<LeadPrediction> {
        val campaigns = if (isEmpty()) emptyMap() else models.campaignNames(tenantId)
        return map { p -> p.copy(reasons = p.reasons.map { readableReason(it, campaigns) }) }
    }
}
