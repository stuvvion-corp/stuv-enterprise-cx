package org.stuvvion.cx.telecom.adapter

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.SmartLifecycle
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.DeleteMapping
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
import org.stuvvion.cx.privacy.api.FileEraser
import org.stuvvion.cx.privacy.api.FileStore
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.bytes
import org.stuvvion.cx.shared.adapter.served
import org.stuvvion.cx.shared.application.ContentVault
import org.stuvvion.cx.shared.application.StoredContent
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.telecom.application.PhoneService
import org.stuvvion.cx.telecom.application.RecordingRetention
import org.stuvvion.cx.telecom.application.RecordingSealer
import org.stuvvion.cx.telecom.application.RecordingStore
import org.stuvvion.cx.telecom.application.SpeechMaker
import org.stuvvion.cx.telecom.application.SwitchEvents
import org.stuvvion.cx.telecom.application.TelecomConfigService
import org.stuvvion.cx.telecom.application.VoicemailService
import org.stuvvion.cx.telecom.application.gatewayName
import org.stuvvion.cx.telecom.domain.CarrierPlan
import org.stuvvion.cx.telecom.domain.ConfigKind
import org.stuvvion.cx.telecom.domain.MenuPlan
import org.stuvvion.cx.telecom.domain.NumberPlan
import org.stuvvion.cx.telecom.domain.RoutePlan
import org.stuvvion.cx.telecom.domain.SchedulePlan
import org.stuvvion.cx.telecom.domain.TrunkPlan
import org.stuvvion.cx.telecom.domain.Voicemail
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper

/** Carpeta compartida con el nodo de voz. Vacía = no hay grabaciones que leer. */
class DiskRecordingStore(directory: String, private val vault: ContentVault) : RecordingStore, FileEraser {
    override val fileStore = FileStore.RECORDING
    private val base = directory.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
    override val ready = base != null
    /** Primero con otro nombre: el nodo nunca lee un archivo a medias. */
    override fun save(file: String, content: ByteArray) {
        val target = checkNotNull(base).resolve(file).normalize().also { require(it.startsWith(base)) }
        Files.createDirectories(target.parent)
        val draft = Files.createTempFile(target.parent, "nuevo", ".tmp")
        Files.write(draft, content)
        if ("posix" in draft.fileSystem.supportedFileAttributeViews()) Files.setPosixFilePermissions(draft, PosixFilePermissions.fromString("rw-r--r--"))
        Files.move(draft, target, StandardCopyOption.REPLACE_EXISTING)
    }
    override fun prepare(file: String) { Files.createDirectories(checkNotNull(base).resolve(file).normalize().also { require(it.startsWith(base)) }.parent) }
    override fun find(file: String): Path? = base?.resolve(file)?.normalize()?.takeIf { it.startsWith(base) && Files.isRegularFile(it) }
    override fun delete(file: String) { find(file)?.let(Files::deleteIfExists) }
    override suspend fun recording(tenantId: UUID, file: String): StoredContent? = find(file)?.let { vault.content(tenantId, file, it) }
    override suspend fun seal(tenantId: UUID, file: String): Boolean {
        val target = find(file) ?: return true // el nodo no llegó a escribirla
        return withContext(Dispatchers.IO) {
            try {
                val draft = Files.createTempFile(target.parent, "cifrada", ".tmp")
                try { if (vault.sealFile(tenantId, file, target, draft)) Files.move(draft, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) } finally { Files.deleteIfExists(draft) }
                true
            } catch (e: IOException) { log.error("recording not sealed: {}", e.javaClass.name); false }
        }
    }
    override suspend fun eraseFile(file: String) = ready && withContext(Dispatchers.IO) { try { delete(file); true } catch (e: IOException) { log.error("recording not erased: {}", e.javaClass.name); false } }
    private val log = LoggerFactory.getLogger(javaClass)
}

/** Mantiene la conexión con la central. Todos los procesos pueden darle órdenes; solo los de voz atienden lo que cuenta. */
@Component
class VoiceRuntime(private val switch: EslSwitch, private val events: SwitchEvents, @Value("\${cx.roles}") roles: String) : SmartLifecycle {
    private val listens = ProcessRole.VOICE in ProcessRole.parse(roles)
    @Volatile private var running = false
    override fun start() { running = true; switch.start(listens, events::handle) }
    override fun stop() { running = false; switch.stop() }
    override fun isRunning() = running
}

