package org.stuvvion.cx.intelligence.adapter

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.withContext
import org.springframework.core.io.FileSystemResource
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.bodyToMono
import org.stuvvion.cx.intelligence.application.Heard
import org.stuvvion.cx.intelligence.application.Transcriber
import org.stuvvion.cx.intelligence.domain.Speaker
import org.stuvvion.cx.intelligence.domain.Turn
import org.stuvvion.cx.shared.application.StoredContent

/**
 * Un servidor de Whisper con la ruta /v1/audio/transcriptions: uno propio, sin que el audio salga de la red, o uno contratado.
 * Si la grabación separa al cliente (canal izquierdo) de quien atiende (derecho), se transcribe cada canal por su lado y se sabe quién dijo cada cosa.
 */
class WhisperTranscriber(builder: WebClient.Builder, url: String, private val key: String, private val model: String, private val language: String) : Transcriber {
    override val ready = url.isNotBlank()
    override val name = model
    private val web = builder.clone().baseUrl(url.trimEnd('/')).codecs { it.defaultCodecs().maxInMemorySize(16 * 1024 * 1024) }.build()

    private data class Segment(val start: Double, val end: Double, val text: String, val no_speech_prob: Double? = null)
    private data class Reply(val segments: List<Segment>? = null)

    override suspend fun transcribe(recording: StoredContent): Heard {
        val folder = withContext(Dispatchers.IO) { Files.createTempDirectory("cx-voz") }
        try {
            // Descifrada solo mientras se transcribe: la carpeta se borra al terminar.
            val audio = folder.resolve("llamada.wav")
            withContext(Dispatchers.IO) { recording.open().use { Files.copy(it, audio) } }
            val sides = withContext(Dispatchers.IO) { splitStereo(audio, folder) } ?: return Heard(listen(audio, Speaker.UNKNOWN), separated = false)
            val (customer, agent) = sides
            return Heard((listen(customer, Speaker.CUSTOMER) + listen(agent, Speaker.AGENT)).sortedBy { it.startMs }, separated = true)
        } finally {
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { folder.toFile().deleteRecursively() }
        }
    }

    private suspend fun listen(file: Path, speaker: Speaker): List<Turn> {
        val form = MultipartBodyBuilder().apply {
            part("file", FileSystemResource(file)).filename("llamada.wav")
            part("model", model)
            part("language", language)
            part("response_format", "verbose_json")
        }
        val reply = web.post().uri("/v1/audio/transcriptions").headers { if (key.isNotBlank()) it.setBearerAuth(key) }.body(BodyInserters.fromMultipartData(form.build()))
            .retrieve().bodyToMono<Reply>().timeout(Duration.ofMinutes(30)).awaitSingle()
        // En un silencio, Whisper a veces inventa una frase; él mismo avisa de que ahí no había voz.
        return checkNotNull(reply.segments) { "respuesta sin segmentos" }.filter { it.text.isNotBlank() && (it.no_speech_prob ?: 0.0) < 0.6 }
            .map { Turn(speaker, it.text.trim(), (it.start * 1000).toLong(), (it.end * 1000).toLong()) }
    }
}

/** Parte un WAV PCM de 16 bits y dos canales en dos de un canal. null = no lo es. */
internal fun splitStereo(source: Path, folder: Path): Pair<Path, Path>? {
    RandomAccessFile(source.toFile(), "r").use { file ->
        val head = ByteArray(12)
        if (file.length() < 44 || file.read(head) < 12 || String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") return null
        var format: ByteBuffer? = null
        while (file.filePointer + 8 <= file.length()) {
            val name = ByteArray(4).also(file::readFully).let { String(it, Charsets.US_ASCII) }
            val size = Integer.toUnsignedLong(Integer.reverseBytes(file.readInt()))
            if (name == "fmt ") {
                format = ByteBuffer.wrap(ByteArray(size.toInt().coerceIn(16, 64)).also(file::readFully)).order(ByteOrder.LITTLE_ENDIAN)
            } else if (name == "data") {
                val f = format ?: return null
                if (f.getShort(0).toInt() != 1 || f.getShort(2).toInt() != 2 || f.getShort(14).toInt() != 16) return null
                // Si la central no llegó a cerrar el archivo, el tamaño anotado no vale: manda lo que hay.
                val bytes = (if (size == 0L) Long.MAX_VALUE else size).coerceAtMost(file.length() - file.filePointer) / 4 * 4
                val sides = listOf("cliente.wav", "agente.wav").map(folder::resolve)
                val outs = sides.map { BufferedOutputStream(Files.newOutputStream(it), 1 shl 16) }
                try {
                    outs.forEach { it.write(monoHeader(f.getInt(4), bytes / 2)) }
                    copySides(DataInputStream(BufferedInputStream(Channels.newInputStream(file.channel), 1 shl 16)), bytes, outs[0], outs[1])
                } finally {
                    outs.forEach { it.close() }
                }
                return sides[0] to sides[1]
            } else {
                file.seek(file.filePointer + size + size % 2)
            }
        }
    }
    return null
}

private fun copySides(input: DataInputStream, bytes: Long, left: OutputStream, right: OutputStream) {
    val frame = ByteArray(4)
    repeat((bytes / 4).toInt()) {
        input.readFully(frame)
        left.write(frame, 0, 2)
        right.write(frame, 2, 2)
    }
}

private fun monoHeader(rate: Int, bytes: Long): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt((36 + bytes).toInt()).put("WAVEfmt ".toByteArray())
    .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes.toInt()).array()
