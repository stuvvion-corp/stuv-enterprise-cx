package org.stuvvion.cx.omnichannel.adapter

import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.Resource
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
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
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import org.stuvvion.cx.omnichannel.application.ChannelConfigService
import org.stuvvion.cx.omnichannel.application.ChannelKeys
import org.stuvvion.cx.omnichannel.application.Collector
import org.stuvvion.cx.omnichannel.application.ConversationFilter
import org.stuvvion.cx.omnichannel.application.ConversationService
import org.stuvvion.cx.omnichannel.application.Courier
import org.stuvvion.cx.omnichannel.application.Draft
import org.stuvvion.cx.omnichannel.application.Intake
import org.stuvvion.cx.omnichannel.application.Keeper
import org.stuvvion.cx.omnichannel.application.NewConversation
import org.stuvvion.cx.omnichannel.application.WebChatService
import org.stuvvion.cx.omnichannel.application.Webhook
import org.stuvvion.cx.omnichannel.domain.Attachment
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.ChannelPlan
import org.stuvvion.cx.omnichannel.domain.ConfigKind
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.TemplatePlan
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.attachment
import org.stuvvion.cx.shared.adapter.joined
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.FileType
import reactor.core.publisher.Flux

/** Las claves solo entran, por el nombre que les da su proveedor: la que no viene no cambia; vacía = se quita. [secret] = la clave única de los proveedores que solo tienen una. */
class CreateChannelRequest(val kind: ChannelKind, val institutionId: UUID? = null, val plan: ChannelPlan, secret: String? = null, secrets: Map<String, String>? = null) { val keys = keys(secret, secrets) }
class SaveChannelRequest(val plan: ChannelPlan, val version: Long, secret: String? = null, secrets: Map<String, String>? = null) { val keys = keys(secret, secrets) }
private fun keys(one: String?, all: Map<String, String>?) = all.orEmpty() + listOfNotNull(one?.let { ChannelKeys.MAIN to it })
data class SaveTemplateRequest(val plan: TemplatePlan, val version: Long)
data class SimulateRequest(val from: String, val name: String? = null, val text: String)
data class ReadNoticesRequest(val upTo: Long)
data class SeenRequest(val seq: Long)
data class NoteRequest(val text: String)
data class IdentifyContactRequest(val customerId: UUID)
data class TransferConversationRequest(val queueId: UUID? = null, val memberId: UUID? = null, val reason: String)
data class CloseConversationRequest(val dispositionId: UUID? = null, val notes: String? = null, val reason: String? = null, val answers: Map<String, String> = emptyMap())
data class CreatedConversation(val conversationId: UUID)
data class VideoRoom(val url: String)

/** Configuración. Para restaurar una versión anterior se guarda de nuevo su `plan`. */
@RestController
@RequestMapping("/api/v1/omnichannel")
class ChannelController(private val config: ChannelConfigService, private val intake: Intake) {
    @GetMapping("/providers") suspend fun providers(caller: Caller) = config.providers(caller)
    @GetMapping("/queues") suspend fun queues(caller: Caller) = config.queues(caller)
    @GetMapping("/channels") suspend fun channels(caller: Caller) = config.channels(caller)
    @PostMapping("/channels") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createChannel(caller: Caller, @RequestBody b: CreateChannelRequest) = config.createChannel(caller, b.institutionId, b.kind, b.plan, b.keys)
    @PutMapping("/channels/{id}") suspend fun updateChannel(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveChannelRequest) = config.updateChannel(caller, id, b.plan, b.version, b.keys)
    /** Solo en canales simulados: hace como si alguien escribiera. */
    @PostMapping("/channels/{id}/simulate") suspend fun simulate(caller: Caller, @PathVariable id: UUID, @RequestBody b: SimulateRequest) = CreatedConversation(intake.simulate(caller, id, b.from, b.name, b.text))

    @GetMapping("/templates") suspend fun templates(caller: Caller) = config.templates(caller)
    @PostMapping("/templates") @ResponseStatus(HttpStatus.CREATED) suspend fun createTemplate(caller: Caller, @RequestBody plan: TemplatePlan) = config.saveTemplate(caller, null, plan, 0)
    @PutMapping("/templates/{id}") suspend fun updateTemplate(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveTemplateRequest) = config.saveTemplate(caller, id, b.plan, b.version)

    @GetMapping("/versions/{kind}/{id}") suspend fun versions(caller: Caller, @PathVariable kind: ConfigKind, @PathVariable id: UUID) = config.versions(caller, kind, id)
}

