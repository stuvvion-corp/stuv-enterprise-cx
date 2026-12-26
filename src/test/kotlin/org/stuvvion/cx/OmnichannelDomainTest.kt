package org.stuvvion.cx

import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.omnichannel.adapter.DiskAttachmentStore
import org.stuvvion.cx.omnichannel.adapter.LinkVideoAdapter
import org.stuvvion.cx.omnichannel.adapter.SimulatedAdapter
import org.stuvvion.cx.omnichannel.adapter.WebChatAdapter
import org.stuvvion.cx.omnichannel.application.ChannelAdapters
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.RateLimiter
import org.stuvvion.cx.omnichannel.application.Signal
import org.stuvvion.cx.omnichannel.application.Webhook
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.ChannelPlan
import org.stuvvion.cx.omnichannel.domain.Conversation
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.Hours
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.omnichannel.domain.Origin
import org.stuvvion.cx.omnichannel.domain.RoutingRule
import org.stuvvion.cx.omnichannel.domain.TemplatePlan
import org.stuvvion.cx.omnichannel.domain.asksToStop
import org.stuvvion.cx.omnichannel.domain.deadline
import org.stuvvion.cx.shared.adapter.AesContentVault
import org.stuvvion.cx.shared.domain.FileType
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.TooManyRequestsException
import org.stuvvion.cx.workflow.domain.render
import tools.jackson.module.kotlin.jacksonMapperBuilder

class OmnichannelDomainTest {
    private val zone = ZoneId.of("America/Guayaquil")
    private val queue = UUID.randomUUID()
    private val now = Instant.parse("2026-12-24T15:00:00Z")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant()

    @Test fun `the reply clock only runs during business hours`() {
        val hours = Hours((1..5).toSet(), LocalTime.of(9, 0), LocalTime.of(18, 0))
        assertEquals(at("2026-12-24T10:15"), hours.deadline(at("2026-12-24T10:00"), 15, zone))
        assertEquals(at("2026-12-25T09:20"), hours.deadline(at("2026-12-24T17:50"), 30, zone)) // sigue al día siguiente
        assertEquals(at("2026-12-28T09:15"), hours.deadline(at("2026-12-25T20:00"), 15, zone)) // viernes por la noche: lunes
        assertEquals(at("2026-12-24T18:00"), hours.deadline(at("2026-12-24T17:45"), 15, zone))
        assertEquals(at("2026-12-26T03:15"), null.deadline(at("2026-12-26T03:00"), 15, zone))
        assertFailsWith<InvalidInputException> { Hours(setOf(1), LocalTime.of(18, 0), LocalTime.of(9, 0)).checked() }
    }

    @Test fun `a first message is routed by whole words without accents`() {
        val rule = RoutingRule(setOf("Reclamación", "tarjeta perdida"), queue, 9).checked()
        assertTrue(rule.matches("Tengo una RECLAMACION urgente"))
        assertTrue(rule.matches("¡Mi tarjeta, perdida!"))
        assertFalse(rule.matches("Quiero una tarjeta"))
        assertFalse(rule.matches("reclamaciones"))
    }

    @Test fun `only a message that says nothing else is an opt out`() {
        listOf("BAJA", " baja. ", "Stop!", "Cancelar suscripción").forEach { assertTrue(asksToStop(it), it) }
        listOf("Quiero dar de baja mi tarjeta", "", "no").forEach { assertFalse(asksToStop(it), it) }
    }

