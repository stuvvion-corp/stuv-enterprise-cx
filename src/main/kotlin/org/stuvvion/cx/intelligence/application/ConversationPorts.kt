package org.stuvvion.cx.intelligence.application

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.reflect.KClass
import org.stuvvion.cx.intelligence.domain.CriterionResult
import org.stuvvion.cx.intelligence.domain.Dialogue
import org.stuvvion.cx.intelligence.domain.Scorecard
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.intelligence.domain.Talk
import org.stuvvion.cx.intelligence.domain.Topic
import org.stuvvion.cx.intelligence.domain.TopicHit
import org.stuvvion.cx.intelligence.domain.Turn
import org.stuvvion.cx.shared.application.StoredContent
import org.stuvvion.cx.shared.domain.InstitutionScope

// ---- proveedores ----
enum class AiPurpose { REPLY, SUMMARY, QUALITY }

/** [schema] = JSON Schema de la respuesta. [thorough] = conviene que piense más aunque tarde. [version] cambia cada vez que cambian las instrucciones. */
data class Prompt(val version: String, val instructions: String, val material: String, val schema: Map<String, Any>, val thorough: Boolean = false)

/** [value] null = el modelo no quiso responder. [model] = el que respondió de verdad. */
data class Completion<T>(val value: T?, val model: String, val inputTokens: Long, val outputTokens: Long)

/** Un modelo de lenguaje. Nunca recibe herramientas: solo puede devolver texto. */
interface LanguageModel {
    val ready: Boolean
    val name: String
    suspend fun <T : Any> ask(prompt: Prompt, type: KClass<T>): Completion<T>
}

data class Heard(val turns: List<Turn>, val separated: Boolean)

/** De una grabación a texto. */
interface Transcriber {
    val ready: Boolean
    val name: String
    suspend fun transcribe(recording: StoredContent): Heard
}

// ---- uso de la IA ----
enum class AiStatus { PENDING, DONE, REFUSED, FAILED }
enum class AiOutcome { USED, EDITED, IGNORED }

data class AiUse(
    val id: UUID, val purpose: AiPurpose, val subjectKind: SubjectKind, val subjectId: UUID, val institutionId: UUID?, val requestedBy: String, val requestedAt: Instant, val promptVersion: String, val model: String,
    val status: AiStatus = AiStatus.PENDING, val inputTokens: Long? = null, val outputTokens: Long? = null, val millis: Long? = null, val output: Any? = null, val outcome: AiOutcome? = null,
)

interface AiUseRepository {
    suspend fun insert(tenantId: UUID, use: AiUse)
    suspend fun finish(tenantId: UUID, use: AiUse)
    suspend fun find(tenantId: UUID, id: UUID): AiUse?
    suspend fun since(tenantId: UUID, at: Instant): Int
    suspend fun page(tenantId: UUID, scope: InstitutionScope, after: UUID?, limit: Int): List<AiUse>
    suspend fun setOutcome(tenantId: UUID, id: UUID, outcome: AiOutcome)
    /** Borra las respuestas anteriores a [before]; queda constancia de que se pidieron. */
    suspend fun forgetOutputs(tenantId: UUID, before: Instant)
}

// ---- conversaciones ----
/** Una grabación por transcribir. */
data class PendingRecording(val id: UUID, val interactionId: UUID, val names: List<String>)

/** [from] a [to], ambos incluidos, en la zona del espacio. */
data class SpeechFilter(val from: LocalDate, val to: LocalDate, val zone: ZoneId, val scope: InstitutionScope, val kind: SubjectKind? = null, val topicId: UUID? = null)
data class TopicCount(val topicId: UUID, val name: String, val dialogues: Long, val share: Double, val previousShare: Double?)
data class TalkAverages(val calls: Long, val seconds: Double?, val silenceShare: Double?, val agentShare: Double?, val interruptions: Double?)
data class SpeechReport(val from: LocalDate, val to: LocalDate, val dialogues: Long, val topics: List<TopicCount>, val talk: TalkAverages)

