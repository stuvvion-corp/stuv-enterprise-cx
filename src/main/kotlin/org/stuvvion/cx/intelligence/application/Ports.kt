package org.stuvvion.cx.intelligence.application

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.intelligence.domain.CampaignAttempts
import org.stuvvion.cx.intelligence.domain.CampaignHours
import org.stuvvion.cx.intelligence.domain.CampaignYield
import org.stuvvion.cx.intelligence.domain.CustomerHealth
import org.stuvvion.cx.intelligence.domain.DailySeries
import org.stuvvion.cx.intelligence.domain.Dimension
import org.stuvvion.cx.intelligence.domain.Finding
import org.stuvvion.cx.intelligence.domain.FindingKind
import org.stuvvion.cx.intelligence.domain.FindingStatus
import org.stuvvion.cx.intelligence.domain.LeadFacts
import org.stuvvion.cx.intelligence.domain.Metric
import org.stuvvion.cx.intelligence.domain.Period
import org.stuvvion.cx.intelligence.domain.QueueFlow
import org.stuvvion.cx.intelligence.domain.ReconciliationRate
import org.stuvvion.cx.intelligence.domain.RepeatedGap
import org.stuvvion.cx.intelligence.domain.StatusDwell
import org.stuvvion.cx.intelligence.domain.TemplateRejects
import org.stuvvion.cx.intelligence.domain.Training
import org.stuvvion.cx.intelligence.domain.Unbilled
import org.stuvvion.cx.intelligence.domain.Unmapped
import org.stuvvion.cx.shared.domain.InstitutionScope

typealias Sums = Map<Metric, BigDecimal>

/** [reviewedOn] = último día en que se repasó todo. */
data class Refresh(val reviewedOn: LocalDate, val refreshedAt: Instant)

/** Lo que se pide a las sumas. [institutionId] acota a una; [ownOnly], a lo propio del espacio. Sin ninguno, todo lo que alcanza [scope]. */
data class MetricQuery(val period: Period, val scope: InstitutionScope, val institutionId: UUID? = null, val ownOnly: Boolean = false)

/** [label] null = el registro ya no tiene nombre que mostrar. */
data class EntitySums(val entity: String?, val label: String?, val sums: Sums)

/** Llamadas que entraron a una cola en media hora de un día de la semana (1 = lunes), sumadas en todo el periodo. */
data class SlotLoad(val weekday: Int, val slot: Int, val calls: Long)
data class QueueLoad(val name: String, val slaSeconds: Int, val slaTarget: Int, val handleSeconds: Double?, val firstDay: LocalDate?, val slots: List<SlotLoad>)

interface MetricRepository {
    suspend fun tenants(): List<UUID>
    /** false = otra réplica ya está en ello. Dura lo que la transacción. */
    suspend fun tryLock(tenantId: UUID): Boolean
    suspend fun refreshed(tenantId: UUID): Refresh?
    suspend fun saveRefresh(tenantId: UUID, refresh: Refresh)
    /** Primer día con algo que contar; null = el espacio está vacío. */
    suspend fun firstDay(tenantId: UUID, zone: ZoneId): LocalDate?
    /** Rehace las sumas de esos días desde los datos originales. */
    suspend fun rebuild(tenantId: UUID, period: Period, zone: ZoneId)
    suspend fun totals(tenantId: UUID, query: MetricQuery): Sums
    suspend fun daily(tenantId: UUID, query: MetricQuery, metrics: Set<Metric>): Map<LocalDate, Sums>
    suspend fun by(tenantId: UUID, query: MetricQuery, dimension: Dimension, metrics: Set<Metric>): List<EntitySums>
    /** Una serie por institución, y otra con lo propio del espacio. */
    suspend fun series(tenantId: UUID, period: Period, metrics: Set<Metric>): List<DailySeries>
    suspend fun load(tenantId: UUID, queueId: UUID, scope: InstitutionScope, period: Period, zone: ZoneId): QueueLoad?
}

/** Lo que miran los detectores. Todo separado por institución. */
interface Observatory {
    suspend fun callHours(tenantId: UUID, since: Instant, zone: ZoneId): List<CampaignHours>
    suspend fun callAttempts(tenantId: UUID, since: Instant): List<CampaignAttempts>
    suspend fun campaignYields(tenantId: UUID, since: Instant): List<CampaignYield>
    suspend fun queueFlows(tenantId: UUID, since: Instant, now: Instant): List<QueueFlow>
    suspend fun statusDwells(tenantId: UUID, today: LocalDate): List<StatusDwell>
    suspend fun unmapped(tenantId: UUID, now: Instant): List<Unmapped>
    suspend fun reconciliations(tenantId: UUID, since: LocalDate): List<ReconciliationRate>
    suspend fun repeatedGaps(tenantId: UUID, since: LocalDate): List<RepeatedGap>
    suspend fun unbilled(tenantId: UUID, activatedBefore: LocalDate): List<Unbilled>
    suspend fun templateRejects(tenantId: UUID, since: Instant): List<TemplateRejects>
    suspend fun customerHealth(tenantId: UUID, duplicatesBefore: Instant): List<CustomerHealth>
}

interface FindingRepository {
    suspend fun open(tenantId: UUID): List<Finding>
    /** Los que una persona cerró desde [since]. */
    suspend fun decided(tenantId: UUID, since: Instant): List<Finding>
    suspend fun page(tenantId: UUID, scope: InstitutionScope, kinds: Set<FindingKind>, status: FindingStatus?, after: UUID?, limit: Int): List<Finding>
    suspend fun find(tenantId: UUID, id: UUID): Finding?
    suspend fun insert(tenantId: UUID, finding: Finding)
    /** false si alguien lo cambió antes. */
    suspend fun update(tenantId: UUID, finding: Finding): Boolean
}

data class LeadModelView(val number: Int, val institutionId: UUID?, val trainedAt: Instant, val training: Training)

/** [score] = el puntaje por reglas, que no cambia. */
data class LeadPrediction(val leadId: UUID, val name: String, val institutionId: UUID?, val status: String, val owner: String?, val score: Int, val probability: Double, val reasons: List<String>, val model: Int, val computedAt: Instant)

interface LeadModelRepository {
    /** Instituciones con leads; null = los propios del espacio. */
    suspend fun owners(tenantId: UUID): List<UUID?>
    suspend fun current(tenantId: UUID): List<LeadModelView>
    /** Terminados, del más antiguo al más reciente; si son demasiados, los más recientes. */
    suspend fun finished(tenantId: UUID, institutionId: UUID?, since: Instant): List<LeadFacts>
    suspend fun insert(tenantId: UUID, institutionId: UUID?, training: Training, at: Instant)
    /** Leads abiertos sin probabilidad, o calculada con otro modelo o con otros datos. */
    suspend fun unscored(tenantId: UUID, institutionId: UUID?, model: Int, limit: Int): List<LeadFacts>
    suspend fun save(tenantId: UUID, model: Int, scored: List<Triple<LeadFacts, Double, List<String>>>, at: Instant)
    /** Quita la de los leads que ya terminaron y las de esa institución si su modelo dejó de usarse. */
    suspend fun forget(tenantId: UUID, unusable: List<UUID?>)
    suspend fun ranked(tenantId: UUID, scope: InstitutionScope, limit: Int): List<LeadPrediction>
    suspend fun of(tenantId: UUID, leadId: UUID): LeadPrediction?
    suspend fun campaignNames(tenantId: UUID): Map<UUID, String>
}
