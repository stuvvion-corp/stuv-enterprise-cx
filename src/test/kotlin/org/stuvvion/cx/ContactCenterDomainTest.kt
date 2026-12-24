package org.stuvvion.cx

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.stuvvion.cx.contactcenter.domain.Agent
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.CampaignContact
import org.stuvvion.cx.contactcenter.domain.CampaignPlan
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.DispositionPlan
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.FieldType
import org.stuvvion.cx.contactcenter.domain.FormField
import org.stuvvion.cx.contactcenter.domain.FormPlan
import org.stuvvion.cx.contactcenter.domain.Promise
import org.stuvvion.cx.contactcenter.domain.QueuePlan
import org.stuvvion.cx.contactcenter.domain.mayCall
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException

class ContactCenterDomainTest {
    private val now = Instant.parse("2026-12-24T15:00:00Z")

    @Test fun `an agent only moves along the allowed path`() {
        val agent = Agent(UUID.randomUUID(), emptySet(), AgentState.OFFLINE, null, now, now)
        val done = listOf(AgentState.AVAILABLE, AgentState.RINGING, AgentState.ON_CALL, AgentState.WRAP_UP, AgentState.AVAILABLE).fold(agent) { a, next -> a.become(next, null, now) }
        assertEquals(AgentState.AVAILABLE, done.state)
        assertFailsWith<ConflictException> { agent.become(AgentState.ON_CALL, null, now) }
        assertFailsWith<ConflictException> { agent.copy(state = AgentState.ON_CALL).become(AgentState.AVAILABLE, null, now) } // nadie se salta la tipificación
        assertTrue(AgentState.entries.filter { it != AgentState.OFFLINE }.all { it.canBecome(AgentState.OFFLINE) })
    }

    @Test fun `the result decides what happens with the contact`() {
        val contact = CampaignContact(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), ContactStatus.TAKEN, 5, 2, now, false, null, null)
        val retry = contact.after(DispositionResult.NOT_REACHED, 30, 3, now, null)
        assertEquals(ContactStatus.PENDING to now + Duration.ofMinutes(30), retry.status to retry.nextAttemptAt)
        assertEquals(ContactStatus.EXHAUSTED, contact.copy(attempts = 3).after(DispositionResult.NOT_REACHED, 30, 3, now, null).status)
        for (final in listOf(DispositionResult.SUCCESS, DispositionResult.REFUSED, DispositionResult.WRONG_NUMBER, DispositionResult.DO_NOT_CALL, DispositionResult.OTHER)) {
            assertEquals(ContactStatus.DONE, contact.after(final, 30, 3, now, null).status)
        }
        val me = UUID.randomUUID()
        val promised = contact.copy(attempts = 3).after(DispositionResult.CALLBACK, 30, 3, now, Promise(now.plusSeconds(60), me, "Tarde"))
        assertEquals(listOf(ContactStatus.PENDING, true, me, "Tarde"), listOf(promised.status, promised.callback, promised.agentId, promised.note))
    }

    @Test fun `a campaign attends only within its hours and dates`() {
        val plan = CampaignPlan("Navidad", null, Direction.OUTBOUND, Purpose.SALES, UUID.randomUUID(), days = setOf(1, 5), opensAt = LocalTime.of(9, 0), closesAt = LocalTime.of(18, 0), endsOn = LocalDate.of(2026, 12, 28)).checked()
        assertTrue(plan.opensOn(LocalDateTime.parse("2026-12-25T09:00"))) // viernes
        assertFalse(plan.opensOn(LocalDateTime.parse("2026-12-25T18:00")))
        assertFalse(plan.opensOn(LocalDateTime.parse("2026-12-24T10:00")))
        assertTrue(plan.opensOn(LocalDateTime.parse("2026-12-28T17:59")))
        assertFalse(plan.opensOn(LocalDateTime.parse("2027-01-01T10:00")))
        for (bad in listOf(plan.copy(days = emptySet()), plan.copy(closesAt = LocalTime.of(9, 0)), plan.copy(priority = 11), plan.copy(purpose = Purpose.DATA_SHARING))) assertFailsWith<InvalidInputException> { bad.checked() }
    }

    @Test fun `offers need consent and service calls respect a refusal`() {
        assertEquals(listOf(true, false, false), listOf(true, false, null).map { mayCall(Purpose.SALES, it) })
        assertEquals(listOf(true, false, true), listOf(true, false, null).map { mayCall(Purpose.SERVICE, it) })
    }

    @Test fun `form answers are checked by type`() {
        val form = FormPlan(
            "Venta",
            listOf(
                FormField("plan", "Plan", FieldType.CHOICE, true, listOf("Oro", "Plata")), FormField("edad", "Edad", FieldType.NUMBER), FormField("cita", "Cita", FieldType.DATE), FormField("titular", "Es titular", FieldType.YES_NO),
            ),
        ).checked()
        assertEquals(mapOf("plan" to "Oro", "edad" to "42"), form.answers(mapOf("plan" to "Oro", "edad" to " 42 ", "cita" to "")))
        for (bad in listOf(emptyMap(), mapOf("plan" to "Bronce"), mapOf("plan" to "Oro", "edad" to "1e9"), mapOf("plan" to "Oro", "cita" to "2026-02-30"), mapOf("plan" to "Oro", "titular" to "si"), mapOf("plan" to "Oro", "otro" to "x"))) {
            assertFailsWith<InvalidInputException>(bad.toString()) { form.answers(bad) }
        }
        assertFailsWith<InvalidInputException> { form.copy(fields = form.fields + form.fields.first()).checked() }
        assertFailsWith<InvalidInputException> { FormField("x", "X", FieldType.CHOICE, options = listOf("Una", " Una")).checked() }
    }

    @Test fun `configuration is normalized`() {
        assertEquals(setOf("banca", "inglés"), QueuePlan("Ventas", skills = setOf("Inglés", "inglés ", "Banca")).checked().skills)
        val disposition = DispositionPlan(name = " Venta ", category = " ", result = DispositionResult.SUCCESS, validUntil = LocalDate.of(2026, 12, 31)).checked()
        assertEquals("Venta", disposition.name)
        assertNull(disposition.category)
        assertTrue(disposition.usableOn(LocalDate.of(2026, 12, 31)))
        assertFalse(disposition.usableOn(LocalDate.of(2027, 1, 1)))
        assertFailsWith<InvalidInputException> { disposition.copy(retryMinutes = 5).checked() }
    }
}
