package org.stuvvion.cx.intelligence.application

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.contactcenter.api.AttendedCalls
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.intelligence.domain.SubjectKind
import org.stuvvion.cx.intelligence.domain.Talk
import org.stuvvion.cx.intelligence.domain.Topic
import org.stuvvion.cx.intelligence.domain.TopicPlan
import org.stuvvion.cx.intelligence.domain.Turn
import org.stuvvion.cx.intelligence.domain.talk
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

data class TranscriptView(val interactionId: UUID, val separated: Boolean, val turns: List<Turn>, val talk: Talk?)

/** De qué se habla en las llamadas y en las conversaciones escritas. */
class SpeechService(
    private val dialogues: DialogueRepository, private val calls: AttendedCalls, private val region: RegionalPolicy, private val institutions: Institutions, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun topics(caller: Caller): List<Topic> = gate.allowAny(caller, setOf(Permission.CONTACT_SUPERVISE, Permission.CONTACT_MANAGE)) { dialogues.topics(caller.tenantId) }

    /** Lo ya terminado en los últimos meses se vuelve a revisar con el tema nuevo. */
    suspend fun create(caller: Caller, plan: TopicPlan): Topic = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        if (dialogues.topics(caller.tenantId).size >= MAX_TOPICS) throw InvalidInputException("Máximo $MAX_TOPICS temas.")
        Topic(UUID.randomUUID(), plan.checked(), 1).also { dialogues.insertTopic(caller.tenantId, it, clock.instant()); record(caller, actor, "speech_topic.created", it.id, null, it.plan) }
    }

    suspend fun change(caller: Caller, id: UUID, plan: TopicPlan, version: Long): Topic = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        val current = dialogues.topics(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe ese tema.")
        val next = Topic(id, plan.checked(), version)
        if (!dialogues.updateTopic(caller.tenantId, next, clock.instant())) throw staleVersion()
        record(caller, actor, "speech_topic.changed", id, current.plan, next.plan)
        next.copy(version = version + 1)
    }

    suspend fun report(caller: Caller, from: LocalDate?, to: LocalDate?, kind: SubjectKind?): SpeechReport = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor -> dialogues.report(caller.tenantId, filter(caller, actor, from, to, kind, null)) }

    suspend fun page(caller: Caller, from: LocalDate?, to: LocalDate?, kind: SubjectKind?, topicId: UUID?, after: UUID?, limit: Int): List<DialogueRow> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        val rows = dialogues.page(caller.tenantId, filter(caller, actor, from, to, kind, topicId), after, limit.coerceIn(1, 200))
        // Una frase de una llamada es parte de su grabación.
        if (Permission.RECORDINGS_LISTEN in actor.permissions) rows else rows.map { row -> if (row.kind == SubjectKind.CALL) row.copy(topics = row.topics.map { it.copy(quote = "") }) else row }
    }

    /** Leerla equivale a escuchar la grabación: pide el mismo permiso y queda auditada. */
    suspend fun transcript(caller: Caller, interactionId: UUID): TranscriptView = gate.allow(caller, Permission.RECORDINGS_LISTEN) { actor ->
        calls.attended(caller, actor, interactionId) ?: throw NotFoundException("No existe esa llamada.")
        val dialogue = dialogues.callOf(caller.tenantId, interactionId) ?: throw NotFoundException("Esa llamada no está transcrita.")
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "transcript.read", "interaction", interactionId.toString()))
        TranscriptView(interactionId, dialogue.separated, dialogue.turns, dialogue.talk())
    }

    private suspend fun filter(caller: Caller, actor: Actor, from: LocalDate?, to: LocalDate?, kind: SubjectKind?, topicId: UUID?): SpeechFilter {
        val zone = ZoneId.of(region.timezone())
        val last = to ?: clock.instant().atZone(zone).toLocalDate()
        val first = from ?: last.minusDays(29)
        if (first > last || first < last.minusDays(366)) throw InvalidInputException("El periodo va de 1 a 366 días.")
        return SpeechFilter(first, last, zone, institutions.scope(caller, actor), kind, topicId)
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, before: TopicPlan?, after: TopicPlan) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "speech_topic", id.toString(), before?.audited(), after.audited()))

    private fun TopicPlan.audited() = mapOf("name" to name, "speaker" to speaker?.name, "phrases" to phrases, "active" to active)

    private companion object { const val MAX_TOPICS = 100 }
}