@Component
@RunsIn(ProcessRole.VOICE)
class VoiceSchedule(private val events: SwitchEvents, private val retention: RecordingRetention, private val sealer: RecordingSealer) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.telephony.sweep-interval}", initialDelayString = "\${cx.telephony.sweep-interval}")
    suspend fun sweep() = quietly("voice sweep") { events.sweep() }

    @Scheduled(fixedDelayString = "\${cx.telephony.dialer-interval}", initialDelayString = "\${cx.telephony.dialer-interval}")
    suspend fun dial() = quietly("dialer") { events.pace() }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
    suspend fun purge() = quietly("recording retention") { retention.run() }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
    suspend fun seal() = quietly("recording sealing") { sealer.run() }

    private suspend fun quietly(task: String, block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("{} failed: {}", task, e.javaClass.name) }
    }
}

data class SaveCarrierRequest(val plan: CarrierPlan, val version: Long = 0)
/** `secret` ausente deja la contraseña como está; vacía la quita. */
data class SaveTrunkRequest(val plan: TrunkPlan, val version: Long = 0, val secret: String? = null) {
    override fun toString() = "SaveTrunkRequest(plan=$plan, version=$version)"
}
data class SaveNumberRequest(val plan: NumberPlan, val version: Long = 0)
data class SaveRouteRequest(val plan: RoutePlan, val version: Long = 0)
data class SaveMenuRequest(val plan: MenuPlan, val version: Long = 0)
data class SaveScheduleRequest(val plan: SchedulePlan, val version: Long = 0)
data class TestCallRequest(val phone: String)
data class SpeechRequest(val name: String, val text: String)
data class AttendVoicemailRequest(val note: String? = null)

/** Carriers, troncales, números y rutas. Para restaurar una versión anterior se guarda de nuevo su `plan`. */
@RestController
@RequestMapping("/api/v1/telephony")
class TelephonyConfigController(private val config: TelecomConfigService) {
    @GetMapping("/carriers") suspend fun carriers(caller: Caller) = config.carriers(caller)
    @PostMapping("/carriers") @ResponseStatus(HttpStatus.CREATED) suspend fun createCarrier(caller: Caller, @RequestBody b: SaveCarrierRequest) = config.saveCarrier(caller, null, b.plan, 0)
    @PutMapping("/carriers/{id}") suspend fun updateCarrier(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveCarrierRequest) = config.saveCarrier(caller, id, b.plan, b.version)

    @GetMapping("/trunks") suspend fun trunks(caller: Caller) = config.trunks(caller)
    @PostMapping("/trunks") @ResponseStatus(HttpStatus.CREATED) suspend fun createTrunk(caller: Caller, @RequestBody b: SaveTrunkRequest) = config.saveTrunk(caller, null, b.plan, 0, b.secret)
    @PutMapping("/trunks/{id}") suspend fun updateTrunk(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveTrunkRequest) = config.saveTrunk(caller, id, b.plan, b.version, b.secret)
    @PostMapping("/trunks/{id}/test") @ResponseStatus(HttpStatus.CREATED) suspend fun test(caller: Caller, @PathVariable id: UUID, @RequestBody b: TestCallRequest) = config.testTrunk(caller, id, b.phone)

    @GetMapping("/numbers") suspend fun numbers(caller: Caller) = config.numbers(caller)
    @PostMapping("/numbers") @ResponseStatus(HttpStatus.CREATED) suspend fun createNumber(caller: Caller, @RequestBody b: SaveNumberRequest) = config.saveNumber(caller, null, b.plan, 0)
    @PutMapping("/numbers/{id}") suspend fun updateNumber(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveNumberRequest) = config.saveNumber(caller, id, b.plan, b.version)

    @GetMapping("/routes") suspend fun routes(caller: Caller) = config.routes(caller)
    @PostMapping("/routes") @ResponseStatus(HttpStatus.CREATED) suspend fun createRoute(caller: Caller, @RequestBody b: SaveRouteRequest) = config.saveRoute(caller, null, b.plan, 0)
    @PutMapping("/routes/{id}") suspend fun updateRoute(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveRouteRequest) = config.saveRoute(caller, id, b.plan, b.version)

    @GetMapping("/menus") suspend fun menus(caller: Caller) = config.menus(caller)
    @PostMapping("/menus") @ResponseStatus(HttpStatus.CREATED) suspend fun createMenu(caller: Caller, @RequestBody b: SaveMenuRequest) = config.saveMenu(caller, null, b.plan, 0)
    @PutMapping("/menus/{id}") suspend fun updateMenu(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveMenuRequest) = config.saveMenu(caller, id, b.plan, b.version)