    @Test fun `the clock starts at the first unanswered message and stops with a reply`() {
        val start = Conversation(UUID.randomUUID(), null, UUID.randomUUID(), UUID.randomUUID(), null, queue, Origin.INBOUND, Purpose.SERVICE, null, ConversationStatus.QUEUED, 5, null, now)
        val waiting = start.received(now, now.plusSeconds(900)).received(now.plusSeconds(60), now.plusSeconds(960))
        assertEquals(listOf(now, now.plusSeconds(900), now.plusSeconds(900)), listOf(waiting.awaitingSince, waiting.dueAt, waiting.firstDueAt))
        val answered = waiting.answered(now.plusSeconds(120))
        assertNull(answered.dueAt)
        assertEquals(now.plusSeconds(120), answered.answered(now.plusSeconds(300)).firstReplyAt)
        assertEquals(now.plusSeconds(900), answered.received(now.plusSeconds(400), now.plusSeconds(4000)).firstDueAt)

        assertTrue(waiting.open(ChannelKind.WHATSAPP, now.plus(Duration.ofHours(24))))
        assertFalse(waiting.open(ChannelKind.WHATSAPP, now.plus(Duration.ofHours(25))))
        assertTrue(waiting.open(ChannelKind.EMAIL, now.plus(Duration.ofDays(9))))
        assertFalse(start.open(ChannelKind.WHATSAPP, now)) // la persona nunca escribió
    }

    @Test fun `delivery notices never go backwards`() {
        assertTrue(MessageStatus.SENDING.advancesTo(MessageStatus.DELIVERED))
        assertFalse(MessageStatus.READ.advancesTo(MessageStatus.DELIVERED))
        assertFalse(MessageStatus.DELIVERED.advancesTo(MessageStatus.FAILED))
        assertFalse(MessageStatus.RECEIVED.advancesTo(MessageStatus.READ))
        assertFalse(MessageStatus.FAILED.advancesTo(MessageStatus.SENT))
    }

    @Test fun `templates ask for exactly their variables`() {
        val t = TemplatePlan("Cita", setOf(ChannelKind.WHATSAPP), body = "Hola {{nombre}}, tu cita es el {{dia}}. Gracias, {{nombre}}.", externalName = "cita_v1", approved = true).checked()
        assertEquals(listOf("nombre", "dia"), t.variables)
        assertEquals("Hola Ana, tu cita es el {{x}} \$1. Gracias, Ana.", t.render(mapOf("nombre" to "Ana", "dia" to "{{x}} \$1")))
        assertFailsWith<InvalidInputException> { t.render(mapOf("nombre" to "Ana")) }
        assertFailsWith<InvalidInputException> { t.render(mapOf("nombre" to "Ana", "dia" to "lunes", "otro" to "x")) }
        assertFailsWith<InvalidInputException> { t.copy(body = "Hola {{Nombre}}").checked() }
        assertFailsWith<InvalidInputException> { t.copy(externalName = null).checked() }
    }

    @Test fun `a channel needs a queue unless it is video, which keeps nothing else`() {
        assertFailsWith<InvalidInputException> { ChannelPlan("WhatsApp", "simulated").checked(ChannelKind.WHATSAPP) }
        assertFailsWith<InvalidInputException> { ChannelPlan("SMS", "simulated", queueId = queue, welcome = "x".repeat(481)).checked(ChannelKind.SMS) }
        assertNull(ChannelPlan("Video", "video-link", queueId = queue, welcome = "Hola").checked(ChannelKind.VIDEO).let { it.queueId ?: it.welcome })
    }

    @Test fun `files are recognised by their content`() {
        assertEquals(FileType.PDF, FileType.of("application/pdf; x=1", "%PDF-1.7".encodeToByteArray()))
        assertFailsWith<InvalidInputException> { FileType.of("image/png", "<html>".encodeToByteArray()) }
        assertFailsWith<InvalidInputException> { FileType.of("text/html", "<html>".encodeToByteArray()) }
        assertFailsWith<InvalidInputException> { FileType.of("application/pdf", ByteArray(0)) }
        assertEquals("foto 'a'.png", FileType.name("C:\\x\\..\\foto \"a\".png"))
    }

