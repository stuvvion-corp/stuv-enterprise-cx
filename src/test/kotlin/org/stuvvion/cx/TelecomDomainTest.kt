package org.stuvvion.cx

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.stuvvion.cx.contactcenter.domain.CampaignPlan
import org.stuvvion.cx.contactcenter.domain.DialStats
import org.stuvvion.cx.contactcenter.domain.DialStrategy
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.linesToDial
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.telecom.adapter.AesSecretBox
import org.stuvvion.cx.telecom.adapter.EslFrame
import org.stuvvion.cx.telecom.adapter.NodeAddress
import org.stuvvion.cx.telecom.api.CallOutcome
import org.stuvvion.cx.telecom.domain.Configured
import org.stuvvion.cx.telecom.domain.Failure
import org.stuvvion.cx.telecom.domain.NumberFormat
import org.stuvvion.cx.telecom.domain.Opening
import org.stuvvion.cx.telecom.domain.RoutePlan
import org.stuvvion.cx.telecom.domain.SchedulePlan
import org.stuvvion.cx.telecom.domain.TrunkPlan
import org.stuvvion.cx.telecom.domain.arrivingPhone
import org.stuvvion.cx.telecom.domain.bestFor

class TelecomDomainTest {
    private val trunk = TrunkPlan(UUID.randomUUID(), "Principal", "sip.carrier.example")

    @Test fun `a trunk cannot point to an internal server unless the platform allows it`() {
        for (host in listOf("127.0.0.1", "10.0.0.5", "192.168.1.1", "172.16.0.1", "169.254.169.254", "0.0.0.0", "localhost", "sip:carrier.example", "a b", "carrier;evil", "999.1.1.1", "2130706433")) {
            assertFailsWith<InvalidInputException>(host) { trunk.copy(host = host).checked(allowPrivate = false) }
        }
        assertEquals("10.0.0.5", trunk.copy(host = "10.0.0.5").checked(allowPrivate = true).host)
        assertEquals("sip.carrier.example", trunk.copy(host = " SIP.Carrier.example ").checked(false).host)
        assertFailsWith<InvalidInputException> { trunk.copy(registers = true).checked(false) }
        assertFailsWith<InvalidInputException> { trunk.copy(username = "a\"/><param").checked(false) }
    }

    @Test fun `a trunk accepts calls only from its addresses`() {
        val t = trunk.copy(sourceIps = setOf("203.0.113.0/28", "198.51.100.7")).checked(false)
        assertTrue(t.accepts("203.0.113.15") && t.accepts("198.51.100.7"))
        assertFalse(t.accepts("203.0.113.16") || t.accepts("198.51.100.8") || t.accepts("") || t.accepts("::1"))
        for (bad in listOf("0.0.0.0/0", "203.0.113.0/23", "203.0.113", "x")) assertFailsWith<InvalidInputException>(bad) { trunk.copy(sourceIps = setOf(bad)).checked(false) }
    }

    @Test fun `each carrier gets the number as it wants it`() {
        assertEquals("+593991234567", trunk.dialed("+593991234567"))
        assertEquals("9593991234567", trunk.copy(numberFormat = NumberFormat.DIGITS, prefix = "9").dialed("+593991234567"))
        assertEquals("0991234567", trunk.copy(numberFormat = NumberFormat.NATIONAL).dialed("+593991234567"))
        assertEquals("0013055550100", trunk.copy(numberFormat = NumberFormat.NATIONAL).dialed("+13055550100"))
        for (raw in listOf("+593991234567", "593991234567", "0991234567", "099 123-4567")) assertEquals("+593991234567", arrivingPhone(raw), raw)
        assertNull(arrivingPhone("anonymous"))
    }

    @Test fun `the campaign route wins, then the closest destination, then priority`() {
        val campaign = UUID.randomUUID()
        fun route(name: String, vararg prefixes: String, campaignId: UUID? = null, priority: Int = 50, active: Boolean = true) =
            Configured(UUID.randomUUID(), RoutePlan(name, prefixes.toSet(), listOf(UUID.randomUUID()), UUID.randomUUID(), campaignId, priority, active).checked(), 1)
        val routes = listOf(route("todo"), route("todo urgente", priority = 90), route("Ecuador", "+593"), route("móviles", "+5939"), route("apagada", "+59399", active = false), route("campaña", campaignId = campaign))
        assertEquals("móviles", routes.bestFor("+593991234567", null)?.plan?.name)
        assertEquals("Ecuador", routes.bestFor("+59322345678", null)?.plan?.name)
        assertEquals("todo urgente", routes.bestFor("+13055550100", UUID.randomUUID())?.plan?.name)
        assertEquals("campaña", routes.bestFor("+593991234567", campaign)?.plan?.name)
        assertNull(routes.filter { it.plan.prefixes.isNotEmpty() }.bestFor("+13055550100", null))
    }