    @GetMapping("/menus/report") suspend fun menuReport(caller: Caller, @RequestParam(defaultValue = "30") days: Int) = config.menuReport(caller, days)

    @GetMapping("/schedules") suspend fun schedules(caller: Caller) = config.schedules(caller)
    @PostMapping("/schedules") @ResponseStatus(HttpStatus.CREATED) suspend fun createSchedule(caller: Caller, @RequestBody b: SaveScheduleRequest) = config.saveSchedule(caller, null, b.plan, 0)
    @PutMapping("/schedules/{id}") suspend fun updateSchedule(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveScheduleRequest) = config.saveSchedule(caller, id, b.plan, b.version)

    @GetMapping("/audios") suspend fun audios(caller: Caller) = config.audios(caller)
    /** El cuerpo es el WAV tal cual. */
    @PostMapping("/audios", consumes = [MediaType.APPLICATION_OCTET_STREAM_VALUE]) @ResponseStatus(HttpStatus.CREATED)
    suspend fun addAudio(caller: Caller, @RequestParam name: String, @RequestBody content: Flow<DataBuffer>) = config.addAudio(caller, name, content.bytes(MAX_AUDIO))
    /** El audio lo dice una voz sintética. */
    @PostMapping("/audios/speech") @ResponseStatus(HttpStatus.CREATED) suspend fun speak(caller: Caller, @RequestBody b: SpeechRequest) = config.speak(caller, b.name, b.text)
    @GetMapping("/audios/{id}/content", produces = ["audio/wav"]) suspend fun audio(caller: Caller, @PathVariable id: UUID): ByteArray = config.audio(caller, id)

    /** Se corta en cuanto pasa del límite, sin leer el resto. */
    private suspend fun Flow<DataBuffer>.bytes(limit: Int): ByteArray = fold(ByteArrayOutputStream()) { all, part ->
        try {
            if (all.size() + part.readableByteCount() > limit) throw InvalidInputException("El audio admite hasta ${limit / 1_000_000} MB.")
            all.apply { write(ByteArray(part.readableByteCount()).also(part::read)) }
        } finally { DataBufferUtils.release(part) }
    }.toByteArray()

    @GetMapping("/versions/{kind}/{id}") suspend fun versions(caller: Caller, @PathVariable kind: ConfigKind, @PathVariable id: UUID) = config.versions(caller, kind, id)
    @GetMapping("/overview") suspend fun overview(caller: Caller, @RequestParam(defaultValue = "7") days: Int) = config.overview(caller, days)
    @GetMapping("/attempts")
    suspend fun attempts(caller: Caller, @RequestParam trunkId: UUID?, @RequestParam(defaultValue = "false") failures: Boolean, @RequestParam(defaultValue = "50") limit: Int) = config.attempts(caller, trunkId, failures, limit)

    private companion object { const val MAX_AUDIO = 18_000_000 }
}

/** Mensajes del buzón de voz. */
@RestController
@RequestMapping("/api/v1/telephony/voicemails")
class VoicemailController(private val voicemails: VoicemailService) {
    @GetMapping suspend fun all(caller: Caller, @RequestParam(defaultValue = "false") pending: Boolean, @RequestParam(defaultValue = "50") limit: Int) = voicemails.all(caller, pending, limit).map(::VoicemailView)
    @GetMapping("/{id}/content", produces = ["audio/wav"]) suspend fun listen(caller: Caller, @PathVariable id: UUID, @RequestHeader headers: HttpHeaders): ResponseEntity<Flux<DataBuffer>> =
        voicemails.listen(caller, id).served(MediaType("audio", "wav"), headers)
    @PostMapping("/{id}/attention") suspend fun attend(caller: Caller, @PathVariable id: UUID, @RequestBody b: AttendVoicemailRequest) = VoicemailView(voicemails.attend(caller, id, b.note))
}

/** [available] = el audio se puede oír todavía. */
data class VoicemailView(
    val id: UUID, val institutionId: UUID?, val phone: String, val ownNumber: String, val createdAt: Instant, val seconds: Int?, val available: Boolean, val attendedAt: Instant?, val attendedBy: String?, val note: String?,
) {
    constructor(v: Voicemail) : this(v.id, v.institutionId, v.phone, v.ownNumber, v.createdAt, v.seconds, !v.deleted, v.attendedAt, v.attendedBy, v.note)
}

