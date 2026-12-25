package org.stuvvion.cx

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.stuvvion.cx.intelligence.domain.*

class IntelligenceDomainTest {
    private val monday = LocalDate.of(2026, 3, 2)
    private fun n(value: Int) = BigDecimal(value)

    // ---- indicadores ----
    @Test fun `a ratio without cases is unknown, not zero`() {
        assertNull(Kpi.SERVICE_LEVEL.value(emptyMap()))
        assertEquals(BigDecimal("0.0"), Kpi.SERVICE_LEVEL.value(mapOf(Metric.CALLS_QUEUED to n(4))))
        assertEquals(BigDecimal("66.7"), Kpi.SERVICE_LEVEL.value(mapOf(Metric.CALLS_QUEUED to n(3), Metric.CALLS_IN_TIME to n(2))))
        assertEquals(BigDecimal("0"), Kpi.CALLS.value(emptyMap()))
    }

    @Test fun `every table can be computed and belongs to its area or to one with the same permissions`() {
        for ((area, tables) in TABLES) for (table in tables) for (kpi in table.columns) assertEquals(area.permissions, kpi.area.permissions, "$area ${kpi.name}")
        assertEquals(Area.entries.toSet(), TABLES.keys)
    }

    @Test fun `long periods are shown by week or month and nothing falls outside`() {
        val year = Period(LocalDate.of(2026, 1, 15), LocalDate.of(2026, 12, 31))
        assertEquals(Grain.MONTH, year.grain)
        assertEquals(LocalDate.of(2026, 1, 15), year.starts().first())
        assertEquals(12, year.starts().size)
        val quarter = Period(monday.plusDays(2), monday.plusDays(100))
        assertEquals(Grain.WEEK, quarter.grain)
        assertTrue(generateSequence(quarter.from) { it.plusDays(1) }.takeWhile { it <= quarter.to }.all { quarter.start(it) in quarter.starts() })
        assertEquals(monday.plusDays(1), quarter.before().to)
    }

    // ---- pronóstico ----
    private fun week(level: Double, i: Int) = if (i % 7 == 6) 0.0 else level * listOf(1.4, 1.2, 1.0, 1.0, 0.9, 0.5)[i % 7]

    @Test fun `the forecast keeps the weekly rhythm and the closed day`() {
        val random = Random(1)
        val history = List(140) { week(100.0, it) * (0.95 + random.nextDouble() * 0.1) }
        val result = assertNotNull(forecast(monday, history, 14))
        assertEquals(monday.plusDays(140), result.points.first().day)
        assertTrue(result.errorPercent < 8, "${result.errorPercent}")
        assertEquals(0.0, result.points[6].value, 0.01)
        assertEquals(140.0, result.points[0].value, 10.0)
        assertTrue(result.points.all { it.low in 0.0..it.value && it.value <= it.high })
    }

    @Test fun `with steady growth it chooses the method that follows it`() {
        val history = List(140) { week(50.0 + it, it) }
        val result = assertNotNull(forecast(monday, history, 7))
        assertTrue(result.method != ForecastMethod.WEEKDAY_AVERAGE)
        assertTrue(result.points[0].value > history[133])
    }

    @Test fun `without history there is no forecast`() {
        assertNull(forecast(monday, List(FORECAST_MIN_DAYS - 1) { 5.0 }, 7))
        assertNull(forecast(monday, List(100) { 0.0 }, 7))
    }

    /** Valores conocidos de Erlang C. */
    @Test fun `staffing matches published Erlang C values`() {
        assertEquals(14, agentsNeeded(200.0, 180.0, 80, 20))
        assertEquals(0, agentsNeeded(0.0, 180.0, 80, 20))
        assertTrue(agentsNeeded(20_000.0, 300.0, 90, 10) in 1667..1800)
        assertEquals(20, rostered(14, 30))
    }

    // ---- anomalías ----
    private fun calls(today: Int, usual: Int = 100) = DailySeries(null, (1..8).associate { monday.minusWeeks(it.toLong()) to mapOf(Metric.CALLS to n(usual + it % 3)) } + (monday to mapOf(Metric.CALLS to n(today))))

    @Test fun `only what departs from the same weekday is an anomaly`() {
        assertNull(anomaly(Watched.CALLS, calls(110), monday))
        val drop = assertNotNull(anomaly(Watched.CALLS, calls(20), monday))
        assertTrue("por debajo" in drop.title && "lunes" in drop.detail)
        // Un sábado flojo no se compara con los lunes: no hay con qué comparar.
        assertNull(anomaly(Watched.CALLS, DailySeries(null, calls(20).values + (monday.minusDays(2) to mapOf(Metric.CALLS to n(1)))), monday.minusDays(2)))
    }

    @Test fun `one past anomaly does not hide the next`() {
        val series = DailySeries(null, calls(20).values + (monday.minusWeeks(2) to mapOf(Metric.CALLS to n(900))))
        assertNotNull(anomaly(Watched.CALLS, series, monday))
    }

