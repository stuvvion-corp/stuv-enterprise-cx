package org.stuvvion.cx.load

import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.delay
import org.stuvvion.cx.load.Center.Companion.CC
import tools.jackson.databind.JsonNode

/**
 * Una persona atendiendo, con las mismas peticiones y la misma frecuencia que la aplicación: 5 s entre consultas, 2 s con el teléfono conectado.
 * Las conversaciones ([TALK]) y el registro ([WRAP]) son más cortos que en la vida real: cada persona da más trabajo al servidor del que daría en producción.
 */
class Agent(private val session: Session, private val center: Center, private val measures: Measures, phone: Boolean) {
    private val pause = if (phone) 2_000L else 5_000L

    suspend fun work() {
        // Entran poco a poco: si todas empezaran a la vez, las llamadas terminarían en oleadas.
        delay(Random.nextLong(ARRIVAL))
        var desk = session.call("estado", "PUT", "$CC/desk/state", mapOf("state" to "AVAILABLE")).body
        while (true) {
            val call = desk.path("work").path("interaction")
            desk = when (if (call.isObject) call.id("status") else null) {
                "OFFERED" -> { open(); wait(REVIEW); step("aceptar", "POST", "$CC/desk/calls/${call.id()}/start") }
                "ACTIVE" -> { wait(TALK); step("colgar", "POST", "$CC/desk/calls/${call.id()}/end") }
                "WRAP_UP" -> { wait(WRAP); close(call.id()) }
                else -> { delay(pause); sync() }
            } ?: sync().also { if (it.path("state").asString("") == "OFFLINE") back() }
        }
    }

    private suspend fun open() { session.call("ficha de la llamada", "GET", "$CC/desk/work") }
    private suspend fun back() { measures.count("fuera de línea"); session.call("estado", "PUT", "$CC/desk/state", mapOf("state" to "AVAILABLE")) }

    /** Mientras habla o registra, el escritorio sigue consultando. */
    private suspend fun wait(span: LongRange) {
        val until = System.nanoTime() + span.random() * 1_000_000
        while (true) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            delay(minOf(left, pause))
            if (left > pause) sync()
        }
    }

    private suspend fun sync(): JsonNode = session.call("consulta", "POST", "$CC/desk/sync").body

    /** null = la llamada ya no está en ese punto (colgó la otra parte): se vuelve a consultar. */
    private suspend fun step(name: String, method: String, path: String, body: Any? = null): JsonNode? = session.call(name, method, path, body).takeIf { it.status == 200 }?.body

    private suspend fun close(id: String): JsonNode? =
        step("tipificar", "POST", "$CC/desk/calls/$id/close", mapOf("dispositionId" to center.dispositions[Center.CLOSINGS.random()], "notes" to "Prueba de carga"))?.also { measures.count("cerradas") }

    companion object {
        const val ARRIVAL = 30_000L
        val REVIEW = 2_000L..6_000L
        val TALK = 20_000L..40_000L
        val WRAP = 5_000L..15_000L
    }
}

/** Quien supervisa mira la pantalla en vivo, que se renueva cada 5 s. */
suspend fun supervise(session: Session) {
    delay(Random.nextLong(5_000))
    while (true) { session.call("en vivo", "GET", "$CC/live"); delay(5_000) }
}
