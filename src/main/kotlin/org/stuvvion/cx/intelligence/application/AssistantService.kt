package org.stuvvion.cx.intelligence.application

import java.util.UUID
import org.stuvvion.cx.configuration.api.AiPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.intelligence.domain.Speaker
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.intelligence.domain.Turn
import org.stuvvion.cx.intelligence.domain.masked
import org.stuvvion.cx.intelligence.domain.ranked
import org.stuvvion.cx.omnichannel.api.ReadyText
import org.stuvvion.cx.omnichannel.api.WrittenConversation
import org.stuvvion.cx.omnichannel.api.WrittenConversations
import org.stuvvion.cx.contactcenter.api.AttendedCalls
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText

/** [Ready] = el servidor puede; [Allowed] = el espacio lo acepta. Hacen falta los dos. */
data class AiStanding(val aiReady: Boolean, val aiAllowed: Boolean, val model: String?, val today: Int, val dailyLimit: Int, val transcriptionReady: Boolean, val transcriptionAllowed: Boolean)
/** [useId] sirve para decir después qué se hizo con la respuesta. */
data class Suggestion<T>(val useId: UUID, val model: String, val content: T)

/** Ayuda a quien atiende. Propone textos y resúmenes: no envía ni cambia nada. */
class AssistantService(
    private val conversations: WrittenConversations, private val calls: AttendedCalls, private val dialogues: DialogueRepository, private val ai: AiDesk, private val uses: AiUseRepository, private val model: LanguageModel,
    private val transcriber: Transcriber, private val policy: AiPolicy, private val institutions: Institutions, private val gate: AccessGate,
) {
    suspend fun standing(caller: Caller): AiStanding = gate.allowAny(caller, setOf(Permission.CONTACT_AGENT, Permission.CONTACT_SUPERVISE, Permission.CONFIGURATION_READ, Permission.AUDIT_READ)) {
        AiStanding(model.ready, policy.aiAllowed(), model.name.takeIf { model.ready }, ai.today(caller.tenantId), policy.aiDailyRequests(), transcriber.ready, policy.transcriptionAllowed())
    }

    /** Plantillas que hablan de lo mismo que lo último que escribió la persona. Es una comparación de palabras: no usa la IA. */
    suspend fun templates(caller: Caller, id: UUID): List<ReadyText> = gate.allowAny(caller, ATTENDERS) { actor ->
        val c = conversation(caller, actor, id)
        val asked = c.messages.takeLastWhile { !it.fromTeam }.ifEmpty { c.messages.filter { !it.fromTeam }.takeLast(1) }.joinToString(" ") { it.text }
        ranked(asked, c.templates.map { it to "${it.name} ${it.text}" }).take(5)
    }

    suspend fun reply(caller: Caller, id: UUID, wish: String?): Suggestion<SuggestedReply> {
        val (use, prompt) = gate.allow(caller, Permission.CONTACT_AGENT) { actor ->
            val c = conversation(caller, actor, id)
            if (!c.mine) throw ConflictException("Solo puede pedir una respuesta quien atiende la conversación.")
            if (c.messages.none { !it.fromTeam }) throw ConflictException("La persona todavía no ha escrito nada.")
            val prompt = replyPrompt(c.turns(), c.channel, c.templates.take(20).map { it.text }, optionalText(wish, "Indicación", 500))
            ai.reserve(caller.tenantId, actor.email, AiPurpose.REPLY, AiSubject(SubjectKind.CHAT, id, c.institutionId), prompt.version) to prompt
        }
        return Suggestion(use.id, use.model, ai.ask(caller.tenantId, use, prompt, SuggestedReply::class))
    }

    suspend fun summarize(caller: Caller, kind: SubjectKind, id: UUID): Suggestion<DialogueSummary> {
        val (use, prompt) = if (kind == SubjectKind.CHAT) gate.allowAny(caller, ATTENDERS) { actor ->
            val c = conversation(caller, actor, id)
            reserveSummary(caller, actor, AiSubject(kind, id, c.institutionId), c.turns())
        } else gate.allow(caller, Permission.RECORDINGS_LISTEN) { actor ->
            val call = calls.attended(caller, actor, id) ?: throw NotFoundException("No existe esa llamada.")
            reserveSummary(caller, actor, AiSubject(kind, id, call.institutionId), dialogues.callOf(caller.tenantId, id)?.turns.orEmpty())
        }
        return Suggestion(use.id, use.model, ai.ask(caller.tenantId, use, prompt, DialogueSummary::class))
    }

    /** Qué hizo la persona con lo que se le propuso. Sirve para saber si la ayuda ayuda. */
    suspend fun setOutcome(caller: Caller, useId: UUID, outcome: AiOutcome) = gate.allowAny(caller, ATTENDERS) { actor ->
        val use = uses.find(caller.tenantId, useId) ?: throw NotFoundException("No existe esa consulta.")
        if (use.requestedBy != actor.email) throw ForbiddenOperationException("Esa consulta la hizo otra persona.")
        if (use.status != AiStatus.DONE) throw ConflictException("Esa consulta no llegó a tener respuesta.")
        uses.setOutcome(caller.tenantId, useId, outcome)
    }

    suspend fun history(caller: Caller, after: UUID?, limit: Int): List<AiUse> = gate.allow(caller, Permission.AUDIT_READ) { actor -> uses.page(caller.tenantId, institutions.scope(caller, actor), after, limit.coerceIn(1, 200)) }

    private suspend fun reserveSummary(caller: Caller, actor: Actor, subject: AiSubject, turns: List<Turn>): Pair<AiUse, Prompt> {
        if (turns.isEmpty()) throw ConflictException(if (subject.kind == SubjectKind.CALL) "Esa llamada no está transcrita." else "La conversación está vacía.")
        val prompt = summaryPrompt(turns)
        return ai.reserve(caller.tenantId, actor.email, AiPurpose.SUMMARY, subject, prompt.version) to prompt
    }

    private suspend fun conversation(caller: Caller, actor: Actor, id: UUID) = conversations.written(caller, actor, id) ?: throw NotFoundException("No existe esa conversación.")

    private fun WrittenConversation.turns(): List<Turn> = messages.map { m ->
        val at = m.at.toEpochMilli() - messages.first().at.toEpochMilli()
        Turn(if (m.fromTeam) Speaker.AGENT else Speaker.CUSTOMER, masked(m.text, names), at, at)
    }

    private companion object { val ATTENDERS = setOf(Permission.CONTACT_AGENT, Permission.CONTACT_SUPERVISE) }
}