    @Test fun `attachments never leave their folder`() = runTest {
        val vault = AesContentVault(true) { ByteArray(32) }
        val tenant = UUID.randomUUID()
        val outside = Files.createTempFile("secreto", ".txt").also { Files.writeString(it, "no") }
        val store = DiskAttachmentStore(Files.createTempDirectory("adjuntos").toString(), vault)
        val file = store.save(tenant, byteArrayOf(1, 2))
        assertContentEquals(byteArrayOf(1, 2), store.read(tenant, file))
        assertNull(store.read(tenant, "../${outside.fileName}"))
        assertNull(store.read(tenant, outside.toString()))
        store.delete(file)
        assertNull(store.read(tenant, file))
        assertFalse(DiskAttachmentStore("", vault).ready)
    }

    @Test fun `a provider notice must be signed and recent`() = runBlocking<Unit> {
        val adapter = SimulatedAdapter(jacksonMapperBuilder().build(), Clock.fixed(now, ZoneOffset.UTC))
        val body = """{"messages":[{"id":"m1","from":"0991234567","text":"Hola"}],"statuses":[{"reference":"r1","status":"READ"}]}""".encodeToByteArray()
        fun signed(at: Instant, key: String = "clave", content: ByteArray = body) = Webhook(
            mapOf("x-cx-timestamp" to "${at.epochSecond}", "x-cx-signature" to HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.encodeToByteArray(), "HmacSHA256")) }.doFinal("${at.epochSecond}.".encodeToByteArray() + body))), content,
        )
        val signals = adapter.receive(signed(now), ChannelKeys.unpack("clave"))
        assertEquals("m1", assertIs<Signal.Incoming>(signals[0]).externalId)
        assertEquals(MessageStatus.READ, assertIs<Signal.StatusChanged>(signals[1]).status)
        assertFailsWith<ForbiddenOperationException> { adapter.receive(signed(now, "otra"), ChannelKeys.unpack("clave")) }
        assertFailsWith<ForbiddenOperationException> { adapter.receive(signed(now.minusSeconds(301)), ChannelKeys.unpack("clave")) }
        assertFailsWith<ForbiddenOperationException> { adapter.receive(signed(now, content = body + 32), ChannelKeys.unpack("clave")) }
        assertFailsWith<ForbiddenOperationException> { adapter.receive(Webhook(emptyMap(), body), ChannelKeys.unpack("clave")) }
    }

    @Test fun `adapters check their own settings`() {
        val video = LinkVideoAdapter()
        val settings = mapOf("baseUrl" to "https://video.example/")
        video.check(settings)
        assertTrue(video.room(settings).startsWith("https://video.example/cx-"))
        assertNotEquals(video.room(settings), video.room(settings))
        listOf(emptyMap(), mapOf("baseUrl" to "http://video.example"), mapOf("baseUrl" to "https://video.example?x=1"), settings + ("otro" to "x")).forEach { assertFailsWith<InvalidInputException>("$it") { video.check(it) } }
        WebChatAdapter().check(mapOf("allowedOrigins" to "https://a.example, https://b.example:8443"))
        assertFailsWith<InvalidInputException> { WebChatAdapter().check(mapOf("allowedOrigins" to "a.example/pagina")) }
        val all = ChannelAdapters(listOf(video, WebChatAdapter()))
        assertFailsWith<InvalidInputException> { all.require(ChannelKind.WHATSAPP, "video-link", 1) }
        assertFailsWith<InvalidInputException> { all.require(ChannelKind.VIDEO, "video-link", 2) }
        assertFailsWith<IllegalArgumentException> { ChannelAdapters(listOf(video, LinkVideoAdapter())) }
    }

    @Test fun `requests over the limit wait for the next window`() {
        var time = now
        val limiter = RateLimiter(object : Clock() { override fun instant() = time; override fun getZone() = ZoneOffset.UTC; override fun withZone(zone: ZoneId?) = this })
        repeat(3) { limiter.check("a", 3, Duration.ofMinutes(1)) }
        assertFailsWith<TooManyRequestsException> { limiter.check("a", 3, Duration.ofMinutes(1)) }
        limiter.check("b", 3, Duration.ofMinutes(1))
        time = now.plusSeconds(60)
        limiter.check("a", 3, Duration.ofMinutes(1))
    }
}
