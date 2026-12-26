package org.stuvvion.cx.outreach.adapter

import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.outreach.api.STANDARD_FIELDS
import org.stuvvion.cx.outreach.application.BroadcastService
import org.stuvvion.cx.outreach.application.OutreachService
import org.stuvvion.cx.outreach.application.Postman
import org.stuvvion.cx.outreach.application.RecipientService
import org.stuvvion.cx.outreach.domain.BroadcastPlan
import org.stuvvion.cx.outreach.domain.Content
import org.stuvvion.cx.outreach.domain.MessageState
import org.stuvvion.cx.outreach.domain.Notice
import org.stuvvion.cx.outreach.domain.NoticeEvent
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.domain.Caller

data class SaveBroadcastRequest(val plan: BroadcastPlan, val version: Long)
data class LaunchBroadcastRequest(val at: Instant? = null, val version: Long)
data class BroadcastVersionRequest(val version: Long)
data class PreviewRequest(val channelId: UUID, val content: Content)
data class TestBroadcastRequest(val to: String)
data class NoticeRequest(val institutionId: UUID? = null, val event: NoticeEvent, val status: String? = null, val channelId: UUID, val templateId: UUID, val active: Boolean = true, val version: Long = 1) {
    fun notice() = Notice(UUID(0, 0), institutionId, event, status, channelId, templateId, active, version)
}
data class NoticeEventView(val event: NoticeEvent, val label: String, val fields: List<String>)
/** Un mensaje enviado, sin el diseño. */
data class MessageView(
    val id: UUID, val broadcastId: UUID?, val broadcastName: String?, val channelName: String, val customerId: UUID?, val name: String?, val address: String, val purpose: Purpose, val source: String, val subject: String?, val text: String?, val status: MessageState,
    val reason: String?, val createdAt: Instant, val sentAt: Instant?, val clicks: Int, val unsubscribedAt: Instant?,
)