    @Test fun `only a broken path is retried through another carrier`() {
        assertTrue(listOf("NORMAL_TEMPORARY_FAILURE", "NETWORK_OUT_OF_ORDER", "INVALID_GATEWAY", "RECOVERY_ON_TIMER_EXPIRE", "UNKNOWN").all { Failure(it, null).tryNextTrunk })
        assertTrue(Failure("CALL_REJECTED", 403).tryNextTrunk) // el carrier no nos autoriza
        val final = mapOf("USER_BUSY" to CallOutcome.BUSY, "NO_ANSWER" to CallOutcome.NO_ANSWER, "UNALLOCATED_NUMBER" to CallOutcome.INVALID_NUMBER, "CALL_REJECTED" to CallOutcome.REJECTED, "ORIGINATOR_CANCEL" to CallOutcome.NOT_ATTENDED)
        for ((cause, outcome) in final) assertEquals(outcome to false, Failure(cause, 486).let { it.outcome to it.tryNextTrunk }, cause)
    }

    @Test fun `the dialer slows down when people are being abandoned`() {
        val plan = CampaignPlan("P", null, Direction.OUTBOUND, Purpose.SALES, UUID.randomUUID(), strategy = DialStrategy.PREDICTIVE, linesPerAgent = 3, maxAbandonPercent = 3)
        assertEquals(4, plan.linesToDial(4, 0, DialStats(5, 1, 0))) // sin historia, una por persona
        assertEquals(8, plan.linesToDial(4, 0, DialStats(100, 50, 1)))
        assertEquals(12, plan.linesToDial(4, 0, DialStats(100, 10, 0))) // el máximo de la campaña
        assertEquals(4, plan.linesToDial(4, 0, DialStats(100, 50, 2)))
        assertEquals(0, plan.linesToDial(4, 9, DialStats(100, 50, 0)))
        assertEquals(12, plan.copy(strategy = DialStrategy.POWER).linesToDial(4, 0, DialStats(100, 50, 40)))
        assertEquals(20, plan.linesToDial(500, 0, DialStats(100, 50, 0))) // por vuelta
    }

    @Test fun `a schedule knows when it is open`() {
        fun opening(day: Int, from: String, to: String) = Opening(day, LocalTime.parse(from), LocalTime.parse(to))
        val plan = SchedulePlan("Oficina", listOf(opening(1, "14:00", "18:00"), opening(1, "08:00", "13:00"), opening(5, "20:00", "23:59")), setOf(LocalDate.parse("2027-01-11"))).checked()
        fun open(at: String) = plan.isOpen(LocalDateTime.parse(at)) // 2027-01-04 es lunes
        assertEquals(listOf(false, true, false, true, false), listOf("07:59:59", "08:00", "13:00", "17:59:59", "18:00").map { open("2027-01-04T$it") })
        assertTrue(open("2027-01-08T23:59:30"))
        assertFalse(open("2027-01-05T09:00"))
        assertFalse(open("2027-01-11T09:00"))
        for (bad in listOf(emptyList(), listOf(opening(8, "08:00", "09:00")), listOf(opening(1, "22:00", "06:00")), listOf(opening(1, "08:00", "12:00"), opening(1, "11:59", "13:00")))) {
            assertFailsWith<InvalidInputException> { SchedulePlan("X", bad).checked() }
        }
    }

    @Test fun `secrets open only for their owner and with the same key`() {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val box = AesSecretBox(key)
        val owner = UUID.randomUUID()
        val sealed = box.seal("ñandú 123", owner)
        assertEquals("ñandú 123", AesSecretBox(key).open(sealed, owner))
        assertFalse(sealed.contentEquals(box.seal("ñandú 123", owner)))
        assertFails { box.open(sealed, UUID.randomUUID()) }
        assertFails { AesSecretBox(Base64.getEncoder().encodeToString(ByteArray(32))).open(sealed, owner) }
        assertEquals(box.sign("a"), AesSecretBox(key).sign("a"))
        assertNotEquals(box.sign("a"), box.sign("b"))
        assertFalse(AesSecretBox("").ready)
        assertFails { AesSecretBox("Y29ydGE=") }
    }

    @Test fun `event socket messages are read whole`() {
        val body = "Event-Name: X\nName: Jos%C3%A9+1\n\n+OK listo\n"
        val input = "Content-Length: ${body.length}\nContent-Type: text/event-plain\n\n${body}Content-Type: command/reply\nReply-Text: +OK\n\n".byteInputStream()
        val event = EslFrame.event(EslFrame.read(input)!!.body)
        assertEquals(listOf("José+1", "+OK listo\n"), listOf(event.headers["Name"], event.body))
        assertEquals("+OK", EslFrame.read(input)!!.headers["Reply-Text"])
        assertNull(EslFrame.read(input))
        assertNull(EslFrame.read("Content-Length: 50\n\ncorto".byteInputStream()))
    }

    @Test fun `a badly written node stops the start`() {
        assertEquals(NodeAddress("voz-1", "voz", 8021, "wss://voz.example/verto", null), NodeAddress.parse("voz-1|voz|8021|wss://voz.example/verto|"))
        for (bad in listOf("voz", "a|b|c|d|e", "Voz 1|h|1||")) assertFails(bad) { NodeAddress.parse(bad) }
    }
}