@RestController
@RequestMapping("/api/v1/omnichannel")
class ConversationController(private val service: ConversationService) {
    /** La bandeja de quien atiende. Es un POST porque renueva su presencia y le reparte trabajo. */
    @PostMapping("/inbox") suspend fun inbox(caller: Caller) = service.sync(caller)
    @GetMapping("/options") suspend fun options(caller: Caller) = service.options(caller)
    @GetMapping("/notices") suspend fun notices(caller: Caller) = service.notices(caller)
    @PostMapping("/notices/read") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun readNotices(caller: Caller, @RequestBody b: ReadNoticesRequest) = service.readNotices(caller, b.upTo)

    @GetMapping("/conversations")
    suspend fun page(
        caller: Caller, @RequestParam(required = false) status: ConversationStatus?, @RequestParam(required = false) channelId: UUID?, @RequestParam(required = false) agentId: UUID?,
        @RequestParam(required = false) customerId: UUID?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = service.page(caller, ConversationFilter(status, channelId, agentId), customerId, after, limit)
    @PostMapping("/conversations") @ResponseStatus(HttpStatus.CREATED) suspend fun start(caller: Caller, @RequestBody b: NewConversation) = service.start(caller, b)

    @GetMapping("/conversations/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = service.detail(caller, id)
    @GetMapping("/conversations/{id}/related") suspend fun related(caller: Caller, @PathVariable id: UUID) = service.related(caller, id)
    @GetMapping("/conversations/{id}/messages") suspend fun messages(caller: Caller, @PathVariable id: UUID, @RequestParam before: Long) = service.messages(caller, id, before)
    @PostMapping("/conversations/{id}/claim") suspend fun claim(caller: Caller, @PathVariable id: UUID) = service.claim(caller, id)
    @PostMapping("/conversations/{id}/seen") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun seen(caller: Caller, @PathVariable id: UUID, @RequestBody b: SeenRequest) = service.seen(caller, id, b.seq)
    @PostMapping("/conversations/{id}/messages") suspend fun send(caller: Caller, @PathVariable id: UUID, @RequestBody b: Draft) = service.send(caller, id, b)
    @PostMapping("/conversations/{id}/messages/{messageId}/retry") suspend fun retry(caller: Caller, @PathVariable id: UUID, @PathVariable messageId: UUID) = service.retry(caller, id, messageId)
    @PostMapping("/conversations/{id}/notes") suspend fun note(caller: Caller, @PathVariable id: UUID, @RequestBody b: NoteRequest) = service.note(caller, id, b.text)
    @PostMapping("/conversations/{id}/video") suspend fun invite(caller: Caller, @PathVariable id: UUID) = VideoRoom(service.invite(caller, id))
    @PostMapping("/conversations/{id}/customer") suspend fun identify(caller: Caller, @PathVariable id: UUID, @RequestBody b: IdentifyContactRequest) = service.identify(caller, id, b.customerId)
    @PostMapping("/conversations/{id}/transfer") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun transfer(caller: Caller, @PathVariable id: UUID, @RequestBody b: TransferConversationRequest) = service.transfer(caller, id, b.queueId, b.memberId, b.reason)
    @PostMapping("/conversations/{id}/close") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun close(caller: Caller, @PathVariable id: UUID, @RequestBody b: CloseConversationRequest) = service.close(caller, id, b.dispositionId, b.notes, b.reason, b.answers)

    /** El cuerpo es el archivo tal cual, con su Content-Type. */
    @PostMapping("/conversations/{id}/attachments") @ResponseStatus(HttpStatus.CREATED)
    suspend fun upload(caller: Caller, @PathVariable id: UUID, @RequestParam name: String, @RequestHeader(HttpHeaders.CONTENT_TYPE) type: String, @RequestBody body: Flux<DataBuffer>) =
        service.upload(caller, id, name, type, body.joined(FileType.MAX_BYTES))
    @GetMapping("/conversations/{id}/attachments/{attachmentId}")
    suspend fun file(caller: Caller, @PathVariable id: UUID, @PathVariable attachmentId: UUID) = service.file(caller, id, attachmentId).download()

    @GetMapping("/live") suspend fun live(caller: Caller) = service.live(caller)
    @GetMapping("/report") suspend fun report(caller: Caller, @RequestParam(defaultValue = "7") days: Int) = service.report(caller, days)
}

data class OpenChatRequest(val name: String? = null, val email: String? = null)
data class ChatMessageRequest(val text: String)

/** El chat de la web del cliente. Público: sin token de Management. */
@RestController
@RequestMapping("/public/webchat/{channelId}")
class WebChatController(private val chat: WebChatService) {
    private val script = ClassPathResource("webchat/widget.js")

    @GetMapping("/widget.js") fun widget(@PathVariable channelId: UUID): ResponseEntity<Resource> =
        ResponseEntity.ok().contentType(MediaType("text", "javascript", StandardCharsets.UTF_8)).cacheControl(CacheControl.maxAge(java.time.Duration.ofMinutes(5)).cachePublic()).body(script)

    @GetMapping suspend fun info(@PathVariable channelId: UUID, x: ServerWebExchange) = chat.info(channelId, x.origin, x.ip)
    @PostMapping("/sessions") @ResponseStatus(HttpStatus.CREATED) suspend fun open(@PathVariable channelId: UUID, @RequestBody b: OpenChatRequest, x: ServerWebExchange) = chat.open(channelId, x.origin, x.ip, b.name, b.email)
    @GetMapping("/messages") suspend fun read(@PathVariable channelId: UUID, @RequestHeader(TOKEN) token: String, @RequestParam(defaultValue = "0") after: Long, x: ServerWebExchange) = chat.read(channelId, x.origin, x.ip, token, after)
    @PostMapping("/messages") @ResponseStatus(HttpStatus.ACCEPTED)
    suspend fun write(@PathVariable channelId: UUID, @RequestHeader(TOKEN) token: String, @RequestBody b: ChatMessageRequest, x: ServerWebExchange) = chat.write(channelId, x.origin, x.ip, token, b.text)
    /** El cuerpo es el archivo tal cual, con su Content-Type. */
    @PostMapping("/attachments") @ResponseStatus(HttpStatus.ACCEPTED)
    suspend fun upload(@PathVariable channelId: UUID, @RequestHeader(TOKEN) token: String, @RequestParam name: String, @RequestHeader(HttpHeaders.CONTENT_TYPE) type: String, @RequestBody body: Flux<DataBuffer>, x: ServerWebExchange) =
        chat.upload(channelId, x.origin, x.ip, token, name, type, body.joined(FileType.MAX_BYTES))
    @GetMapping("/attachments/{attachmentId}")
    suspend fun file(@PathVariable channelId: UUID, @PathVariable attachmentId: UUID, @RequestHeader(TOKEN) token: String, x: ServerWebExchange) = chat.file(channelId, x.origin, x.ip, token, attachmentId).download()

    private val ServerWebExchange.origin get() = request.headers.origin
    private val ServerWebExchange.ip get() = request.remoteAddress?.address?.hostAddress ?: "?"

    companion object { const val TOKEN = "X-Chat-Token" }
}

/** Avisos de los proveedores. Cada adaptador comprueba la firma con la clave de su canal. [address] = la dirección pública de CX: hay proveedores que la firman. */
@RestController
class ChannelWebhookController(private val intake: Intake, @Value("\${cx.public.url}") address: String) {
    private val address = address.trimEnd('/')

    /** Meta comprueba así la dirección antes de enviarle avisos. */
    @GetMapping("/webhooks/channels/{channelId}", produces = [MediaType.TEXT_PLAIN_VALUE])
    suspend fun verify(@PathVariable channelId: UUID, @RequestParam query: Map<String, String>) = intake.challenge(channelId, query)

    @PostMapping("/webhooks/channels/{channelId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun receive(@PathVariable channelId: UUID, x: ServerWebExchange) {
        val headers = buildMap { x.request.headers.forEach { name, values -> values.firstOrNull()?.let { put(name.lowercase(), it) } } }
        val uri = x.request.uri
        // El cuerpo se lee tal cual, también si es un formulario: la firma es sobre lo que llegó.
        intake.webhook(channelId, Webhook(headers, x.request.body.joined(2 * FileType.MAX_BYTES), if (address.isEmpty()) uri.toString() else address + uri.rawPath + uri.rawQuery?.let { "?$it" }.orEmpty()))
    }
}

/** Envíos y repaso periódico. Con varias réplicas, cada mensaje lo toma una sola. */
@Component
@RunsIn(ProcessRole.JOBS)
class ChannelRuntime(private val courier: Courier, private val keeper: Keeper, private val collector: Collector) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.omnichannel.delivery-interval}", initialDelayString = "\${cx.omnichannel.delivery-interval}")
    suspend fun deliver() = quietly("channel delivery") { courier.deliver() }

    @Scheduled(fixedDelayString = "\${cx.omnichannel.sweep-interval}", initialDelayString = "\${cx.omnichannel.delivery-interval}")
    suspend fun collect() = quietly("channel collection") { collector.collect() }

    @Scheduled(fixedDelayString = "\${cx.omnichannel.sweep-interval}", initialDelayString = "\${cx.omnichannel.sweep-interval}")
    suspend fun sweep() = quietly("conversation sweep") { keeper.sweep() }

    private suspend fun quietly(task: String, block: suspend () -> Unit) = try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.warn("{} failed {}", task, e.javaClass.simpleName) }
}

private fun Pair<Attachment, ByteArray>.download() = attachment(first.name, first.contentType, second)
