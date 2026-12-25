package org.stuvvion.cx.intelligence.application

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.intelligence.domain.Area
import org.stuvvion.cx.intelligence.domain.Dimension
import org.stuvvion.cx.intelligence.domain.EXECUTIVE
import org.stuvvion.cx.intelligence.domain.FORECAST_MIN_DAYS
import org.stuvvion.cx.intelligence.domain.Forecast
import org.stuvvion.cx.intelligence.domain.Format
import org.stuvvion.cx.intelligence.domain.Grain
import org.stuvvion.cx.intelligence.domain.Kpi
import org.stuvvion.cx.intelligence.domain.Metric
import org.stuvvion.cx.intelligence.domain.Period
import org.stuvvion.cx.intelligence.domain.TABLES
import org.stuvvion.cx.intelligence.domain.agentsNeeded
import org.stuvvion.cx.intelligence.domain.forecast
import org.stuvvion.cx.intelligence.domain.rostered
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.csvLine

/** Qué parte de los datos se mira. Sin nada, todo lo que la persona alcanza. */
data class Focus(val institutionId: UUID? = null, val ownOnly: Boolean = false)

data class AreaRef(val code: String, val label: String)
/** [better] null = no se puede decir si el cambio es bueno. [change] en porcentaje, o en puntos si el indicador ya es un porcentaje. */
data class Indicator(val code: String, val label: String, val help: String, val format: Format, val value: BigDecimal?, val previous: BigDecimal?, val change: BigDecimal?, val better: Boolean?)
data class SeriesPoint(val from: LocalDate, val value: BigDecimal?)
data class Series(val code: String, val label: String, val format: Format, val points: List<SeriesPoint>)
data class Column(val code: String, val label: String, val format: Format)
data class Row(val id: String?, val label: String, val values: List<BigDecimal?>)
data class Table(val dimension: Dimension, val label: String, val columns: List<Column>, val rows: List<Row>)
/** [refreshedAt] null = todavía no se ha calculado nada. */
data class Dashboard(val area: AreaRef, val period: Period, val previous: Period, val grain: Grain, val refreshedAt: Instant?, val indicators: List<Indicator>, val series: List<Series>, val tables: List<Table>)

/** [forecast] null = no hay historia suficiente; [reason] lo explica. */
data class ForecastView(val code: String, val label: String, val format: Format, val history: List<SeriesPoint>, val forecast: Forecast?, val total: Double?, val reason: String?)

data class StaffingSlot(val weekday: Int, val time: String, val calls: Double, val agents: Int, val rostered: Int)
/** [reason] = por qué no hay cálculo. */
data class Staffing(val queue: String, val slaTarget: Int, val slaSeconds: Int, val handleSeconds: Int?, val shrinkage: Int, val weeks: Int, val slots: List<StaffingSlot>, val reason: String?)

