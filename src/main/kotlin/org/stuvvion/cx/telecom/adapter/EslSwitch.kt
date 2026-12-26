package org.stuvvion.cx.telecom.adapter

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.reactive.TransactionSynchronization
import org.springframework.transaction.reactive.TransactionSynchronizationManager
import org.stuvvion.cx.telecom.api.MonitorMode
import org.stuvvion.cx.telecom.application.Order
import org.stuvvion.cx.telecom.application.SwitchEvent
import org.stuvvion.cx.telecom.application.VoiceNode
import org.stuvvion.cx.telecom.application.VoiceSwitch
import reactor.core.publisher.Mono

/** nombre|servidor|puerto|dirección web|dirección SIP; las dos últimas pueden ir vacías. */
data class NodeAddress(val name: String, val host: String, val port: Int, val webUrl: String?, val deviceAddress: String?) {
    companion object {
        fun parse(text: String): NodeAddress {
            val parts = text.trim().split('|')
            require(parts.size == 5 && parts[0].matches(Regex("[a-z0-9-]{1,30}")) && parts[1].isNotBlank()) { "CX_TELEPHONY_NODES: cada nodo es nombre|servidor|puerto|web|sip" }
            return NodeAddress(parts[0], parts[1], parts[2].toInt(), parts[3].ifBlank { null }, parts[4].ifBlank { null })
        }
    }
}

/** Mensaje del Event Socket: cabeceras y, si lo hay, cuerpo. */
internal class EslFrame(val headers: Map<String, String>, val body: String) {
    val type get() = headers["Content-Type"].orEmpty()

    companion object {
        /** null = se cerró la conexión. */
        fun read(input: InputStream): EslFrame? {
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = line(input) ?: return null
                if (line.isNotEmpty()) headers.put(line) else if (headers.isNotEmpty()) break
            }
            val size = headers["Content-Length"]?.toInt() ?: 0
            val body = input.readNBytes(size)
            if (body.size < size) return null
            return EslFrame(headers, body.decodeToString())
        }

        /** El cuerpo de un evento es otra lista de cabeceras, que puede llevar a su vez un cuerpo. */
        fun event(body: String): EslFrame {
            val headers = mutableMapOf<String, String>()
            body.substringBefore("\n\n").lines().forEach { headers.put(it) }
            return EslFrame(headers, body.substringAfter("\n\n", ""))
        }

        private fun MutableMap<String, String>.put(line: String) {
            val cut = line.indexOf(": ")
            if (cut > 0) put(line.substring(0, cut), decoded(line.substring(cut + 2)))
        }
        private fun decoded(text: String) = if ('%' !in text) text else runCatching { URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(text)

        private fun line(input: InputStream): String? {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) when (val b = input.read()) {
                -1 -> return null
                '\n'.code -> return bytes.toString(Charsets.UTF_8).trimEnd('\r')
                else -> bytes.write(b)
            }
        }
    }
}

/**
 * Habla con los nodos FreeSWITCH por su Event Socket: órdenes en una dirección, eventos en la otra. El audio no pasa por aquí.
 * La lectura es bloqueante, en un hilo por nodo; los eventos de un mismo canal se atienden en orden.
 */
class EslSwitch(addresses: List<NodeAddress>, private val password: String, private val recordings: String, private val music: String, private val clock: Clock) : VoiceSwitch {
    private val log = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val links = addresses.map { Link(it) }
    private val lanes = List(LANES) { Channel<SwitchEvent>(Channel.UNLIMITED) }

    @Volatile private var listens = true

    /** [listens] = false: solo da órdenes. Lo que pasa en el nodo lo atiende otro proceso; aquí llega únicamente que una orden no se pudo dar. */
    fun start(listens: Boolean = true, handler: suspend (SwitchEvent) -> Unit) {
        this.listens = listens
        for (lane in lanes) scope.launch { for (event in lane) handle(event, handler) }
        links.forEach { link -> scope.launch { link.run() } }
    }

    fun stop() {
        scope.cancel()
        links.forEach { it.close() }
    }

