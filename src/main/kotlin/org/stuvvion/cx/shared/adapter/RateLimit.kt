package org.stuvvion.cx.shared.adapter

import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/**
 * Cubo de fichas por clave: admite ráfagas de hasta [perMinute] y repone ese número cada minuto.
 * En memoria. Con varias réplicas el tope sigue siendo exacto si el proxy envía a cada persona siempre a la misma (docs/escala.md).
 */
class TokenBuckets(private val perMinute: Int, private val clock: Clock, private val maxKeys: Int = 10_000) {
    private class Bucket(val tokens: Double, val at: Long)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    /** 0 si la petición pasa; si no, los segundos que hay que esperar. */
    fun take(key: String): Long {
        val now = clock.millis()
        // Un cubo que lleva un minuto sin uso está lleno: olvidarlo no cambia nada.
        if (buckets.size >= maxKeys) buckets.values.removeIf { now - it.at >= 60_000 }
        var wait = 0L
        buckets.compute(key) { _, old ->
            val available = if (old == null) perMinute.toDouble() else minOf(perMinute.toDouble(), old.tokens + (now - old.at) * perMinute / 60_000.0)
            if (available >= 1) Bucket(available - 1, now)
            else {
                wait = kotlin.math.ceil((1 - available) * 60.0 / perMinute).toLong().coerceAtLeast(1)
                Bucket(available, now)
            }
        }
        return wait
    }
}

/** Limita las peticiones autenticadas por persona y organización. Corre después de la seguridad: sin token válido no hay nada que contar. */
@Component
class RateLimitFilter(@Value("\${cx.rate-limit.per-minute:600}") perMinute: Int, clock: Clock) : WebFilter {
    private val buckets = if (perMinute > 0) TokenBuckets(perMinute, clock) else null

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val buckets = buckets ?: return chain.filter(exchange)
        return ReactiveSecurityContextHolder.getContext()
            .mapNotNull { (it.authentication as? JwtAuthenticationToken)?.token?.let { jwt -> "${jwt.getClaimAsString("org_id")}/${jwt.subject}" } }
            .map { buckets.take(it!!) }
            .defaultIfEmpty(0L)
            .flatMap { wait -> if (wait == 0L) chain.filter(exchange) else refuse(exchange, wait) }
    }

    private fun refuse(exchange: ServerWebExchange, wait: Long): Mono<Void> {
        val response = exchange.response
        response.statusCode = HttpStatus.TOO_MANY_REQUESTS
        response.headers.contentType = MediaType.APPLICATION_JSON
        response.headers.set("Retry-After", wait.toString())
        val body = """{"code":"too_many_requests","message":"Demasiadas peticiones. Espera un momento e inténtalo de nuevo."}"""
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body.toByteArray())))
    }
}