    @Test fun `a ratio with few cases says nothing and a good change is not serious`() {
        fun level(inTime: Int, total: Int) = mapOf(Metric.CALLS_IN_TIME to n(inTime), Metric.CALLS_QUEUED to n(total))
        fun series(today: Map<Metric, BigDecimal>, usual: Int) = DailySeries(null, (1..8).associate { monday.minusWeeks(it.toLong()) to level(usual, 100) } + (monday to today))
        assertNull(anomaly(Watched.SERVICE_LEVEL, series(level(1, 10), 90), monday))
        assertEquals(Severity.HIGH, assertNotNull(anomaly(Watched.SERVICE_LEVEL, series(level(30, 100), 90), monday)).severity)
        assertEquals(Severity.LOW, assertNotNull(anomaly(Watched.SERVICE_LEVEL, series(level(95, 100), 50), monday)).severity)
    }

    // ---- recomendaciones ----
    @Test fun `a call window needs a difference larger than chance`() {
        val id = UUID.randomUUID()
        fun hours(best: Long) = CampaignHours(id, null, "Tarjetas", listOf(HourTally(9, 400, 80), HourTally(11, 300, 60), HourTally(18, 100, best)))
        assertNull(callWindow(hours(24)))
        assertTrue("18:00 a 19:00" in assertNotNull(callWindow(hours(50))).title)
    }

    @Test fun `attempts are cut only where they stop working`() {
        fun campaign(max: Int, late: Long) = CampaignAttempts(UUID.randomUUID(), null, "Tarjetas", max, listOf(AttemptTally(1, 1000, 300), AttemptTally(2, 700, 120), AttemptTally(3, 500, 50), AttemptTally(4, 400, late), AttemptTally(5, 300, late)))
        assertTrue("intento 3" in assertNotNull(uselessAttempts(campaign(5, 5))).title)
        assertNull(uselessAttempts(campaign(5, 40)))
        assertNull(uselessAttempts(campaign(3, 5)))
    }

    @Test fun `a campaign is compared with the others and only if it is running`() {
        fun campaign(name: String, converted: Long, active: Boolean = true) = CampaignYield(UUID.randomUUID(), null, name, active, BigDecimal("500.00"), 200, converted)
        assertEquals(listOf("«Mala» convierte menos que las demás campañas"), weakCampaigns(listOf(campaign("Mala", 4), campaign("Buena", 50), campaign("Otra", 45))).map { it.title })
        assertTrue(weakCampaigns(listOf(campaign("Mala", 4, active = false), campaign("Buena", 50))).isEmpty())
        assertTrue(weakCampaigns(listOf(campaign("Única", 4))).isEmpty())
    }

    @Test fun `bottlenecks and systematic differences`() {
        assertNull(backlog(QueueFlow(UUID.randomUUID(), null, "Entregas", 100, 98, 40, 2)))
        assertEquals(Severity.HIGH, assertNotNull(backlog(QueueFlow(UUID.randomUUID(), null, "Entregas", 100, 50, 60, 30))).severity)
        assertNull(repeatedGap(RepeatedGap(null, BigDecimal("4.50"), 5, 40)))
        assertTrue("$4,50 de más" in assertNotNull(repeatedGap(RepeatedGap(null, BigDecimal("4.50"), 30, 40))).title)
        fun reconciliation(differences: Long, day: Long) = ReconciliationRate(UUID.randomUUID(), null, monday.minusDays(day), 100, differences)
        assertNotNull(reconciliationRate(listOf(reconciliation(25, 0), reconciliation(4, 7), reconciliation(5, 14), reconciliation(3, 21))))
        assertNull(reconciliationRate(listOf(reconciliation(6, 0), reconciliation(4, 7), reconciliation(5, 14), reconciliation(3, 21))))
    }

    // ---- leads ----
    private fun leads(count: Int, chance: (LeadFacts) -> Double): List<LeadFacts> {
        val random = Random(7)
        return List(count) {
            val lead = LeadFacts(UUID.randomUUID(), 1, if (random.nextBoolean()) "WEB" else "REFERRAL", null, random.nextBoolean(), true, random.nextInt(4) == 0, random.nextBoolean(), false, true)
            lead.copy(converted = random.nextDouble() < chance(lead))
        }
    }

    @Test fun `the model learns what separates leads and explains itself`() {
        val training = train(leads(1200) { if (it.source == "REFERRAL") 0.6 else 0.1 })
        val model = assertNotNull(training.model, training.verdict)
        assertTrue(training.auc!! > 0.7)
        val referred = LeadFacts(UUID.randomUUID(), 1, "REFERRAL", null, true, true, false, false, false, true)
        assertEquals(0.6, model.probability(referred), 0.08)
        assertEquals(0.1, model.probability(referred.copy(source = "WEB")), 0.05)
        assertEquals("+origen:REFERRAL", model.reasons(referred).first())
        assertEquals("A favor: su origen es un referido", readableReason(model.reasons(referred).first(), emptyMap()))
    }

    @Test fun `without data or without signal there is no model`() {
        assertNull(train(leads(100) { 0.5 }).model)
        assertNull(train(leads(1000) { 0.01 }).model)
        val noise = train(leads(1200) { 0.3 })
        assertNull(noise.model)
        assertTrue("no permite anticipar" in noise.verdict)
    }
}
