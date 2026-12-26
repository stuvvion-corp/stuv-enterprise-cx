package org.stuvvion.cx.intelligence.adapter

import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.intelligence.application.AiOutcome
import org.stuvvion.cx.intelligence.application.AssistantService
import org.stuvvion.cx.intelligence.application.Listener
import org.stuvvion.cx.intelligence.application.ProposalStatus
import org.stuvvion.cx.intelligence.application.QualityService
import org.stuvvion.cx.intelligence.application.SpeechService
import org.stuvvion.cx.intelligence.domain.ScorecardPlan
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.intelligence.domain.TopicPlan
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.domain.Caller

data class ReplyRequest(val wish: String? = null)
data class OutcomeRequest(val outcome: AiOutcome)

@RestController
@RequestMapping("/api/v1/assistance")
class AssistanceController(private val assistant: AssistantService) {
    @GetMapping suspend fun standing(caller: Caller) = assistant.standing(caller)
    @GetMapping("/conversations/{id}/templates") suspend fun templates(caller: Caller, @PathVariable id: UUID) = assistant.templates(caller, id)
    /** Un borrador: enviarlo es otra acción, de una persona. */
    @PostMapping("/conversations/{id}/reply") suspend fun reply(caller: Caller, @PathVariable id: UUID, @RequestBody(required = false) b: ReplyRequest?) = assistant.reply(caller, id, b?.wish)
    @PostMapping("/conversations/{id}/summary") suspend fun conversation(caller: Caller, @PathVariable id: UUID) = assistant.summarize(caller, SubjectKind.CHAT, id)
    @PostMapping("/calls/{id}/summary") suspend fun call(caller: Caller, @PathVariable id: UUID) = assistant.summarize(caller, SubjectKind.CALL, id)
    @GetMapping("/uses") suspend fun uses(caller: Caller, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int) = assistant.history(caller, after, limit)
    @PostMapping("/uses/{id}/outcome") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun outcome(caller: Caller, @PathVariable id: UUID, @RequestBody b: OutcomeRequest) = assistant.setOutcome(caller, id, b.outcome)
}

data class ChangeTopicRequest(val plan: TopicPlan, val version: Long)

@RestController
@RequestMapping("/api/v1/speech")
class SpeechController(private val speech: SpeechService) {
    @GetMapping("/topics") suspend fun topics(caller: Caller) = speech.topics(caller)
    @PostMapping("/topics") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody plan: TopicPlan) = speech.create(caller, plan)
    @PutMapping("/topics/{id}") suspend fun change(caller: Caller, @PathVariable id: UUID, @RequestBody b: ChangeTopicRequest) = speech.change(caller, id, b.plan, b.version)

    @GetMapping("/report")
    suspend fun report(caller: Caller, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?, @RequestParam(required = false) kind: SubjectKind?) = speech.report(caller, from, to, kind)

    @GetMapping("/dialogues")
    suspend fun dialogues(
        caller: Caller, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?, @RequestParam(required = false) kind: SubjectKind?, @RequestParam(required = false) topicId: UUID?,
        @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = speech.page(caller, from, to, kind, topicId, after, limit)

    @GetMapping("/calls/{interactionId}/transcript") suspend fun transcript(caller: Caller, @PathVariable interactionId: UUID) = speech.transcript(caller, interactionId)
}

data class ChangeScorecardRequest(val plan: ScorecardPlan, val version: Long)
data class VersionRequest(val version: Long)
data class ConfirmProposalRequest(val score: Int, val comment: String, val version: Long)
data class DiscardProposalRequest(val reason: String, val version: Long)

@RestController
@RequestMapping("/api/v1/quality")
class QualityController(private val quality: QualityService) {
    @GetMapping("/scorecards") suspend fun scorecards(caller: Caller) = quality.scorecards(caller)
    @PostMapping("/scorecards") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody plan: ScorecardPlan) = quality.create(caller, plan)
    @PutMapping("/scorecards/{id}") suspend fun change(caller: Caller, @PathVariable id: UUID, @RequestBody b: ChangeScorecardRequest) = quality.change(caller, id, b.plan, b.version)

    @GetMapping("/proposals") suspend fun proposals(caller: Caller, @RequestParam(required = false) status: ProposalStatus?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int) = quality.page(caller, status, after, limit)
    @GetMapping("/proposals/{id}") suspend fun proposal(caller: Caller, @PathVariable id: UUID) = quality.find(caller, id)
    @PostMapping("/proposals/{id}/answers") suspend fun answers(caller: Caller, @PathVariable id: UUID, @RequestBody b: VersionRequest) = quality.answerQuestions(caller, id, b.version)
    @PostMapping("/proposals/{id}/confirmation") suspend fun confirm(caller: Caller, @PathVariable id: UUID, @RequestBody b: ConfirmProposalRequest) = quality.confirm(caller, id, b.score, b.comment, b.version)
    @PostMapping("/proposals/{id}/discard") suspend fun discard(caller: Caller, @PathVariable id: UUID, @RequestBody b: DiscardProposalRequest) = quality.discard(caller, id, b.reason, b.version)
}

@Component
@RunsIn(ProcessRole.JOBS)
@ConditionalOnProperty("cx.intelligence.enabled")
class ListenerSchedule(private val listener: Listener) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "\${cx.intelligence.listen-interval}", fixedDelayString = "\${cx.intelligence.listen-interval}")
    suspend fun run() {
        try { listener.run() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("listening step failed: {}", e.javaClass.name) }
    }
}
