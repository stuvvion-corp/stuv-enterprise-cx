package org.stuvvion.cx.support

import java.io.BufferedReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Un nodo de voz de mentira: habla el protocolo del Event Socket, apunta las órdenes y cuenta los eventos que la prueba le diga. */
object FakeNode {
    const val PASSWORD = "clave-de-prueba"
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    val port get() = server.localPort
    val orders = CopyOnWriteArrayList<String>()
    /** Nombre de la troncal en la central y si responde. */
    val gateways = ConcurrentHashMap<String, Boolean>()
    @Volatile private var client: Socket? = null

    init { thread(isDaemon = true) { while (true) server.accept().let { s -> client = s; thread(isDaemon = true) { runCatching { serve(s) } } } } }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().bufferedReader()
        send(socket, "Content-Type: auth/request\n\n")
        while (true) {
            val command = command(input) ?: return
            when {
                command.startsWith("auth ") -> send(socket, "Content-Type: command/reply\nReply-Text: ${if (command == "auth $PASSWORD") "+OK accepted" else "-ERR invalid"}\n\n")
                command.startsWith("api ") -> {
                    val body = if ("xmlstatus" in command) "<gateways>${gateways.map { (name, up) -> "<gateway><name>$name</name><pingtime>${if (up) "0.80" else "0.00"}</pingtime><state>NOREG</state><status>${if (up) "UP" else "DOWN"}</status></gateway>" }.joinToString("")}</gateways>" else "true"
                    send(socket, "Content-Type: api/response\nContent-Length: ${body.toByteArray().size}\n\n$body")
                }
                else -> { if (command.startsWith("bgapi ")) orders += command.removePrefix("bgapi "); send(socket, "Content-Type: command/reply\nReply-Text: +OK\n\n") }
            }
        }
    }

    private fun command(input: BufferedReader): String? {
        val first = input.readLine() ?: return null
        while (input.readLine().orEmpty().isNotEmpty()) Unit
        return first
    }

    private fun send(socket: Socket, text: String) = synchronized(this) { socket.getOutputStream().run { write(text.toByteArray()); flush() } }

    fun event(name: String, channel: UUID, vararg headers: Pair<String, String>) {
        val body = (listOf("Event-Name" to name, "Unique-ID" to "$channel") + headers).joinToString("") { (k, v) -> "$k: ${java.net.URLEncoder.encode(v, Charsets.UTF_8).replace("+", "%20")}\n" } + "\n"
        send(client!!, "Content-Length: ${body.toByteArray().size}\nContent-Type: text/event-plain\n\n$body")
    }

    /** Se corta la conexión, como al reiniciar el nodo. */
    fun drop() { client?.close() }

    /** Espera la primera orden que contenga todos los [parts]. */
    fun order(vararg parts: String): String = eventually("una orden con ${parts.toList()} entre $orders") { orders.firstOrNull { o -> parts.all { it in o } } }
}

fun <T : Any> eventually(what: String, read: () -> T?): T {
    repeat(150) { read()?.let { return it }; Thread.sleep(50) }
    error("No llegó: $what")
}
