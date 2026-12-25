package org.stuvvion.cx.intelligence.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.intelligence.domain.Finding
import org.stuvvion.cx.intelligence.domain.FindingStatus
import org.stuvvion.cx.intelligence.domain.Observation
import org.stuvvion.cx.intelligence.domain.Period
import org.stuvvion.cx.intelligence.domain.Watched
import org.stuvvion.cx.intelligence.domain.anomaly
import org.stuvvion.cx.intelligence.domain.backlog
import org.stuvvion.cx.intelligence.domain.callWindow
import org.stuvvion.cx.intelligence.domain.customerHealth
import org.stuvvion.cx.intelligence.domain.reconciliationRate
import org.stuvvion.cx.intelligence.domain.rejectedRows
import org.stuvvion.cx.intelligence.domain.repeatedGap
import org.stuvvion.cx.intelligence.domain.silence
import org.stuvvion.cx.intelligence.domain.stuckStatus
import org.stuvvion.cx.intelligence.domain.train
import org.stuvvion.cx.intelligence.domain.unbilled
import org.stuvvion.cx.intelligence.domain.unmapped
import org.stuvvion.cx.intelligence.domain.uselessAttempts
import org.stuvvion.cx.intelligence.domain.weakCampaigns
import org.stuvvion.cx.shared.application.TenantTransaction

/** Quién figura en lo que CX anota solo. */
const val SYSTEM = "sistema"

/**
 * El trabajo en segundo plano. Cada pocos minutos pone al día las sumas de ayer y hoy. La primera vez de cada día repasa los últimos meses
 * (un lead de hace semanas puede convertirse hoy), busca hallazgos y revisa los modelos.
 */
