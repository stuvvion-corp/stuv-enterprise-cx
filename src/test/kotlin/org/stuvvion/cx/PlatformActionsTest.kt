package org.stuvvion.cx

import java.net.URI
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.cx.integrations.adapter.HttpWebhookSender
import org.stuvvion.cx.integrations.domain.IntegrationPlan
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.support.FakeApi
import org.stuvvion.cx.workflow.domain.Schedule

class PlatformActionsTest {
    private val zone = ZoneId.of("America/Guayaquil")
    private fun local(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant()

    @Test fun `a calendar start falls on the chosen days, and short months use their last day`() {
        val weekly = Schedule(LocalTime.of(8, 0), days = setOf(1, 5))
        assertEquals(local("2026-12-28T08:00:00"), weekly.nextAfter(local("2026-12-25T08:00:00"), zone)) // viernes, ya empezó
        assertEquals(local("2026-12-25T08:00:00"), weekly.nextAfter(local("2026-12-25T07:59:00"), zone))
        val monthly = Schedule(LocalTime.of(6, 30), monthDays = setOf(15, 31))
        assertEquals(local("2027-02-28T06:30:00"), monthly.nextAfter(local("2027-02-15T07:00:00"), zone))
        assertFailsWith<InvalidInputException> { Schedule(LocalTime.NOON).checked() }
        assertFailsWith<InvalidInputException> { Schedule(LocalTime.NOON, days = setOf(1), monthDays = setOf(1)).checked() }
    }

    @Test fun `webhooks never reach the internal network`() = runBlocking<Unit> {
        val api = FakeApi { FakeApi.Answer(200, "{}") }
        val port = URI(api.url).port
        val guarded = HttpWebhookSender(WebClient.builder(), false)
        for (host in listOf("127.0.0.1", "localhost", "[::1]", "2130706433")) assertNull(guarded.post("http://$host:$port/x", emptyMap(), "{}").status)
        assertEquals(0, api.calls.size)
        assertEquals(200, HttpWebhookSender(WebClient.builder(), true).post("${api.url}/x", emptyMap(), "{}").status)
        assertFailsWith<InvalidInputException> { IntegrationPlan("CRM", "http://ejemplo.ec/hook").checked(emptySet(), false) }
        assertFailsWith<InvalidInputException> { IntegrationPlan("CRM", "https://ana:clave@ejemplo.ec").checked(emptySet(), false) }
        assertFailsWith<InvalidInputException> { IntegrationPlan("CRM", "https://ejemplo.ec", setOf("Nada")).checked(emptySet(), false) }
    }
}
