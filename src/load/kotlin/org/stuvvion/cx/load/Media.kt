package org.stuvvion.cx.load

import java.net.Socket
import java.net.URLDecoder
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/**
 * Llamadas con audio de verdad en el nodo de voz (telephony/) contra el carrier del laboratorio, sin CX: solo mide el nodo.
 * Cada llamada es lo que hay en producción: el tramo del cliente (PCMU), la línea de quien atiende y la grabación, con las mismas órdenes que da CX.
 * [phone] = «sip» (PCMU, sin conversión) o «web» (Opus cifrado, como un navegador).
 */
fun media(steps: List<Int>, hold: Int, phone: String): Table {
    require(phone in setOf("sip", "web")) { "phone = sip o web" }
    val table = Table("llamadas a la vez", "teléfono", "fallidas", "CPU nodo", "RAM nodo MB", "CPU carrier", "audio recibido % (nodo)", "audio recibido % (extremos)", "peor tramo %", "tramos <98 %", "grabado KB/s", "conectar p95 ms")
    val cores = option("cores", "//").split('/')
    for (step in steps) {
        // Un nodo nuevo por escalón: ninguno hereda lo que dejó el anterior.
        voice(cores[0], 8021, null).use { node ->
            voice(cores[1], 8121, "telephony/lab/carrier.xml").use { carrier ->
                node.start()
                carrier.start()
                Console(8021).use { a -> Console(8121).use { b -> if (!table.step(step, hold, phone, node, carrier, a, b)) return table } }
            }
        }
    }
    return table
}

private const val PASSWORD = "solo-laboratorio"

private fun voice(cores: String, port: Int, config: String?): GenericContainer<*> = GenericContainer(DockerImageName.parse(option("image", "stuv-cx-voice"))).withNetworkMode("host").withEnv(
    mapOf(
        "FS_ESL_PASSWORD" to PASSWORD, "FS_BIND_IP" to "127.0.0.1", "FS_PUBLIC_IP" to "127.0.0.1", "FS_ESL_PORT" to "$port", "CX_URL" to "http://127.0.0.1:9", "CX_NODE_KEY" to "sin-cx",
        // Los topes de fábrica (500 y 20) protegen el nodo; aquí se quitan para encontrar el límite real.
        "FS_MAX_SESSIONS" to "10000", "FS_CALLS_PER_SECOND" to "500",
    ),
).apply {
    pin(this, cores)
    if (config != null) withCopyFileToContainer(MountableFile.forHostPath(Path.of(config)), "/etc/voice/conf/freeswitch.xml")
}

/** Una llamada: el tramo del cliente y la línea de quien atiende, los dos vistos desde el nodo. */
private class Talk(val customer: UUID = UUID.randomUUID(), val line: UUID = UUID.randomUUID())

private fun Table.step(calls: Int, hold: Int, phone: String, node: GenericContainer<*>, carrier: GenericContainer<*>, a: Console, b: Console): Boolean {
    listOf("fsctl max_sessions 10000", "fsctl sps 500").forEach { b.api(it) }
    a.api("sofia status profile carriers").let { check("sip:" in it) { "El nodo no tiene lista la salida SIP: $it" } }
    val codec = if (phone == "web") "absolute_codec_string=opus,rtp_secure_media=true" else "absolute_codec_string=PCMU"
    val pairs = List(calls) { Talk() }
    for (pair in pairs) {
        a.order("originate {origination_uuid=${pair.line},park_after_bridge=true,hangup_after_bridge=false,ignore_early_media=true,$codec}sofia/carriers/0990000001@127.0.0.1:6060 &park()")
        a.order("originate {origination_uuid=${pair.customer},hangup_after_bridge=true,ignore_early_media=true,absolute_codec_string=PCMU}sofia/carriers/0990000001@127.0.0.1:6060 &park()")
        Thread.sleep(PACE)
    }
    // Un plazo para todas: con el nodo saturado, esperar una a una no terminaría nunca.
    val limit = System.nanoTime() + CONNECT_SECONDS * 1_000_000_000
    val connecting = pairs.mapNotNull { pair ->
        if (!a.parked(pair.line, limit) || !a.parked(pair.customer, limit)) return@mapNotNull null
        val start = System.nanoTime()
        a.order("uuid_bridge ${pair.line} ${pair.customer}")
        a.order("uuid_record ${pair.customer} start /recordings/${pair.customer}.wav")
        if (a.bridged(pair.customer, limit)) (System.nanoTime() - start) / 1000 else null
    }
    Thread.sleep(3_000)
    if (phone == "web") check(a.value(pairs.first().line, "rtp_use_codec_name") == "opus" && a.value(pairs.first().line, "rtp_secure_audio_confirmed") == "true") { "La línea no usó Opus cifrado" }
    if (connecting.isEmpty()) error("No se conectó ninguna llamada")
    val disk = recorded(node)
    val from = System.nanoTime()
    val cpu = cpuNanos(node) to cpuNanos(carrier)
    val inside = pairs.flatMap { listOf(it.line, it.customer) }.map { a.audio(it) }
    val outside = b.answered.map { b.audio(it) }
    Thread.sleep(hold * 1_000L)
    val heardInside = inside.mapNotNull { it?.share(a.audio(it.channel)) }
    val heardOutside = outside.mapNotNull { it?.share(b.audio(it.channel)) }
    val used = (cpuNanos(node) - cpu.first) to (cpuNanos(carrier) - cpu.second)
    val seconds = (System.nanoTime() - from) / 1e9
    val written = recorded(node) - disk
    val memory = memoryMegabytes(node)
    val all = heardInside + heardOutside
    check(all.isNotEmpty()) { "Ninguna llamada dio datos de audio" }
    val poor = all.count { it < GOOD }
    val failed = calls - connecting.size
    add(calls, phone, failed, used.first / 1e9 / seconds, memory, used.second / 1e9 / seconds, heardInside.average(), heardOutside.average(), all.min(), poor, written / seconds, Spread.of(connecting).p95)
    return failed == 0 && poor <= all.size / 100
}

