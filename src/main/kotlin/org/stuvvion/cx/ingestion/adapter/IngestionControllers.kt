package org.stuvvion.cx.ingestion.adapter

import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.SmartLifecycle
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.server.reactive.ServerHttpRequest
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
import org.stuvvion.cx.ingestion.application.BatchFilter
import org.stuvvion.cx.ingestion.application.BatchService
import org.stuvvion.cx.ingestion.application.BatchSummary
import org.stuvvion.cx.ingestion.application.BatchWorker
import org.stuvvion.cx.ingestion.application.ChannelSecrets
import org.stuvvion.cx.ingestion.application.ChannelService
import org.stuvvion.cx.ingestion.application.ChannelSupport
import org.stuvvion.cx.ingestion.application.TemplateService
import org.stuvvion.cx.ingestion.domain.BatchStatus
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ChannelPlan
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.ingestion.domain.RowCounts
import org.stuvvion.cx.ingestion.domain.RowStatus
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.shared.adapter.ErrorResponse
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TokenBuckets
import org.stuvvion.cx.shared.adapter.attachment
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.domain.Caller

data class CreateTemplateRequest(val institutionId: UUID? = null, val name: String, val plan: TemplatePlan)
data class UpdateTemplateRequest(val name: String, val active: Boolean, val version: Long)
data class DraftRequest(val plan: TemplatePlan)
data class ReasonRequest(val reason: String)
data class NoteRequest(val text: String)
data class ChooseTemplateRequest(val templateId: UUID)
data class ReprocessRequest(val templateId: UUID? = null)
data class CorrectRowRequest(val values: Map<String, String?>, val version: Long) { override fun toString() = "CorrectRowRequest(version=$version)" }
/** `secret` es la contraseña del buzón; ausente al editar, se conserva la que haya. */
data class CreateChannelRequest(val institutionId: UUID, val kind: Channel, val plan: ChannelPlan, val secret: String? = null) { override fun toString() = "CreateChannelRequest(kind=$kind)" }
data class UpdateChannelRequest(val plan: ChannelPlan, val active: Boolean, val version: Long, val secret: String? = null) { override fun toString() = "UpdateChannelRequest(version=$version)" }
data class ChannelVersionRequest(val version: Long)
/** Lo que ve el sistema de la institución de un archivo que entregó. */
data class ReceiptResponse(val id: UUID, val file: String, val status: BatchStatus, val detail: String?, val counts: RowCounts)
private fun BatchSummary.receipt() = ReceiptResponse(batch.id, fileName, batch.status, batch.detail, batch.counts)

/** El cuerpo de la petición es el archivo tal cual, sin formulario: llega por partes y no se guarda en memoria. */
private fun ServerHttpRequest.file(): Flow<ByteArray> = body.asFlow().map { buffer -> ByteArray(buffer.readableByteCount()).also { buffer.read(it); DataBufferUtils.release(buffer) } }

private fun download(name: String, content: Flow<ByteArray>): ResponseEntity<Flow<ByteArray>> = ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).header("X-Content-Type-Options", "nosniff").body(content)

@RestController
@RequestMapping("/api/v1/ingestion")
class IngestionController(private val batches: BatchService, private val templates: TemplateService) {
    @PostMapping("/files") @ResponseStatus(HttpStatus.CREATED)
    suspend fun upload(caller: Caller, @RequestParam name: String, @RequestParam institutionId: UUID?, @RequestParam templateId: UUID?, request: ServerHttpRequest) = batches.upload(caller, institutionId, templateId, name, request.file())

