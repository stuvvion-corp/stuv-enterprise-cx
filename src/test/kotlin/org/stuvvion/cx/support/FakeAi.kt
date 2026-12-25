package org.stuvvion.cx.support

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import tools.jackson.databind.JsonNode

/** Contesta como la API de Claude y como un servidor de Whisper, y recuerda lo que se le envió. */
object FakeAi {
    val asked = ConcurrentLinkedDeque<JsonNode>()
    /** Lo próximo que contesta el modelo. null = error del servidor. */
    @Volatile var answer: String? = "{}"
    @Volatile var stop = "end_turn"
    @Volatile var deaf = false
    /** Lo que se oye en cada canal: el del cliente (muestras positivas) y el de quien atiende. */
    @Volatile var customer = ""
    @Volatile var agent = ""

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/v1/messages") { x ->
            asked.add(HttpSteps.JSON.readTree(x.requestBody.readAllBytes()))
            val text = answer
            val body = if (text == null) """{"type":"error","error":{"type":"api_error","message":"x"}}""" else HttpSteps.JSON.writeValueAsString(mapOf(
                "id" to "msg_1", "type" to "message", "role" to "assistant", "model" to "claude-opus-5-6", "content" to listOf(mapOf("type" to "text", "text" to text)), "stop_reason" to stop, "stop_sequence" to null,
                "usage" to mapOf("input_tokens" to 120, "output_tokens" to 30),
            ))
            x.responseHeaders.add("Content-Type", "application/json")
            body.toByteArray().let { x.sendResponseHeaders(if (text == null) 500 else 200, it.size.toLong()); x.responseBody.use { out -> out.write(it) } }
        }
        createContext("/v1/audio/transcriptions") { x ->
            val sent = x.requestBody.readAllBytes()
            val at = String(sent, Charsets.ISO_8859_1).indexOf("data", String(sent, Charsets.ISO_8859_1).indexOf("WAVEfmt")) + 8
            val left = ByteBuffer.wrap(sent, at, 2).order(ByteOrder.LITTLE_ENDIAN).short > 0
            val body = (if (left) customer else agent).toByteArray()
            x.responseHeaders.add("Content-Type", "application/json")
            x.sendResponseHeaders(if (deaf) 503 else 200, body.size.toLong())
            x.responseBody.use { it.write(body) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    /** Cada frase: desde, hasta y texto. */
    fun segments(vararg said: Triple<Double, Double, String>, noise: String? = null): String = HttpSteps.JSON.writeValueAsString(mapOf(
        "segments" to said.map { (from, to, text) -> mapOf("start" to from, "end" to to, "text" to " $text", "no_speech_prob" to 0.01) } + listOfNotNull(noise).map { mapOf("start" to 90, "end" to 91, "text" to it, "no_speech_prob" to 0.9) },
    ))
}