class Analyst(
    private val metrics: MetricRepository, private val observatory: Observatory, private val findings: FindingRepository, private val models: LeadModelRepository, private val region: RegionalPolicy,
    private val events: EventPublisher, private val tx: TenantTransaction, private val clock: Clock,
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
        val now = clock.instant()
        val (zone, last) = tx.inTenant(tenantId) { ZoneId.of(region.timezone()) to metrics.refreshed(tenantId) }
        val today = now.atZone(zone).toLocalDate()
        if (last?.reviewedOn == today) {
            locked(tenantId) { rebuild(tenantId, Period(today.minusDays(1), today), zone, today, now) }
            score(tenantId, now)
            return
        }
        val first = tx.inTenant(tenantId) { metrics.firstDay(tenantId, zone) } ?: return
        // La primera vez, toda la historia (hasta dos años); después, lo que todavía puede cambiar.
        val from = maxOf(first, today.minusDays(if (last == null) HISTORY else maxOf(REVIEW, Period(last.reviewedOn, today).days)))
        // Por meses, para no tener una transacción larga abierta.
        for (start in generateSequence(from) { it.plusDays(CHUNK) }.takeWhile { it <= today })
            if (!locked(tenantId) { metrics.rebuild(tenantId, Period(start, minOf(start.plusDays(CHUNK - 1), today)), zone) }) return
        locked(tenantId) { detect(tenantId, today, zone, now) }
        learn(tenantId, now)
        // Al final: si algo de lo anterior falla, se repite entero en la siguiente vuelta.
        tx.inTenant(tenantId) { metrics.saveRefresh(tenantId, Refresh(today, now)) }
    }

    private suspend fun rebuild(tenantId: UUID, period: Period, zone: ZoneId, today: LocalDate, now: Instant) {
        metrics.rebuild(tenantId, period, zone)
        metrics.saveRefresh(tenantId, Refresh(today, now))
    }

    private suspend fun locked(tenantId: UUID, step: suspend () -> Unit): Boolean = tx.inTenant(tenantId) { metrics.tryLock(tenantId).also { if (it) step() } }

    // ---- hallazgos ----
    private suspend fun detect(tenantId: UUID, today: LocalDate, zone: ZoneId, now: Instant) {
        val seen = observe(tenantId, today, zone, now)
        val open = findings.open(tenantId).associateBy { it.seen.institutionId to it.seen.key }
        val silenced = findings.decided(tenantId, now - LONGEST_SILENCE).filter { it.closedAt!! + silence(it.status) > now }.map { it.seen.institutionId to it.seen.key }.toSet()
        for (observation in seen) {
            val id = observation.institutionId to observation.key
            val known = open[id]
            when {
                known != null -> findings.update(tenantId, known.copy(seen = observation, lastSeenAt = now))
                id !in silenced -> open(tenantId, Finding(UUID.randomUUID(), observation, now, now))
            }
        }
        val current = seen.map { it.institutionId to it.key }.toSet()
        for ((id, finding) in open) if (id !in current && finding.lastSeenAt + finding.seen.kind.lingers <= now)
            findings.update(tenantId, finding.close(FindingStatus.EXPIRED, "Dejó de ocurrir.", null, SYSTEM, now))
    }

    private suspend fun open(tenantId: UUID, finding: Finding) {
        findings.insert(tenantId, finding)
        val seen = finding.seen
        events.publish(DomainEvent(
            tenantId, "FindingOpened", finding.id, SYSTEM, "hallazgo-${finding.id}",
            mapOf("kind" to seen.kind.name, "area" to seen.kind.area.name, "severity" to seen.severity.name, "title" to seen.title, "institutionId" to seen.institutionId, "customerId" to null),
        ))
    }

    private suspend fun observe(tenantId: UUID, today: LocalDate, zone: ZoneId, now: Instant): List<Observation> = buildList {
        fun ago(days: Long) = now - Duration.ofDays(days)
        val yesterday = today.minusDays(1)
        val series = metrics.series(tenantId, Period(today.minusDays(58), yesterday), Watched.entries.flatMap { listOfNotNull(it.kpi.metric, it.kpi.over) }.toSet())
        for (s in series) Watched.entries.mapNotNullTo(this) { anomaly(it, s, yesterday) }
        observatory.callHours(tenantId, ago(60), zone).mapNotNullTo(this, ::callWindow)
        observatory.callAttempts(tenantId, ago(60)).mapNotNullTo(this, ::uselessAttempts)
        observatory.campaignYields(tenantId, ago(180)).groupBy { it.institutionId }.values.flatMapTo(this, ::weakCampaigns)
        observatory.queueFlows(tenantId, ago(28), now).mapNotNullTo(this, ::backlog)
        observatory.statusDwells(tenantId, today).mapNotNullTo(this, ::stuckStatus)
        observatory.unmapped(tenantId, now).mapNotNullTo(this, ::unmapped)
        observatory.reconciliations(tenantId, today.minusDays(400)).groupBy { it.institutionId }.values.mapNotNullTo(this) { reconciliationRate(it) }
        observatory.repeatedGaps(tenantId, today.minusDays(90)).mapNotNullTo(this, ::repeatedGap)
        observatory.unbilled(tenantId, today.minusDays(7)).mapNotNullTo(this, ::unbilled)
        observatory.templateRejects(tenantId, ago(30)).mapNotNullTo(this, ::rejectedRows)
        observatory.customerHealth(tenantId, ago(14)).flatMapTo(this, ::customerHealth)
    }

    // ---- modelos ----
    private suspend fun learn(tenantId: UUID, now: Instant) {
        val current = tx.inTenant(tenantId) { models.current(tenantId) }.associateBy { it.institutionId }
        for (owner in tx.inTenant(tenantId) { models.owners(tenantId) }) {
            val last = current[owner]
            if (last != null && last.trainedAt + RETRAIN > now) continue
            val leads = tx.inTenant(tenantId) { models.finished(tenantId, owner, now - Duration.ofDays(540)) }
            // Entrenar es solo cálculo: fuera de la transacción y de los hilos que atienden peticiones.
            val training = withContext(Dispatchers.Default) { train(leads) }
            // Sin datos nuevos que contar, no se guarda otra vez «faltan datos».
            if (last != null && last.training.model == null && training.model == null && last.training.samples == training.samples) continue
            locked(tenantId) { models.insert(tenantId, owner, training, now) }
        }
        score(tenantId, now)
    }

    private suspend fun score(tenantId: UUID, now: Instant) {
        val current = tx.inTenant(tenantId) { models.current(tenantId) }
        tx.inTenant(tenantId) { models.forget(tenantId, current.filter { it.training.model == null }.map { it.institutionId }) }
        for (view in current) {
            val model = view.training.model ?: continue
            var rounds = 0
            while (rounds++ < 200) {
                val scored = tx.inTenant(tenantId) {
                    val leads = models.unscored(tenantId, view.institutionId, view.number, BATCH)
                    models.save(tenantId, view.number, leads.map { Triple(it, model.probability(it), model.reasons(it)) }, now)
                    leads.size
                }
                if (scored < BATCH) break
            }
        }
    }

    private companion object {
        const val HISTORY = 730L
        const val REVIEW = 90L
        const val CHUNK = 31L
        const val BATCH = 500
        val RETRAIN: Duration = Duration.ofDays(7)
        val LONGEST_SILENCE: Duration = Duration.ofDays(30)
    }
}