    // ---- lotes ----
    @GetMapping("/batches")
    suspend fun page(caller: Caller, @RequestParam status: BatchStatus?, @RequestParam institutionId: UUID?, @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int) =
        batches.page(caller, BatchFilter(status, institutionId), after, limit)
    @GetMapping("/totals") suspend fun totals(caller: Caller) = batches.totals(caller)
    @GetMapping("/batches/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = batches.detail(caller, id)
    @GetMapping("/batches/{id}/history") suspend fun history(caller: Caller, @PathVariable id: UUID) = batches.history(caller, id)
    @GetMapping("/batches/{id}/rows")
    suspend fun rows(caller: Caller, @PathVariable id: UUID, @RequestParam status: RowStatus?, @RequestParam(defaultValue = "0") after: Int, @RequestParam(defaultValue = "50") limit: Int) = batches.rows(caller, id, status, after, limit)
    @PutMapping("/batches/{id}/rows/{number}")
    suspend fun correct(caller: Caller, @PathVariable id: UUID, @PathVariable number: Int, @RequestBody b: CorrectRowRequest) = batches.correct(caller, id, number, b.values, b.version)
    @PostMapping("/batches/{id}/notes") @ResponseStatus(HttpStatus.CREATED) suspend fun note(caller: Caller, @PathVariable id: UUID, @RequestBody b: NoteRequest) = batches.note(caller, id, b.text)
    @PostMapping("/batches/{id}/approval") suspend fun approve(caller: Caller, @PathVariable id: UUID) = batches.approve(caller, id)
    @PostMapping("/batches/{id}/discard") suspend fun discard(caller: Caller, @PathVariable id: UUID, @RequestBody b: ReasonRequest) = batches.discard(caller, id, b.reason)
    @PostMapping("/batches/{id}/release") suspend fun release(caller: Caller, @PathVariable id: UUID, @RequestBody b: ReasonRequest) = batches.release(caller, id, b.reason)
    @PostMapping("/batches/{id}/template") suspend fun choose(caller: Caller, @PathVariable id: UUID, @RequestBody b: ChooseTemplateRequest) = batches.assignTemplate(caller, id, b.templateId)
    @PostMapping("/batches/{id}/reprocess") @ResponseStatus(HttpStatus.CREATED) suspend fun reprocess(caller: Caller, @PathVariable id: UUID, @RequestBody b: ReprocessRequest) = batches.reprocess(caller, id, b.templateId)

    @GetMapping("/batches/{id}/file")
    suspend fun original(caller: Caller, @PathVariable id: UUID): ResponseEntity<Flow<ByteArray>> = batches.original(caller, id).let { (file, content) -> download(file.name, content) }
    @GetMapping("/batches/{id}/report")
    suspend fun report(caller: Caller, @PathVariable id: UUID): ResponseEntity<Flow<ByteArray>> = batches.report(caller, id).let { (name, content) -> download(name, content.map { it.encodeToByteArray() }) }

    @GetMapping("/records") suspend fun records(caller: Caller, @RequestParam search: String) = batches.records(caller, search)

    // ---- plantillas ----
    @GetMapping("/templates") suspend fun templates(caller: Caller) = templates.all(caller)
    @PostMapping("/templates") @ResponseStatus(HttpStatus.CREATED) suspend fun createTemplate(caller: Caller, @RequestBody b: CreateTemplateRequest) = templates.create(caller, b.institutionId, b.name, b.plan)
    @PutMapping("/templates/{id}") suspend fun updateTemplate(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateTemplateRequest) = templates.update(caller, id, b.name, b.active, b.version)
    @GetMapping("/templates/{id}/versions") suspend fun versions(caller: Caller, @PathVariable id: UUID) = templates.versions(caller, id)
    @PostMapping("/templates/{id}/versions") @ResponseStatus(HttpStatus.CREATED) suspend fun draft(caller: Caller, @PathVariable id: UUID, @RequestBody b: DraftRequest) = templates.draft(caller, id, b.plan)
    @PostMapping("/templates/{id}/versions/{number}/publication") suspend fun publish(caller: Caller, @PathVariable id: UUID, @PathVariable number: Int) = templates.publish(caller, id, number)
    @PostMapping("/templates/{id}/versions/{number}/rejection") suspend fun reject(caller: Caller, @PathVariable id: UUID, @PathVariable number: Int, @RequestBody b: ReasonRequest) = templates.reject(caller, id, number, b.reason)
    @PostMapping("/templates/{id}/versions/{number}/restoration") suspend fun restore(caller: Caller, @PathVariable id: UUID, @PathVariable number: Int) = templates.restore(caller, id, number)
    @PostMapping("/templates/{id}/versions/{number}/test")
    suspend fun test(caller: Caller, @PathVariable id: UUID, @PathVariable number: Int, @RequestParam name: String, request: ServerHttpRequest) = templates.test(caller, id, number, name, request.file())
    @PostMapping("/inspections") suspend fun inspect(caller: Caller, @RequestParam name: String, request: ServerHttpRequest) = templates.inspect(caller, name, request.file())
}

@RestController
@RequestMapping("/api/v1/ingestion/channels")
class IntakeChannelController(
    private val channels: ChannelService, private val secrets: ChannelSecrets, private val sftp: SftpIntake, @Value("\${cx.ingestion.sftp-address}") private val address: String, @Value("\${cx.ingestion.clamav}") private val antivirus: String,
) {
    @GetMapping suspend fun all(caller: Caller) = channels.all(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: CreateChannelRequest) = channels.create(caller, b.institutionId, b.kind, b.plan, b.secret)
    @PutMapping("/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateChannelRequest) = channels.update(caller, id, b.plan, b.active, b.secret, b.version)
    @PostMapping("/{id}/key") suspend fun rotate(caller: Caller, @PathVariable id: UUID, @RequestBody b: ChannelVersionRequest) = channels.rotateKey(caller, id, b.version)
    /** Qué tiene configurado el servidor. */
    @GetMapping("/support") suspend fun support(caller: Caller): ChannelSupport {
        channels.all(caller)
        return ChannelSupport(address.takeIf { sftp.enabled && it.isNotBlank() }, sftp.fingerprint, secrets.ready, antivirus.isNotBlank())
    }
}

/** Entrega de archivos desde el sistema de una institución. La clave identifica el canal, y el canal, a la institución. */
@RestController
@RequestMapping("/intake/v1/files")
class IntakeApiController(private val channels: ChannelService, @Value("\${cx.ingestion.requests-per-minute}") perMinute: Int, clock: Clock) {
    private val buckets = TokenBuckets(perMinute, clock)

    @PostMapping
    suspend fun deliver(@RequestHeader("X-Api-Key", required = false) key: String?, @RequestParam name: String, request: ServerHttpRequest): ResponseEntity<Any> = withChannel(key) { tenantId, channel ->
        val batch = channels.deliver(tenantId, channel.id, name, null, request.file())
        ResponseEntity.accepted().body(channels.delivered(tenantId, channel.id, batch.id)!!.receipt())
    }

    @GetMapping("/{id}")
    suspend fun status(@RequestHeader("X-Api-Key", required = false) key: String?, @PathVariable id: UUID): ResponseEntity<Any> = withChannel(key) { tenantId, channel ->
        channels.delivered(tenantId, channel.id, id)?.let { ResponseEntity.ok(it.receipt()) } ?: ResponseEntity.status(HttpStatus.NOT_FOUND).body(ErrorResponse("not_found", "No existe esa entrega."))
    }

    private suspend fun withChannel(key: String?, action: suspend (UUID, IntakeChannel) -> ResponseEntity<Any>): ResponseEntity<Any> {
        val wait = buckets.take(key.orEmpty().take(100))
        if (wait > 0) return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", wait.toString()).body(ErrorResponse("too_many_requests", "Demasiadas peticiones con esta clave. Espera $wait segundos."))
        val (tenantId, channel) = key?.let { channels.byKey(it) } ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ErrorResponse("unauthorized", "La clave no es válida."))
        return action(tenantId, channel)
    }
}

/** Trabajo en segundo plano: lotes, buzones y servidor SFTP. Se puede apagar en los nodos que solo atienden peticiones. */
@Component
@RunsIn(ProcessRole.INGESTION)
class IngestionRuntime(
    private val worker: BatchWorker, private val mail: MailIntake, private val pull: SftpPull, private val sftp: SftpIntake, private val clock: Clock,
    @Value("\${cx.ingestion.workers}") private val workers: Int, @Value("\${cx.ingestion.poll-interval}") private val poll: Duration,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    @Volatile private var scope: CoroutineScope? = null

    override fun start() {
        sftp.start()
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope = it }
        repeat(workers) { running.launch { while (isActive) if (quietly("batch worker") { worker.round() } != true) delay(poll.toMillis()) } }
        if (workers > 0) running.launch { while (isActive) { quietly("mail intake") { mail.round() }; delay(poll.toMillis()) } }
        if (workers > 0) running.launch { while (isActive) { quietly("sftp pull") { pull.round() }; delay(poll.toMillis()) } }
    }

    /** Un lote a medias lo retoma otro proceso cuando vence su reserva. */
    override fun stop() {
        sftp.stop()
        scope?.let { running -> runBlocking { withTimeoutOrNull(10_000) { running.coroutineContext.job.cancelAndJoin() } } }
        scope = null
    }
    override fun isRunning() = scope != null

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
    fun clean() { runCatching { sftp.clean(clock.instant() - Duration.ofDays(1)) } }

    private suspend fun <T> quietly(task: String, block: suspend () -> T): T? = try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("{} failed: {}", task, e.javaClass.name); null }
}