/** Voz sintética de Google Cloud. La clave es del servidor, no de un espacio. */
class GoogleSpeech(private val http: ProviderHttp, private val mapper: JsonMapper, private val url: String, private val key: String, private val voice: String) : SpeechMaker {
    override val ready = key.isNotBlank()

    override suspend fun speak(text: String): ByteArray {
        val body = mapOf(
            "input" to mapOf("text" to text), "voice" to mapOf("languageCode" to voice.split('-').take(2).joinToString("-"), "name" to voice),
            "audioConfig" to mapOf("audioEncoding" to "LINEAR16", "sampleRateHertz" to 16_000),
        )
        val reply = try { http.send(HttpMethod.POST, "$url/v1/text:synthesize", null, MediaType.APPLICATION_JSON, mapper.writeValueAsBytes(body), 30, mapOf("X-Goog-Api-Key" to key)) }
        catch (e: CancellationException) { throw e } catch (e: Exception) { throw unavailable() }
        if (!reply.ok) throw if (reply.passing) unavailable() else ConflictException("El servicio de voz rechazó la petición. Revisa su clave y la voz elegida.")
        return runCatching { Base64.getDecoder().decode(mapper.readTree(reply.body)["audioContent"].stringValue()) }.getOrElse { throw unavailable() }
    }

    private fun unavailable() = ConflictException("El servicio de voz no responde. Prueba en unos minutos.")
}

/** El teléfono de quien llama. */
@RestController
@RequestMapping("/api/v1/telephony/phone")
class PhoneController(private val phones: PhoneService) {
    @GetMapping suspend fun status(caller: Caller) = phones.status(caller)
    @PostMapping("/ticket") suspend fun ticket(caller: Caller) = phones.ticket(caller)
    @PostMapping("/device") @ResponseStatus(HttpStatus.CREATED) suspend fun createDevice(caller: Caller) = phones.createDevice(caller)
    @DeleteMapping @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun disconnect(caller: Caller) = phones.disconnect(caller)
}

/** Lo que pregunta el nodo de voz (telephony/scripts/cx.lua). Solo por la red privada y con la clave del nodo; Nginx no debe publicar /internal. */
@RestController
@RequestMapping("/internal/telephony", produces = [MediaType.APPLICATION_XML_VALUE])
class NodeController(private val phones: PhoneService, @Value("\${cx.telephony.node-key}") private val key: String) {
    @GetMapping("/lines/{user}")
    suspend fun line(@RequestHeader("X-Cx-Node-Key", required = false) given: String?, @PathVariable user: String): ResponseEntity<String> = answer(given) {
        phones.login(user)?.let { l ->
            "<params>${param("password", l.password)}${if (l.web) param("jsonrpc-allowed-methods", "verto") else ""}</params>" +
                "<variables>${variable("cx_tenant", l.tenantId)}${variable("cx_member", l.memberId)}${variable("user_context", "lines")}</variables>"
        }
    }

    @GetMapping("/gateways")
    suspend fun gateways(@RequestHeader("X-Cx-Node-Key", required = false) given: String?): ResponseEntity<String> = answer(given) {
        phones.gateways().joinToString("") { (trunk, secret) ->
            val p = trunk.plan
            val transport = p.transport.name.lowercase()
            """<gateway name="${gatewayName(trunk)}">""" + param("proxy", "${p.host}:${p.port};transport=$transport") + param("realm", p.domain ?: p.host) + param("from-domain", p.domain ?: p.host) +
                param("username", p.username ?: "cx") + param("password", secret.orEmpty()) + param("register", p.registers) + param("register-transport", transport) +
                param("caller-id-in-from", true) + param("ping", 15) + param("ping-max", 2) + param("ping-min", 1) + param("retry-seconds", 30) + "</gateway>"
        }
    }

    private suspend fun answer(given: String?, body: suspend () -> String?): ResponseEntity<String> {
        if (key.isBlank() || given == null || !MessageDigest.isEqual(key.encodeToByteArray(), given.encodeToByteArray())) return ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        return body()?.let { ResponseEntity.ok("<cx>$it</cx>") } ?: ResponseEntity.notFound().build()
    }

    private fun param(name: String, value: Any) = """<param name="$name" value="${escaped(value)}"/>"""
    private fun variable(name: String, value: Any) = """<variable name="$name" value="${escaped(value)}"/>"""
    private fun escaped(value: Any) = value.toString().replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
}
