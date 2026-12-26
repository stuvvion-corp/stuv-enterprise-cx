package org.stuvvion.cx.shared.adapter

import java.net.URI
import java.time.Duration
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.bodyToMono
import org.stuvvion.cx.shared.domain.FileType

/** Respuesta de un proveedor. [body] puede no ser lo que se esperaba: quien la lee lo comprueba. */
class ProviderReply(val status: Int, val type: String?, val body: ByteArray) {
    val ok get() = status in 200..299
    /** Saturado o caído: la misma petición puede funcionar más tarde. */
    val passing get() = status == 429 || status >= 500
}

/** Peticiones a proveedores. Nunca sigue redirecciones: podrían llevar la clave a otro sitio. */
class ProviderHttp(builder: WebClient.Builder) {
    private val web = builder.clone().codecs { it.defaultCodecs().maxInMemorySize(FileType.MAX_BYTES + 1024) }.build()

    suspend fun send(method: HttpMethod, url: String, authorization: String?, type: MediaType? = null, body: Any? = null, seconds: Long = 15, headers: Map<String, String> = emptyMap()): ProviderReply {
        val request = web.method(method).uri(URI(url))
        authorization?.let { request.header("Authorization", it) }
        headers.forEach { (name, value) -> request.header(name, value) }
        if (type != null) request.contentType(type)
        if (body != null) request.bodyValue(body)
        return request.exchangeToMono { r -> r.bodyToMono<ByteArray>().defaultIfEmpty(ByteArray(0)).map { ProviderReply(r.statusCode().value(), r.headers().contentType().orElse(null)?.toString(), it) } }.timeout(Duration.ofSeconds(seconds)).awaitSingle()
    }
}
