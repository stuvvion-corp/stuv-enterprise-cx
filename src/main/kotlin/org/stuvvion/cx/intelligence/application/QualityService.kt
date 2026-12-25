package org.stuvvion.cx.intelligence.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.contactcenter.api.AttendedCalls
import org.stuvvion.cx.contactcenter.api.ContactDesk
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.intelligence.domain.Judge
import org.stuvvion.cx.intelligence.domain.Scorecard
import org.stuvvion.cx.intelligence.domain.ScorecardPlan
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.intelligence.domain.score
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Revisa todas las atenciones con las mismas reglas y propone una nota. La nota de una persona solo la pone otra persona. */
class QualityService(
    private val quality: QualityRepository, private val dialogues: DialogueRepository, private val calls: AttendedCalls, private val desk: ContactDesk, private val ai: AiDesk, private val institutions: Institutions,
    private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    // ---- pautas ----
    suspend fun scorecards(caller: Caller): List<Scorecard> = gate.allowAny(caller, setOf(Permission.CONTACT_SUPERVISE, Permission.CONTACT_MANAGE)) { quality.scorecards(caller.tenantId) }

    /** Rige para lo que termine desde ahora. */
    suspend fun create(caller: Caller, plan: ScorecardPlan): Scorecard = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        Scorecard(UUID.randomUUID(), checked(caller, plan), 1).also { quality.insert(caller.tenantId, it); record(caller, actor, "quality_scorecard.created", "quality_scorecard", it.id, null, mapOf("plan" to it.plan)) }
    }

    suspend fun change(caller: Caller, id: UUID, plan: ScorecardPlan, version: Long): Scorecard = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        val current = quality.scorecards(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa pauta.")
        val next = Scorecard(id, checked(caller, plan), version)
        if (next.plan.kind != current.plan.kind) throw InvalidInputException("Una pauta de llamadas no puede pasar a ser de conversaciones, ni al revés. Crea otra.")
        if (!quality.update(caller.tenantId, next)) throw staleVersion()
        record(caller, actor, "quality_scorecard.changed", "quality_scorecard", id, mapOf("plan" to current.plan), mapOf("plan" to next.plan))
        next.copy(version = version + 1)
    }

    // ---- propuestas ----
    suspend fun page(caller: Caller, status: ProposalStatus?, after: UUID?, limit: Int): List<ProposalView> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        quality.page(caller.tenantId, institutions.scope(caller, actor), status, after, limit.coerceIn(1, 200)).map { shown(actor, it) }
    }

    suspend fun find(caller: Caller, id: UUID): ProposalView = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor -> shown(actor, visible(caller, actor, id)) }

    /** La IA contesta las preguntas de la pauta. Se pide una por una: no se gasta en lo que nadie va a revisar. */
    suspend fun answerQuestions(caller: Caller, id: UUID, version: Long): ProposalView {
        val (use, prompt) = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
            val view = open(caller, actor, id, version)
            val questions = view.proposal.results.filter { it.judge == Judge.AI }
            if (questions.isEmpty()) throw ConflictException("La pauta no tiene preguntas para la IA.")
            val turns = dialogues.find(caller.tenantId, view.proposal.dialogueId)?.turns?.takeIf { it.isNotEmpty() } ?: throw ConflictException("Ya no se conserva lo que se dijo.")
            val prompt = qualityPrompt(turns, questions)
            ai.reserve(caller.tenantId, actor.email, AiPurpose.QUALITY, AiSubject(view.kind, view.subjectId, view.institutionId), prompt.version) to prompt
        }
        val answers = ai.ask(caller.tenantId, use, prompt, Verdicts::class).answers.associateBy { it.key }
        return gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
            val view = open(caller, actor, id, version)
            val results = view.proposal.results.map { r ->
                val verdict = answers[r.key]?.takeIf { r.judge == Judge.AI } ?: return@map r
                r.copy(met = when (verdict.answer) { Answer.YES -> true; Answer.NO -> false; Answer.UNKNOWN -> null }, evidence = verdict.evidence.take(500))
            }
            save(caller, view, view.proposal.copy(results = results, score = score(results)))
        }
    }

    /** La nota final puede ser otra. En una llamada queda como su evaluación definitiva. */
    suspend fun confirm(caller: Caller, id: UUID, score: Int, comment: String, version: Long): ProposalView = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        val view = open(caller, actor, id, version)
        if (score !in 0..100) throw InvalidInputException("La nota va de 0 a 100.")
        val note = requiredText(comment, "Comentario", 1000)
        if (view.agentId == actor.memberId) throw ForbiddenOperationException("No puedes evaluar tus propias atenciones.")
        if (view.kind == SubjectKind.CALL) calls.evaluate(caller, actor, view.subjectId, score, note)
        close(caller, actor, view, ProposalStatus.CONFIRMED, score, note)
    }

    suspend fun discard(caller: Caller, id: UUID, reason: String, version: Long): ProposalView = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        close(caller, actor, open(caller, actor, id, version), ProposalStatus.DISCARDED, null, requiredText(reason, "Motivo", 1000))
    }

    // ---- interno ----
    private suspend fun close(caller: Caller, actor: Actor, view: ProposalView, status: ProposalStatus, score: Int?, note: String): ProposalView {
        val saved = save(caller, view, view.proposal.copy(status = status, finalScore = score, note = note, decidedBy = actor.email, decidedAt = clock.instant()))
        record(
            caller, actor, "quality_proposal.${status.name.lowercase()}", "quality_proposal", view.proposal.id, mapOf("score" to view.proposal.score),
            mapOf("score" to score, "note" to note, "subject" to view.kind.name, "subjectId" to view.subjectId.toString()),
        )
        return shown(actor, saved)
    }

    private suspend fun save(caller: Caller, view: ProposalView, proposal: Proposal): ProposalView {
        if (!quality.update(caller.tenantId, proposal)) throw staleVersion()
        return view.copy(proposal = proposal.copy(version = proposal.version + 1))
    }

    private suspend fun open(caller: Caller, actor: Actor, id: UUID, version: Long): ProposalView {
        val view = visible(caller, actor, id)
        if (view.proposal.status != ProposalStatus.PROPOSED) throw ConflictException("Esa propuesta ya se decidió.")
        if (view.proposal.version != version) throw staleVersion()
        return view
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): ProposalView =
        quality.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa propuesta.")

    /** Las frases de una llamada son parte de su grabación. */
    private fun shown(actor: Actor, view: ProposalView) = if (view.kind == SubjectKind.CHAT || Permission.RECORDINGS_LISTEN in actor.permissions) view
        else view.copy(proposal = view.proposal.copy(results = view.proposal.results.map { it.copy(evidence = null) }))

    private suspend fun checked(caller: Caller, plan: ScorecardPlan): ScorecardPlan {
        if (!desk.queues(caller.tenantId).map { it.id }.containsAll(plan.queueIds)) throw InvalidInputException("Alguna de esas colas no existe.")
        return plan.checked()
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>?, after: Map<String, Any?>?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))
}