/** Paquetes de audio recibidos por un canal hasta un momento. */
private class Audio(val channel: UUID, val at: Long, val packets: Long) {
    /** Los que llegaron desde entonces frente a los que tocaban (uno cada 20 ms), en %. Un canal que se cortó no recibió nada. */
    fun share(later: Audio?): Double = if (later == null) 0.0 else (later.packets - packets) * 100.0 / ((later.at - at) / 20e6)
}

private fun recorded(node: GenericContainer<*>): Long = node.execInContainer("du", "-sk", "/recordings").stdout.substringBefore('\t').trim().toLong()

/** Consola de un FreeSWITCH por su Event Socket. */
private class Console(port: Int) : AutoCloseable {
    private val socket = connect(port)
    private val replies = ConcurrentLinkedQueue<CompletableFuture<String>>()
    private val parked = ConcurrentHashMap<UUID, CompletableFuture<Boolean>>()
    private val bridged = ConcurrentHashMap<UUID, CompletableFuture<Boolean>>()
    val answered = ConcurrentLinkedQueue<UUID>()

    init {
        val access = CompletableFuture<String>().also(replies::add)
        thread(isDaemon = true) { runCatching { listen() } }
        check(access.get(10, TimeUnit.SECONDS).startsWith("+OK")) { "Contraseña del Event Socket rechazada" }
        ask("event plain CHANNEL_ANSWER CHANNEL_PARK CHANNEL_BRIDGE CHANNEL_HANGUP_COMPLETE")
    }

    fun api(command: String): String = ask("api $command")
    fun order(command: String) { ask("bgapi $command") }
    fun parked(channel: UUID, limit: Long) = wait(parked, channel, limit)
    fun bridged(channel: UUID, limit: Long) = wait(bridged, channel, limit)
    private fun wait(what: ConcurrentHashMap<UUID, CompletableFuture<Boolean>>, channel: UUID, limit: Long) =
        runCatching { what.computeIfAbsent(channel) { CompletableFuture() }.get((limit - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) }.getOrDefault(false)

    fun value(channel: UUID, name: String) = api("uuid_getvar $channel $name").trim()

    /** null = el canal ya no existe. */
    fun audio(channel: UUID): Audio? {
        api("uuid_set_media_stats $channel")
        return value(channel, "rtp_audio_in_media_packet_count").toLongOrNull()?.let { Audio(channel, System.nanoTime(), it) }
    }

    private fun ask(command: String): String {
        val reply = CompletableFuture<String>()
        synchronized(replies) { replies += reply; write(command) }
        return reply.get(20, TimeUnit.SECONDS)
    }

    private fun write(command: String) = socket.getOutputStream().run { write("$command\n\n".toByteArray()); flush() }

    private fun listen() {
        val input = socket.getInputStream().buffered()
        fun headers(): Map<String, String> = generateSequence { line(input).takeIf { it.isNotEmpty() } }.associate { it.substringBefore(": ") to it.substringAfter(": ", "") }
        while (true) {
            val head = headers()
            val body = head["Content-Length"]?.toInt()?.let { input.readNBytes(it).decodeToString() }.orEmpty()
            when (head["Content-Type"]) {
                "auth/request" -> write("auth $PASSWORD")
                "command/reply" -> replies.poll()?.complete(head["Reply-Text"].orEmpty())
                "api/response" -> replies.poll()?.complete(body)
                "text/event-plain" -> event(body.lineSequence().filter { ": " in it }.associate { it.substringBefore(": ") to URLDecoder.decode(it.substringAfter(": ").replace("+", "%2B"), Charsets.UTF_8) })
            }
        }
    }

    private fun event(e: Map<String, String>) {
        val id = UUID.fromString(e["Unique-ID"] ?: return)
        when (e["Event-Name"]) {
            "CHANNEL_ANSWER" -> answered += id
            "CHANNEL_PARK" -> parked.computeIfAbsent(id) { CompletableFuture() }.complete(true)
            // El evento sale con uno de los dos canales; el otro va en una cabecera.
            "CHANNEL_BRIDGE" -> listOfNotNull(id, e["Other-Leg-Unique-ID"]?.let(UUID::fromString)).forEach { c -> bridged.computeIfAbsent(c) { CompletableFuture() }.complete(true) }
            "CHANNEL_HANGUP_COMPLETE" -> {
                parked.computeIfAbsent(id) { CompletableFuture() }.complete(false)
                bridged.computeIfAbsent(id) { CompletableFuture() }.complete(false)
            }
        }
    }

    private fun line(input: java.io.InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) when (val b = input.read()) {
            -1 -> throw java.io.EOFException()
            '\n'.code -> return bytes.toString(Charsets.UTF_8)
            else -> bytes.write(b)
        }
    }

    override fun close() = socket.close()

    private companion object {
        /** El nodo tarda unos segundos en abrir su puerto. */
        fun connect(port: Int): Socket {
            repeat(60) { runCatching { return Socket("127.0.0.1", port) }; Thread.sleep(500) }
            error("El Event Socket de $port no responde. ¿Está construida la imagen? docker build -t stuv-cx-voice telephony")
        }
    }
}

/** Se pierden siempre unos pocos paquetes al conectar; por debajo de esto ya se nota. */
private const val GOOD = 98.0
private const val CONNECT_SECONDS = 20L

/** 25 llamadas nuevas por segundo, dos canales cada una. */
private const val PACE = 40L
