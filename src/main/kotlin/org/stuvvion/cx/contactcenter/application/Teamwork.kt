package org.stuvvion.cx.contactcenter.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.contactcenter.domain.Agent
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.telecom.api.Telephony

/** Dos personas que hablan entre ellas, con o sin un cliente de por medio. Lo usan el escritorio y lo que cuenta la central. */
class Teamwork(private val desk: DeskRepository, private val telephony: Telephony) {
    /** Separa a [memberId] de su compañero, sea quien ayuda o quien recibe la ayuda. false = no hablaba con nadie. */
    suspend fun part(tenantId: UUID, memberId: UUID, now: Instant): Boolean {
        val agent = desk.lockAgent(tenantId, memberId, now)
        if (agent.state != AgentState.HELPING) return freeHelper(tenantId, memberId, now, back = true)
        val partner = desk.lockAgent(tenantId, agent.partnerId!!, now)
        if (partner.state == AgentState.HELPING) {
            telephony.rest(tenantId, partner.memberId)
            free(tenantId, partner, now)
        } else desk.lockWorkOf(tenantId, partner.memberId)?.let { telephony.dismiss(tenantId, it.id, back = true) }
        telephony.rest(tenantId, memberId)
        free(tenantId, agent, now)
        return true
    }

    /** Suelta a quien ayudaba a [memberId]. [back] = el cliente sigue y vuelve con él; si no, su llamada termina o cambia de manos. */
    suspend fun freeHelper(tenantId: UUID, memberId: UUID, now: Instant, back: Boolean = false): Boolean {
        val helper = desk.helperOf(tenantId, memberId)?.let { desk.lockAgent(tenantId, it, now) }?.takeIf { it.partnerId == memberId } ?: return false
        desk.lockWorkOf(tenantId, memberId)?.let { telephony.dismiss(tenantId, it.id, back) }
        telephony.rest(tenantId, helper.memberId)
        free(tenantId, helper, now)
        return true
    }

    suspend fun help(tenantId: UUID, agent: Agent): Help? {
        val helping = agent.state == AgentState.HELPING
        val colleague = (if (helping) agent.partnerId else desk.helperOf(tenantId, agent.memberId)) ?: return null
        val work = desk.workOf(tenantId, if (helping) colleague else agent.memberId)
        return Help(colleague, desk.nameOf(tenantId, colleague), !helping, work != null && telephony.voice(tenantId, work.interaction.id)?.joined == true, work?.interaction?.id, work?.customerName ?: work?.interaction?.phone)
    }

    private suspend fun free(tenantId: UUID, agent: Agent, now: Instant) = desk.saveState(tenantId, agent.become(AgentState.AVAILABLE, null, now), SYSTEM)

    private companion object { const val SYSTEM = "sistema" }
}
