package org.stuvvion.cx.support

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Un servicio externo de mentira: guarda lo que recibe y contesta lo que diga [answer]. */
class FakeApi(private val answer: (Call) -> Answer) {
    class Call(val method: String, val path: String, val headers: Map<String, String>, val bytes: ByteArray) { val body get() = bytes.decodeToString() }
    class Answer(val status: Int, val body: ByteArray, val type: String = "application/json") { constructor(status: Int, json: String) : this(status, json.encodeToByteArray()) }

    val calls = CopyOnWriteArrayList<Call>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { x ->
            val call = Call(x.requestMethod, x.requestURI.toString(), x.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, x.requestBody.readAllBytes()).also(calls::add)
            val reply = try { answer(call) } catch (e: Exception) { e.printStackTrace(); Answer(500, "{}") }
            x.responseHeaders.add("Content-Type", reply.type)
            x.sendResponseHeaders(reply.status, if (reply.body.isEmpty()) -1 else reply.body.size.toLong())
            x.responseBody.use { it.write(reply.body) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"
}