    /** Un choque entre transacciones se resuelve repitiendo: aplicar dos veces un evento no cambia nada. */
    private suspend fun handle(event: SwitchEvent, handler: suspend (SwitchEvent) -> Unit) {
        repeat(ATTEMPTS) { attempt ->
            try {
                return handler(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Solo el tipo: el mensaje podría llevar teléfonos.
                log.warn("voice event {} failed (attempt {}): {}", event.javaClass.simpleName, attempt + 1, e.javaClass.name)
                delay(100L shl attempt)
            }
        }
    }

    private fun emit(event: SwitchEvent) {
        val key: Any = when (event) {
            is SwitchEvent.Online -> event.node
            is SwitchEvent.LineOpened -> event.channel
            is SwitchEvent.Arrived -> event.channel
            is SwitchEvent.Chose -> event.channel
            is SwitchEvent.Ringing -> event.channel
            is SwitchEvent.Answered -> event.channel
            is SwitchEvent.HungUp -> event.channel
            is SwitchEvent.Machine -> event.channel
            is SwitchEvent.Recorded -> event.file
            is SwitchEvent.TrunkState -> event.trunkId
        }
        lanes[Math.floorMod(key.hashCode(), LANES)].trySend(event)
    }

    // ---- VoiceSwitch ----
    override fun nodes(): List<VoiceNode> = links.map { VoiceNode(it.address.name, it.up, it.since, it.address.webUrl, it.address.deviceAddress) }

    override suspend fun order(node: String, order: Order) {
        val link = links.find { it.address.name == node } ?: return refused(order)
        val manager = TransactionSynchronizationManager.forCurrentTransaction().onErrorResume(NoTransactionException::class.java) { Mono.empty() }.awaitSingleOrNull()
        if (manager == null || !manager.isSynchronizationActive) return deliver(link, order)
        manager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit(): Mono<Void> = mono { deliver(link, order) }.then()
        })
    }

    private suspend fun deliver(link: Link, order: Order) {
        val sent = try { link.send(command(order)) != null } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
        if (!sent) refused(order)
    }

    /** Marcar sin nodo es una llamada fallida; lo demás lo cierra el repaso periódico. */
    private fun refused(order: Order) { if (order is Order.Dial) emit(SwitchEvent.HungUp(order.channel, "NETWORK_OUT_OF_ORDER", null, failed = true)) }

    override suspend fun exists(node: String, channel: UUID): Boolean? =
        withTimeoutOrNull(ANSWER_MILLIS) { links.find { it.address.name == node }?.send("api uuid_exists $channel")?.await() }?.trim()?.let { it == "true" }

    /** Donde hay tonos, las acciones se separan con ^ y no con comas, que forman parte del tono. Todos los datos son UUID, teléfonos normalizados o dígitos ya comprobados: nada de lo que escribe una persona llega sin filtrar. */
    private fun command(order: Order): String = when (order) {
        is Order.Dial -> "bgapi originate {origination_uuid=${order.channel},cx_out=true,RECORD_STEREO=true,hangup_after_bridge=true,ignore_early_media=true,originate_timeout=${order.timeout.seconds}," +
            (if (order.secure) "rtp_secure_media=mandatory," else "") + (if (order.detectMachines) "execute_on_answer=avmd_start," else "") + "origination_caller_id_number=${order.callerId},origination_caller_id_name=${order.callerId}}sofia/gateway/${order.gateway}/${order.number} &park()\nJob-UUID: ${order.channel}"
        is Order.Ringback -> "bgapi uuid_broadcast ${order.line} tone_stream://%(1200,4600,425);loops=-1 aleg"
        is Order.Connect -> "bgapi uuid_bridge ${order.line} ${order.channel}\nJob-UUID: ${order.channel}"
        // Un segundo después: antes, el tramo que se mueve todavía está en la conversación anterior y la central lo colgaría con ella.
        is Order.Consult -> "bgapi uuid_transfer ${order.channel} 'm:^:answer:^endless_playback:$music' inline" + THEN + "bgapi sched_api +1 none uuid_bridge ${order.line} ${order.helper}"
        is Order.Join -> "bgapi uuid_bridge ${order.line} ${order.channel}" + THEN + "bgapi sched_api +1 none uuid_transfer ${order.helper} 'three_way:${order.channel},park:' inline"
        is Order.TakeMessage -> "bgapi uuid_transfer ${order.channel} 'm:^:answer:^sleep:300^playback:$recordings/${order.greeting}^playback:tone_stream://%(400,100,800)^" +
            "record:$recordings/${order.file} ${order.seconds} 100 $SILENCE^hangup:NORMAL_CLEARING' inline"
        is Order.Music -> "bgapi uuid_transfer ${order.channel} 'm:^:answer:^set:RECORD_STEREO=true^endless_playback:$music' inline"
        is Order.Menu -> "bgapi uuid_transfer ${order.channel} 'm:^:answer:^set:cx_step=${order.step}^set:cx_key=^sleep:300^" + (
            if (order.keys.isEmpty()) "playback:$recordings/${order.file}"
            else "play_and_get_digits:1 1 ${order.attempts} ${order.seconds * 1000} none $recordings/${order.file} silence_stream://250 cx_key [${order.keys.joinToString("")}]"
        ) + "^park:' inline"
        is Order.Announce -> "bgapi uuid_transfer ${order.channel} 'm:^:answer:^sleep:300^playback:$recordings/${order.file}^hangup:NORMAL_CLEARING' inline"
        is Order.Hangup -> "bgapi uuid_kill ${order.channel} ${if (order.refuse) "NORMAL_TEMPORARY_FAILURE" else "NORMAL_CLEARING"}"
        is Order.Record -> "bgapi uuid_record ${order.channel} start $recordings/${order.file}"
        is Order.PauseRecording -> "bgapi uuid_record ${order.channel} ${if (order.paused) "mask" else "unmask"} $recordings/${order.file}"
        is Order.StopRecording -> "bgapi uuid_record ${order.channel} stop $recordings/${order.file}"
        is Order.Digits -> "bgapi uuid_send_dtmf ${order.channel} ${order.digits}"
        is Order.Spy -> "bgapi uuid_transfer ${order.line} '" + when (order.mode) {
            MonitorMode.LISTEN -> "eavesdrop:${order.channel},park:"
            // El canal vigilado es el del cliente; «bleg» es quien habla con él: la persona que atiende.
            MonitorMode.WHISPER -> "set:eavesdrop_whisper_aleg=true,eavesdrop:${order.channel},park:"
            MonitorMode.BARGE -> "three_way:${order.channel},park:"
        } + "' inline"
        is Order.Rest -> "bgapi uuid_transfer ${order.line} park: inline"
        is Order.TestTone -> "bgapi uuid_transfer ${order.channel} 'm:^:playback:tone_stream://%(800,400,600);loops=3^hangup:NORMAL_CLEARING' inline"
        is Order.ReloadTrunks -> "bgapi " + if (order.dropped.isEmpty()) "sofia profile carriers rescan" else "sofia profile carriers killgw ${order.dropped.single()}"
    }

    // ---- conexión ----
    private inner class Link(val address: NodeAddress) {
        @Volatile var up = false
            private set
        @Volatile var since: Instant? = clock.instant()
            private set
        @Volatile private var socket: Socket? = null
        private val waiting = ConcurrentLinkedQueue<CompletableDeferred<String>>()
        private val trunks = ConcurrentHashMap<UUID, Boolean>()

        suspend fun run() {
            while (scope.isActive) {
                try {
                    Socket().use { s ->
                        withContext(Dispatchers.IO) { s.connect(InetSocketAddress(address.host, address.port), CONNECT_MILLIS) }
                        s.tcpNoDelay = true
                        s.keepAlive = true
                        // El nodo envía un latido cada 20 s: si no llega nada en un minuto, la conexión está muerta aunque no se haya cerrado.
                        s.soTimeout = 60_000
                        socket = s
                        listen(BufferedInputStream(s.getInputStream()))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (up) log.warn("voice node {} lost: {}", address.name, e.javaClass.simpleName)
                }
                socket = null
                if (up) { up = false; since = clock.instant() }
                while (true) (waiting.poll() ?: break).completeExceptionally(EOFException())
                delay(RETRY_MILLIS)
            }
        }

        private suspend fun listen(input: InputStream) {
            var watch: kotlinx.coroutines.Job? = null
            try {
                while (true) {
                    val frame = runInterruptible(Dispatchers.IO) { EslFrame.read(input) } ?: throw EOFException()
                    when (frame.type) {
                        "auth/request" -> { write("auth $password"); }
                        "command/reply" -> if (up) waiting.poll()?.complete(frame.headers["Reply-Text"].orEmpty()) else {
                            if (frame.headers["Reply-Text"]?.startsWith("+OK") != true) throw IllegalStateException("access refused")
                            up = true
                            since = clock.instant()
                            log.info("voice node {} connected", address.name)
                            if (!listens) { send("event plain HEARTBEAT"); continue }
                            send("event plain CHANNEL_PARK CHANNEL_PROGRESS CHANNEL_PROGRESS_MEDIA CHANNEL_HANGUP_COMPLETE RECORD_STOP BACKGROUND_JOB HEARTBEAT CUSTOM avmd::beep")
                            trunks.clear()
                            emit(SwitchEvent.Online(address.name))
                            watch = scope.launch { watchTrunks() }
                        }
                        "api/response" -> waiting.poll()?.complete(frame.body)
                        "text/event-plain" -> translate(EslFrame.event(frame.body))
                        "text/disconnect-notice" -> throw EOFException()
                        "text/rude-rejection" -> throw IllegalStateException("access refused")
                    }
                }
            } finally {
                watch?.cancel()
            }
        }

        /** El nodo pregunta a cada carrier (SIP OPTIONS) si sigue ahí; aquí se lee lo que averiguó. */
        private suspend fun watchTrunks() {
            while (true) {
                val xml = withTimeoutOrNull(ANSWER_MILLIS) { send("api sofia xmlstatus gateway")?.await() }.orEmpty()
                for (g in GATEWAY.findAll(xml)) {
                    val (name, answered, state, status) = g.destructured
                    val trunk = uuid(name.substringBefore('.')) ?: continue
                    val up = status == "UP" && (state == "REGED" || state == "NOREG")
                    // El nodo da por buena una troncal nueva antes de preguntarle: todavía no se sabe.
                    if (up && answered.toDoubleOrNull() == 0.0) continue
                    if (trunks.put(trunk, up) != up) emit(SwitchEvent.TrunkState(address.name, trunk, up))
                }
                delay(TRUNKS_MILLIS)
            }
        }

        suspend fun send(command: String): CompletableDeferred<String>? {
            if (!up) return null
            val reply = CompletableDeferred<String>()
            if (THEN in command) { send(command.substringBefore(THEN)); return send(command.substringAfter(THEN)) }
            withContext(Dispatchers.IO) { synchronized(waiting) { waiting += reply; write(command) } }
            // Quitar una troncal y volver a leerlas son dos órdenes en la central.
            if (" killgw " in command) return send("bgapi sofia profile carriers rescan")
            return reply
        }

        private fun write(command: String) { (socket ?: throw EOFException()).getOutputStream().run { write("$command\n\n".encodeToByteArray()); flush() } }

        fun close() { runCatching { socket?.close() } }

        private fun translate(e: EslFrame) {
            val h = e.headers
            val channel = uuid(h["Unique-ID"] ?: h["Job-UUID"]) ?: return
            when (h["Event-Name"]) {
                "CHANNEL_PARK" -> when {
                    h["variable_cx_role"] == "line" -> emit(SwitchEvent.LineOpened(address.name, channel, uuid(h["variable_cx_tenant"]) ?: return, uuid(h["variable_cx_member"]) ?: return))
                    h["variable_cx_out"] == "true" -> emit(SwitchEvent.Answered(channel))
                    h["variable_cx_role"] == "customer" && h["variable_cx_step"] != null -> emit(SwitchEvent.Chose(channel, h["variable_cx_step"]?.toIntOrNull() ?: return, h["variable_cx_key"]?.takeIf { it.isNotBlank() }))
                    h["variable_cx_role"] == "customer" ->
                        emit(SwitchEvent.Arrived(address.name, channel, h["Caller-Destination-Number"].orEmpty(), h["Caller-Caller-ID-Number"], h["variable_sip_network_ip"] ?: h["Caller-Network-Addr"].orEmpty(),
                            h["variable_sip_via_protocol"] == "tls", h["variable_rtp_has_crypto"] != null))
                }
                "CHANNEL_PROGRESS", "CHANNEL_PROGRESS_MEDIA" -> if (h["Call-Direction"] == "outbound") emit(SwitchEvent.Ringing(channel))
                "CHANNEL_HANGUP_COMPLETE" -> emit(SwitchEvent.HungUp(channel, h["Hangup-Cause"] ?: "UNKNOWN", h["variable_sip_term_status"]?.toIntOrNull()))
                "RECORD_STOP" -> h["Record-File-Path"]?.removePrefix("$recordings/")?.let { emit(SwitchEvent.Recorded(channel, it, spoken(h))) }
                "CUSTOM" -> if (h["Event-Subclass"] == "avmd::beep") emit(SwitchEvent.Machine(channel))
                "BACKGROUND_JOB" -> if (e.body.startsWith("-ERR")) scope.launch {
                    // Casi siempre llega también el fin del canal, con más detalle: se le da ventaja.
                    delay(1_500)
                    emit(SwitchEvent.HungUp(channel, e.body.removePrefix("-ERR").trim().substringBefore(' ').ifEmpty { "UNKNOWN" }, null, failed = true))
                }
            }
        }
    }

    private companion object {
        const val LANES = 32
        /** Segundos callado con los que se da por terminado un mensaje del buzón. */
        const val SILENCE = 5
        /** Lo que dura lo dicho: el silencio con que terminó no cuenta. */
        fun spoken(h: Map<String, String>): Int = ((h["variable_record_seconds"]?.toIntOrNull() ?: 0) - if (h["variable_silence_hits_exhausted"] == "true") SILENCE else 0).coerceAtLeast(0)
        /** Separa dos órdenes que van una detrás de otra. */
        const val THEN = "\u0000"
        const val ATTEMPTS = 5
        const val CONNECT_MILLIS = 3_000
        const val RETRY_MILLIS = 2_000L
        const val ANSWER_MILLIS = 5_000L
        const val TRUNKS_MILLIS = 5_000L
        val GATEWAY = Regex("<name>([^<]+)</name>.*?<pingtime>([^<]+)</pingtime>.*?<state>([^<]+)</state>\\s*<status>([^<]+)</status>", RegexOption.DOT_MATCHES_ALL)
        fun uuid(text: String?): UUID? = text?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    }
}
