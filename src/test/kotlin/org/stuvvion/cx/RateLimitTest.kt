package org.stuvvion.cx

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.server.WebFilterChain
import org.stuvvion.cx.shared.adapter.RateLimitFilter
import org.stuvvion.cx.shared.adapter.TokenBuckets
import reactor.core.publisher.Mono

class RateLimitTest {
    private class Manual(var now: Instant = Instant.parse("2026-01-01T00:00:00Z")) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }

    @Test fun `each key has its own allowance that refills with time`() {
        val clock = Manual()
        val buckets = TokenBuckets(2, clock)
        assertEquals(listOf(0L, 0L, 30L), List(3) { buckets.take("a") })
        assertEquals(0L, buckets.take("b"))
        clock.now = clock.now.plusSeconds(30)
        assertEquals(listOf(0L, 30L), List(2) { buckets.take("a") })
    }

    @Test fun `the filter answers 429 with the wait, and lets anonymous requests through`() {
        val filter = RateLimitFilter(1, Manual())
        var served = 0
        val chain = WebFilterChain { Mono.fromRunnable { served++ } }
        val jwt = Jwt.withTokenValue("t").header("alg", "RS256").claim("org_id", UUID.randomUUID().toString()).subject(UUID.randomUUID().toString()).build()
        fun request(authenticated: Boolean): MockServerWebExchange {
            val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/me"))
            val call = filter.filter(exchange, chain)
            (if (authenticated) call.contextWrite(ReactiveSecurityContextHolder.withAuthentication(JwtAuthenticationToken(jwt))) else call).block()
            return exchange
        }
        request(true)
        val refused = request(true)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, refused.response.statusCode)
        assertEquals("60", refused.response.headers.getFirst("Retry-After"))
        repeat(2) { request(false) }
        assertEquals(3, served)
    }
}
