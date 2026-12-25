package org.stuvvion.cx.intelligence.application

import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.stuvvion.cx.configuration.api.AiPolicy
import org.stuvvion.cx.configuration.api.RecordingPolicy
import org.stuvvion.cx.intelligence.domain.Turn
import org.stuvvion.cx.intelligence.domain.evaluate
import org.stuvvion.cx.intelligence.domain.masked
import org.stuvvion.cx.intelligence.domain.score
import org.stuvvion.cx.intelligence.domain.talk
import org.stuvvion.cx.intelligence.domain.topics
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.telecom.api.Telephony

/** En segundo plano: transcribe las llamadas terminadas, busca los temas en todo lo que se dijo y propone una nota de calidad. */
class Listener(
    private val metrics: MetricRepository, private val dialogues: DialogueRepository, private val quality: QualityRepository, private val uses: AiUseRepository, private val transcriber: Transcriber, private val telephony: Telephony,
    private val policy: AiPolicy, private val retention: RecordingPolicy, private val tx: TenantTransaction, private val clock: Clock,
) {
    /** El fallo de un espacio no detiene a los demás. */
    suspend fun run() {
        var failure: Exception? = null
        for (tenant in metrics.tenants()) try {
            work(tenant)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        failure?.let { throw it }
    }

    suspend fun work(tenantId: UUID) {
        tx.inTenant(tenantId) {
            dialogues.forgetDeleted(tenantId, clock.instant())
            uses.forgetOutputs(tenantId, clock.instant() - Duration.ofDays(retention.recordingDays().toLong()))
        }
        transcribe(tenantId)
        var rounds = 0
        while (rounds++ < MAX_ROUNDS && analyse(tenantId) == BATCH) Unit
    }

    private suspend fun transcribe(tenantId: UUID) {
        if (!transcriber.ready) return
        val now = clock.instant()
        val claimed = tx.inTenant(tenantId) { if (policy.transcriptionAllowed()) dialogues.claimRecordings(tenantId, now - BACKLOG, now, now + PATIENCE, PER_RUN, transcriber.name) else emptyList() }
        for (pending in claimed) {
            val heard = try {
                val file = tx.inTenant(tenantId) { telephony.recordingFile(tenantId, pending.interactionId, pending.id) } ?: error("sin archivo")
                transcriber.transcribe(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tx.inTenant(tenantId) { dialogues.failTranscript(tenantId, pending.id, ATTEMPTS, clock.instant() + RETRY, clock.instant()) }
                continue
            }
            // Los datos personales no llegan a la base.
            val clean = heard.turns.map { t: Turn -> t.copy(text = masked(t.text, pending.names)) }
            tx.inTenant(tenantId) { dialogues.saveTranscript(tenantId, pending.id, heard.copy(turns = clean), clock.instant()) }
        }
    }

    private suspend fun analyse(tenantId: UUID): Int = tx.inTenant(tenantId) {
        // Otra réplica puede estar en ello; lo que falte lo hará ella o la siguiente vuelta.
        if (!metrics.tryLock(tenantId)) return@inTenant 0
        val now = clock.instant()
        val topics = dialogues.topics(tenantId).filter { it.plan.active }
        // La pauta de una cola concreta gana a la general.
        val scorecards = quality.scorecards(tenantId).sortedByDescending { it.plan.queueIds.isNotEmpty() }
        val found = dialogues.toAnalyse(tenantId, now - REVIEW, BATCH)
        for (d in found) {
            val id = dialogues.save(tenantId, d, d.talk(), d.topics(topics), now)
            if (d.turns.isEmpty() || d.agentId == null || d.happenedAt < now - FRESH) continue
            val card = scorecards.firstOrNull { it.fits(d) } ?: continue
            val results = card.evaluate(d)
            quality.propose(tenantId, Proposal(UUID.randomUUID(), id, card.id, card.version, results, score(results), now))
        }
        found.size
    }

    private companion object {
        const val PER_RUN = 20
        const val BATCH = 200
        const val MAX_ROUNDS = 200
        const val ATTEMPTS = 3
        val BACKLOG: Duration = Duration.ofDays(7)
        /** Una transcripción que no terminó en este tiempo se da por perdida y se repite. */
        val PATIENCE: Duration = Duration.ofHours(2)
        val RETRY: Duration = Duration.ofMinutes(15)
        val REVIEW: Duration = Duration.ofDays(90)
        /** No se proponen notas de lo que ocurrió mucho antes de que existiera la pauta. */
        val FRESH: Duration = Duration.ofDays(7)
    }
}
