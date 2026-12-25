package org.stuvvion.cx.load

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Nodo de voz sin audio: habla el protocolo del Event Socket y contesta todas las llamadas al segundo de marcarlas.
 * Sirve para medir cuántas llamadas puede dirigir CX; lo que aguanta el audio lo mide el escenario `media`.
 */
class SimulatedNode(private val measures: Measures) {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "nodo-simulado").apply { isDaemon = true } }
    /** Llamadas en curso y cuándo contestaron, en nanosegundos; 0 = ya unida a quien atiende, o sin contestar. */
    private val calls = ConcurrentHashMap<UUID, Long>()
    private val files = ConcurrentHashMap<UUID, String>()
    /** Los procesos que pidieron los eventos de las llamadas. Los demás solo dan órdenes. */
    private val listeners = CopyOnWriteArrayList<Socket>()
    val address = "voz-1|127.0.0.1|${server.localPort}|ws://127.0.0.1:1|127.0.0.1:1"
    val open get() = calls.size

    init { thread(isDaemon = true) { while (true) server.accept().let { s -> thread(isDaemon = true) { runCatching { serve(s) }; listeners -= s } } } }

    fun openLine(tenant: UUID, member: UUID) = event("CHANNEL_PARK", UUID.randomUUID(), "variable_cx_role" to "line", "variable_cx_tenant" to "$tenant", "variable_cx_member" to "$member")

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().bufferedReader()
        send(socket, "Content-Type: auth/request\n\n")
        while (true) {
            val command = input.readLine() ?: return
            while (input.readLine().orEmpty().isNotEmpty()) Unit
            if (command.startsWith("api ")) {
                val body = if ("uuid_exists" in command) "true" else "<gateways></gateways>"
                send(socket, "Content-Type: api/response\nContent-Length: ${body.length}\n\n$body")
            } else {
                send(socket, "Content-Type: command/reply\nReply-Text: +OK accepted\n\n")
                if ("CHANNEL_PARK" in command) listeners += socket
                if (command.startsWith("bgapi ")) obey(command.removePrefix("bgapi "))
            }
        }
    }

    private fun obey(order: String) {
        val words = order.split(' ')
        when (words[0]) {
            "originate" -> {
                val channel = UUID.fromString(order.substringAfter("origination_uuid=").substringBefore(','))
                calls[channel] = 0
                measures.count("marcadas")
                later(300) { event("CHANNEL_PROGRESS", channel, "Call-Direction" to "outbound") }
                later(1_000) { if (calls.replace(channel, System.nanoTime()) != null) { measures.count("contestadas"); event("CHANNEL_PARK", channel, "variable_cx_out" to "true") } }
            }
            "uuid_bridge" -> calls.replace(UUID.fromString(words[2]), 0)?.takeIf { it > 0 }?.let { measures.time("contestó→conectado", (System.nanoTime() - it) / 1000) }
            "uuid_record" -> if (words[2] == "start") files[UUID.fromString(words[1])] = words[3]
            "uuid_kill" -> hangup(UUID.fromString(words[1]))
        }
    }

    private fun hangup(channel: UUID) {
        val answered = calls.remove(channel) ?: return
        if (answered > 0) measures.count("abandonadas")
        files.remove(channel)?.let { event("RECORD_STOP", channel, "Record-File-Path" to it, "variable_record_seconds" to "30") }
        event("CHANNEL_HANGUP_COMPLETE", channel, "Hangup-Cause" to "NORMAL_CLEARING")
    }

    private fun later(millis: Long, action: () -> Unit) { timer.schedule({ runCatching(action) }, millis, TimeUnit.MILLISECONDS) }

    private fun event(name: String, channel: UUID, vararg headers: Pair<String, String>) {
        val body = (listOf("Event-Name" to name, "Unique-ID" to "$channel") + headers).joinToString("") { (k, v) -> "$k: ${URLEncoder.encode(v, Charsets.UTF_8).replace("+", "%20")}\n" } + "\n"
        for (listener in listeners) runCatching { send(listener, "Content-Length: ${body.toByteArray().size}\nContent-Type: text/event-plain\n\n$body") }
    }

    private fun send(socket: Socket, text: String) = synchronized(this) { socket.getOutputStream().run { write(text.toByteArray()); flush() } }
}