/** Tableros y pronósticos. Solo lee sumas ya calculadas: mirar un tablero no compite con las llamadas. */
class DashboardService(private val metrics: MetricRepository, private val region: RegionalPolicy, private val institutions: Institutions, private val gate: AccessGate, private val clock: Clock) {
    /** Las que la persona puede abrir. */
    suspend fun areas(caller: Caller): List<AreaRef> = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor -> open(actor).map { AreaRef(it.name, it.label) } }

    /** [area] null = resumen ejecutivo con lo principal de cada área a la que la persona tiene acceso. */
    suspend fun dashboard(caller: Caller, area: Area?, from: LocalDate?, to: LocalDate?, focus: Focus): Dashboard = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor -> build(caller, actor, area, from, to, focus) }

    suspend fun report(caller: Caller, area: Area?, from: LocalDate?, to: LocalDate?, focus: Focus): Pair<String, String> = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor ->
        val board = build(caller, actor, area, from, to, focus)
        "tablero-${board.area.code.lowercase()}-${board.period.from}-${board.period.to}.csv" to buildString {
            append(csvLine(listOf("Indicador", "Periodo", "Anterior")))
            for (i in board.indicators) append(csvLine(listOf(i.label, i.value, i.previous)))
            for (t in board.tables) {
                append("\r\n").append(csvLine(listOf(t.label) + t.columns.map { it.label }))
                for (r in t.rows) append(csvLine(listOf(r.label) + r.values))
            }
        }
    }

    suspend fun forecast(caller: Caller, kpi: Kpi, horizon: Int, focus: Focus): ForecastView = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor ->
        if (kpi.over != null) throw InvalidInputException("Solo se pronostica lo que se suma: llamadas, leads, ventas, montos o tareas.")
        if (horizon !in 1..90) throw InvalidInputException("El pronóstico va de 1 a 90 días.")
        requireOpen(actor, kpi.area)
        val today = today()
        // El día de hoy está a medias: no cuenta.
        val query = query(caller, actor, Period(today.minusDays(HISTORY), today.minusDays(1)), focus)
        val days = metrics.daily(caller.tenantId, query, setOf(kpi.metric))
        val first = days.keys.minOrNull() ?: today
        val history = generateSequence(first) { it.plusDays(1) }.takeWhile { it < today }.map { SeriesPoint(it, kpi.value(days[it].orEmpty())) }.toList()
        val result = forecast(first, history.map { it.value!!.toDouble() }, horizon)
        ForecastView(
            kpi.name, kpi.label, kpi.format, history.takeLast(90), result, result?.points?.sumOf { it.value },
            if (result == null) "Hacen falta al menos $FORECAST_MIN_DAYS días de historia; hay ${history.size}." else null,
        )
    }

    /** Cuántas personas hacen falta en una cola cada media hora de la semana, según las llamadas de las últimas [weeks] semanas. */
    suspend fun staffing(caller: Caller, queueId: UUID, weeks: Int, shrinkage: Int): Staffing = gate.allow(caller, Permission.INTELLIGENCE_READ) { actor ->
        requireOpen(actor, Area.CONTACT_CENTER)
        if (weeks !in 2..26) throw InvalidInputException("Usa de 2 a 26 semanas.")
        if (shrinkage !in 0..80) throw InvalidInputException("El tiempo sin atender va de 0 a 80 %.")
        val today = today()
        val load = metrics.load(caller.tenantId, queueId, institutions.scope(caller, actor), Period(today.minusWeeks(weeks.toLong()), today.minusDays(1)), zone()) ?: throw NotFoundException("No existe esa cola.")
        // Con la cola recién creada, dividir entre todas las semanas pedidas daría menos llamadas de las que hay.
        val measured = load.firstDay?.let { ((Period(it, today.minusDays(1)).days + 6) / 7).toInt().coerceIn(1, weeks) } ?: 0
        val handle = load.handleSeconds
        val slots = if (handle == null || measured < 2) emptyList() else load.slots.sortedWith(compareBy({ it.weekday }, { it.slot })).map { s ->
            val calls = s.calls.toDouble() / measured
            val agents = agentsNeeded(calls * 2, handle, load.slaTarget, load.slaSeconds)
            StaffingSlot(s.weekday, "%02d:%02d".format(s.slot / 2, s.slot % 2 * 30), calls, agents, rostered(agents, shrinkage))
        }
        Staffing(load.name, load.slaTarget, load.slaSeconds, handle?.toInt(), shrinkage, measured, slots, if (slots.isEmpty()) "Hacen falta al menos dos semanas de llamadas atendidas en esa cola." else null)
    }

    // ---- interno ----
    private suspend fun build(caller: Caller, actor: Actor, area: Area?, from: LocalDate?, to: LocalDate?, focus: Focus): Dashboard {
        area?.let { requireOpen(actor, it) }
        val today = today()
        val end = to ?: today
        val period = Period(from ?: end.minusDays(29), end).checked()
        val query = query(caller, actor, period, focus)
        val open = open(actor)
        val kpis = if (area == null) EXECUTIVE.filter { it.area in open } else Kpi.entries.filter { it.area == area }
        val used = kpis.metrics()
        val now = metrics.totals(caller.tenantId, query)
        val before = metrics.totals(caller.tenantId, query.copy(period = period.before()))
        val daily = metrics.daily(caller.tenantId, query, used)
        val grouped = daily.entries.groupBy({ period.start(it.key) }, { it.value }).mapValues { (_, sums) -> sums.added() }
        val starts = period.starts().filter { it <= today }
        return Dashboard(
            area?.let { AreaRef(it.name, it.label) } ?: AreaRef("EXECUTIVE", "Resumen ejecutivo"), period, period.before(), period.grain, metrics.refreshed(caller.tenantId)?.refreshedAt,
            kpis.map { indicator(it, now, before) }, kpis.map { k -> Series(k.name, k.label, k.format, starts.map { SeriesPoint(it, k.value(grouped[it].orEmpty())) }) },
            TABLES[area].orEmpty().map { plan ->
                val rows = metrics.by(caller.tenantId, query, plan.dimension, plan.columns.metrics()).map { e -> Row(e.entity, e.label ?: if (plan.dimension == Dimension.INSTITUTION) "Propio" else "Sin nombre", plan.columns.map { it.value(e.sums) }) }
                Table(plan.dimension, plan.dimension.label, plan.columns.map { Column(it.name, it.label, it.format) }, rows.sortedWith(compareByDescending<Row> { it.values.first() }.thenBy { it.label }).take(MAX_ROWS))
            },
        )
    }

    private fun indicator(kpi: Kpi, now: Sums, before: Sums): Indicator {
        val value = kpi.value(now)
        val previous = kpi.value(before)
        val change = when {
            value == null || previous == null -> null
            kpi.format == Format.PERCENT -> value - previous
            previous.signum() == 0 -> null
            else -> ((value - previous) * BigDecimal(100)).divide(previous.abs(), 1, RoundingMode.HALF_UP)
        }
        return Indicator(kpi.name, kpi.label, kpi.help, kpi.format, value, previous, change, if (change == null || change.signum() == 0) null else kpi.upIsGood?.let { it == change.signum() > 0 })
    }

    private suspend fun query(caller: Caller, actor: Actor, period: Period, focus: Focus): MetricQuery {
        val scope = institutions.scope(caller, actor)
        if (focus.institutionId != null && !scope.sees(focus.institutionId)) throw NotFoundException("No existe esa institución.")
        return MetricQuery(period, scope, focus.institutionId, focus.ownOnly)
    }

    private fun open(actor: Actor) = Area.entries.filter { it.openTo(actor.permissions) }
    private fun requireOpen(actor: Actor, area: Area) { if (!area.openTo(actor.permissions)) throw ForbiddenOperationException("No tienes permiso para ver ${area.label}.") }
    private fun List<Kpi>.metrics(): Set<Metric> = flatMap { listOfNotNull(it.metric, it.over) }.toSet()
    private fun List<Sums>.added(): Sums = flatMap { it.entries }.groupingBy { it.key }.fold(BigDecimal.ZERO) { sum, e -> sum + e.value }
    private suspend fun zone() = ZoneId.of(region.timezone())
    private suspend fun today(): LocalDate = clock.instant().atZone(zone()).toLocalDate()

    private companion object {
        const val HISTORY = 365L
        const val MAX_ROWS = 100
    }
}