@RestController
@RequestMapping("/api/v1/outreach")
class OutreachController(private val broadcasts: BroadcastService, private val outreach: OutreachService) {
    @GetMapping("/broadcasts") suspend fun all(caller: Caller) = broadcasts.all(caller)
    @PostMapping("/broadcasts") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody plan: BroadcastPlan) = broadcasts.create(caller, plan)
    @GetMapping("/broadcasts/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = broadcasts.detail(caller, id)
    @PutMapping("/broadcasts/{id}") suspend fun save(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveBroadcastRequest) = broadcasts.save(caller, id, b.plan, b.version)
    @PostMapping("/broadcasts/{id}/launch") suspend fun launch(caller: Caller, @PathVariable id: UUID, @RequestBody b: LaunchBroadcastRequest) = broadcasts.launch(caller, id, b.at, b.version)
    @PostMapping("/broadcasts/{id}/pause") suspend fun pause(caller: Caller, @PathVariable id: UUID, @RequestBody b: BroadcastVersionRequest) = broadcasts.pause(caller, id, b.version)
    @PostMapping("/broadcasts/{id}/resume") suspend fun resume(caller: Caller, @PathVariable id: UUID, @RequestBody b: BroadcastVersionRequest) = broadcasts.resume(caller, id, b.version)
    @PostMapping("/broadcasts/{id}/cancel") suspend fun cancel(caller: Caller, @PathVariable id: UUID, @RequestBody b: BroadcastVersionRequest) = broadcasts.cancel(caller, id, b.version)
    @PostMapping("/broadcasts/{id}/test") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun test(caller: Caller, @PathVariable id: UUID, @RequestBody b: TestBroadcastRequest) = broadcasts.test(caller, id, b.to)
    @GetMapping("/broadcasts/{id}/links") suspend fun links(caller: Caller, @PathVariable id: UUID) = broadcasts.clicks(caller, id)

    @GetMapping("/channels") suspend fun channels(caller: Caller) = broadcasts.channels(caller)
    @GetMapping("/templates") suspend fun templates(caller: Caller) = broadcasts.templates(caller)
    @GetMapping("/audience") suspend fun audience(caller: Caller, @RequestParam segmentId: UUID, @RequestParam channelId: UUID, @RequestParam purpose: Purpose) = broadcasts.audience(caller, segmentId, channelId, purpose)
    @PostMapping("/preview") suspend fun preview(caller: Caller, @RequestBody b: PreviewRequest) = broadcasts.preview(caller, b.channelId, b.content)

    /** De un envío o de un cliente. */
    @GetMapping("/messages")
    suspend fun messages(
        caller: Caller, @RequestParam(required = false) broadcastId: UUID?, @RequestParam(required = false) customerId: UUID?, @RequestParam(required = false) status: MessageState?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = outreach.page(caller, broadcastId, customerId, status, after, limit).map { v ->
        v.item.let { MessageView(it.id, it.broadcastId, v.broadcastName, v.channelName, it.customerId, v.customerName ?: it.name, it.address, it.purpose, it.source, it.subject, it.body, it.status, it.reason, it.createdAt, it.sentAt, it.clicks, it.unsubscribedAt) }
    }

    @GetMapping("/notice-events") suspend fun events() = NoticeEvent.entries.map { NoticeEventView(it, it.label, (STANDARD_FIELDS + it.fields).toList()) }
    @GetMapping("/notices") suspend fun notices(caller: Caller) = outreach.notices(caller)
    @PostMapping("/notices") @ResponseStatus(HttpStatus.CREATED) suspend fun createNotice(caller: Caller, @RequestBody b: NoticeRequest) = outreach.createNotice(caller, b.notice())
    @PutMapping("/notices/{id}") suspend fun updateNotice(caller: Caller, @PathVariable id: UUID, @RequestBody b: NoticeRequest) = outreach.updateNotice(caller, id, b.notice())
}

/** Enlaces de los mensajes: darse de baja y seguir un enlace. Sin sesión, sin cookies y sin JavaScript. */
@RestController
@RequestMapping("/m/{id}")
class RecipientController(private val recipients: RecipientService) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Solo pregunta: los antivirus de correo abren los enlaces, y eso no debe dar de baja a nadie. */
    @GetMapping
    suspend fun ask(@PathVariable id: String): ResponseEntity<String> = guarded(id) { item ->
        recipients.company(item)?.let { page(HttpStatus.OK, "¿Dejar de recibir mensajes?", "<p>${it.html()} no volverá a enviarte publicidad ni ofertas por este medio.</p><form method=\"post\"><button>No quiero recibir más</button></form>") }
    }

    /** También el botón «Cancelar suscripción» del programa de correo (RFC 8058). */
    @PostMapping
    suspend fun leave(@PathVariable id: String): ResponseEntity<String> = guarded(id) { item ->
        recipients.unsubscribe(item)?.let { page(HttpStatus.OK, "Listo", "<p>${it.html()} no volverá a enviarte publicidad ni ofertas por este medio.</p>") }
    }

    @GetMapping("/{number}")
    suspend fun follow(@PathVariable id: String, @PathVariable number: String): ResponseEntity<String> = guarded(id) { item ->
        number.toIntOrNull()?.let { recipients.open(item, it) }?.let { ResponseEntity.status(HttpStatus.FOUND).location(URI(it)).header("Referrer-Policy", "no-referrer").header("Cache-Control", "no-store").build() }
    }

    private suspend fun guarded(id: String, action: suspend (UUID) -> ResponseEntity<String>?): ResponseEntity<String> = try {
        runCatching { UUID.fromString(id) }.getOrNull()?.let { action(it) } ?: page(HttpStatus.NOT_FOUND, "Enlace no disponible", "<p>Es posible que la dirección esté incompleta.</p>")
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        log.error("recipient page failed: {}", e.javaClass.name)
        page(HttpStatus.INTERNAL_SERVER_ERROR, "Algo salió mal", "<p>Vuelve a intentarlo en unos minutos.</p>")
    }

    private fun page(status: HttpStatus, title: String, body: String): ResponseEntity<String> {
        val nonce = UUID.randomUUID().toString()
        return ResponseEntity.status(status).contentType(MediaType("text", "html", StandardCharsets.UTF_8))
            .header("Content-Security-Policy", "default-src 'none'; style-src 'nonce-$nonce'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'").header("Referrer-Policy", "no-referrer").header("Cache-Control", "no-store")
            .body("""<!DOCTYPE html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>$title</title><meta name="robots" content="noindex"><style nonce="$nonce">$STYLE</style></head><body><main><h1>$title</h1>$body</main></body></html>""")
    }

    private fun String.html() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private companion object {
        const val STYLE = "body{margin:0;background:#f4f5f7;color:#1c2330;font:16px/1.5 system-ui,sans-serif}main{max-width:520px;margin:0 auto;padding:40px 20px;background:#fff;min-height:100vh;box-sizing:border-box}h1{font-size:26px;margin:0 0 16px}" +
            "button{padding:12px 20px;font:inherit;font-weight:600;color:#fff;background:#1f4fd1;border:0;border-radius:6px;cursor:pointer}:focus-visible{outline:3px solid #8fb0ff;outline-offset:1px}"
    }
}

@Component
@RunsIn(ProcessRole.JOBS)
class OutreachRuntime(private val postman: Postman) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.outreach.interval}", initialDelayString = "\${cx.outreach.interval}")
    suspend fun deliver() = try { postman.round() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.warn("outreach delivery failed {}", e.javaClass.simpleName) }
}
