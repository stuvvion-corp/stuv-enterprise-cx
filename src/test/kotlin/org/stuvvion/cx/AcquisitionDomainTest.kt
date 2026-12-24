package org.stuvvion.cx

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.stuvvion.cx.growth.adapter.RequestLimiter
import org.stuvvion.cx.growth.domain.RulePlan
import org.stuvvion.cx.growth.domain.RuleTrigger
import org.stuvvion.cx.growth.domain.slugOf

class AcquisitionDomainTest {
    private class Ticking(var now: Instant = Instant.EPOCH) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }

    @Test fun `an address is readable and safe`() {
        assertEquals("credito-ano-nuevo-50-abc234", slugOf("  ¡Crédito Año Nuevo: 50%! ", "abc234"))
        assertEquals("abc234", slugOf("¿?", "abc234"))
    }

    @Test fun `the limit resets with its window and holds when memory is full`() {
        val clock = Ticking()
        val limiter = RequestLimiter(clock, 1000, capacity = 2)
        assertEquals(listOf(true, true, false), List(3) { limiter.allow("a", 2) })
        assertTrue(limiter.allow("b", 2))
        assertFalse(limiter.allow("c", 2))
        clock.now = clock.now.plusMillis(1000)
        assertTrue(limiter.allow("c", 2))
        assertTrue(limiter.allow("a", 2))
    }

    @Test fun `a rule applies only when all its conditions hold`() {
        val campaign = UUID.randomUUID()
        val plan = RulePlan("x", RuleTrigger.LEAD_CREATED, campaign, 50, listOf(UUID.randomUUID()), true, null, true)
        assertTrue(plan.matches(campaign, 50))
        assertFalse(plan.matches(campaign, 49))
        assertFalse(plan.matches(null, 90))
        assertTrue(plan.copy(campaignId = null, minScore = null).matches(null, null))
    }
}
