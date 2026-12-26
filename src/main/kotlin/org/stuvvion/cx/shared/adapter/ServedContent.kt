package org.stuvvion.cx.shared.adapter

import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.stuvvion.cx.shared.application.StoredContent
import reactor.core.publisher.Flux
import reactor.core.scheduler.Schedulers

/** Entrega el archivo entero o la parte pedida (`Range`), que es como un reproductor salta a otro momento de la grabación. Lee y descifra fuera de los hilos que atienden la red. */
fun StoredContent.served(type: MediaType, request: HttpHeaders): ResponseEntity<Flux<DataBuffer>> {
    val asked = try { request.range.singleOrNull() } catch (_: IllegalArgumentException) { null }
    val from = asked?.getRangeStart(size) ?: 0
    val to = asked?.getRangeEnd(size) ?: (size - 1)
    if (asked != null && (from >= size || to < from)) return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).header(HttpHeaders.CONTENT_RANGE, "bytes */$size").build()
    val length = to - from + 1
    val body = DataBufferUtils.takeUntilByteCount(DataBufferUtils.readInputStream({ open().apply { skipNBytes(from) } }, DefaultDataBufferFactory.sharedInstance, 65_536), length).subscribeOn(Schedulers.boundedElastic())
    val answer = if (asked == null) ResponseEntity.ok() else ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).header(HttpHeaders.CONTENT_RANGE, "bytes $from-$to/$size")
    return answer.contentType(type).contentLength(length).cacheControl(CacheControl.noStore()).header(HttpHeaders.ACCEPT_RANGES, "bytes").body(body)
}
