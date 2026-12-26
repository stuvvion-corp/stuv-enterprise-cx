package org.stuvvion.cx.shared.adapter

import java.nio.charset.StandardCharsets
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.stuvvion.cx.shared.domain.InvalidInputException
import reactor.core.publisher.Flux

/** El cuerpo entero en memoria, con tope. */
suspend fun Flux<DataBuffer>.joined(max: Int): ByteArray = try {
    DataBufferUtils.join(this, max).awaitSingleOrNull()?.let { buffer -> try { ByteArray(buffer.readableByteCount()).also(buffer::read) } finally { DataBufferUtils.release(buffer) } } ?: ByteArray(0)
} catch (_: DataBufferLimitException) { throw InvalidInputException("El archivo es demasiado grande.") }

/** Siempre como descarga: nada que haya enviado un desconocido se abre dentro de CX. */
fun attachment(name: String, contentType: String, bytes: ByteArray): ResponseEntity<ByteArray> = ResponseEntity.ok().contentType(MediaType.parseMediaType(contentType)).cacheControl(CacheControl.noStore())
    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).header("X-Content-Type-Options", "nosniff").body(bytes)