data class DialogueTopic(val topicId: UUID, val name: String, val hits: Int, val quote: String)
data class DialogueRow(val id: UUID, val kind: SubjectKind, val subjectId: UUID, val institutionId: UUID?, val agentName: String?, val queueName: String?, val happenedAt: Instant, val talk: Talk?, val topics: List<DialogueTopic>)

interface DialogueRepository {
    /** Reserva hasta [limit] grabaciones terminadas desde [since]; ninguna otra réplica las recibe hasta [retryAt]. */
    suspend fun claimRecordings(tenantId: UUID, since: Instant, now: Instant, retryAt: Instant, limit: Int, engine: String): List<PendingRecording>
    suspend fun saveTranscript(tenantId: UUID, recordingId: UUID, heard: Heard, now: Instant)
    /** Se volverá a intentar, salvo que ya se haya intentado [attempts] veces. */
    suspend fun failTranscript(tenantId: UUID, recordingId: UUID, attempts: Int, retryAt: Instant, now: Instant)
    /** Una grabación borrada se lleva su transcripción y las frases que se citaron de ella. */
    suspend fun forgetDeleted(tenantId: UUID, now: Instant)
    /** Terminadas desde [since] y sin analizar, o analizadas antes del último cambio en los temas. Una llamada, cuando todas sus grabaciones están transcritas. */
    suspend fun toAnalyse(tenantId: UUID, since: Instant, limit: Int): List<Dialogue>
    /** Devuelve el identificador con que quedó. */
    suspend fun save(tenantId: UUID, dialogue: Dialogue, talk: Talk?, topics: List<TopicHit>, now: Instant): UUID
    suspend fun find(tenantId: UUID, id: UUID): Dialogue?
    suspend fun callOf(tenantId: UUID, interactionId: UUID): Dialogue?
    suspend fun report(tenantId: UUID, filter: SpeechFilter): SpeechReport
    suspend fun page(tenantId: UUID, filter: SpeechFilter, after: UUID?, limit: Int): List<DialogueRow>

    suspend fun topics(tenantId: UUID): List<Topic>
    suspend fun insertTopic(tenantId: UUID, topic: Topic, now: Instant)
    suspend fun updateTopic(tenantId: UUID, topic: Topic, now: Instant): Boolean
}

// ---- calidad ----
enum class ProposalStatus { PROPOSED, CONFIRMED, DISCARDED }

data class Proposal(
    val id: UUID, val dialogueId: UUID, val scorecardId: UUID, val scorecardVersion: Long, val results: List<CriterionResult>, val score: Int?, val createdAt: Instant, val status: ProposalStatus = ProposalStatus.PROPOSED,
    val finalScore: Int? = null, val note: String? = null, val decidedBy: String? = null, val decidedAt: Instant? = null, val version: Long = 1,
)
data class ProposalView(
    val proposal: Proposal, val kind: SubjectKind, val subjectId: UUID, val institutionId: UUID?, val agentId: UUID?, val agentName: String?, val queueName: String?, val scorecardName: String, val happenedAt: Instant,
)

interface QualityRepository {
    suspend fun scorecards(tenantId: UUID): List<Scorecard>
    suspend fun insert(tenantId: UUID, scorecard: Scorecard)
    suspend fun update(tenantId: UUID, scorecard: Scorecard): Boolean
    /** No hace nada si ya hay una propuesta de esa conversación. */
    suspend fun propose(tenantId: UUID, proposal: Proposal)
    suspend fun page(tenantId: UUID, scope: InstitutionScope, status: ProposalStatus?, after: UUID?, limit: Int): List<ProposalView>
    suspend fun find(tenantId: UUID, id: UUID): ProposalView?
    suspend fun update(tenantId: UUID, proposal: Proposal): Boolean
}
