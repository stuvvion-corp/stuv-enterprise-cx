package org.stuvvion.cx.support

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer

/** [session]: cada aparato donde entró. La misma persona con otra es otro aparato. */
data class Person(val organization: UUID, val email: String, val role: String = "MEMBER", val verified: Boolean = true, val id: UUID = UUID.randomUUID(), val session: UUID = UUID.randomUUID())

/**
 * Imita el contrato de Management: JWKS, tokens de cliente RS256 y GET /api/v1/tenant/me.
 * Solo escucha en este equipo, salvo que `management.host` y `management.port` digan otra cosa (para un CX en contenedor).
 */
object FakeManagement {
    private val key = RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate()
    private val people = ConcurrentHashMap<String, Person>()

    private val server = HttpServer.create().host(System.getProperty("management.host", "127.0.0.1")).port(Integer.getInteger("management.port", 0)).route { routes ->
        routes.get("/.well-known/jwks.json") { _, response ->
            response.header("Content-Type", "application/json").sendString(Mono.just(JWKSet(key.toPublicJWK()).toString()))
        }
        routes.get("/api/v1/tenant/me") { request, response ->
            val p = people[request.requestHeaders().get("Authorization").orEmpty().removePrefix("Bearer ")]
            if (p == null) response.status(401).send()
            else response.header("Content-Type", "application/json").sendString(
                Mono.just(
                    """{"userId":"${p.id}","email":"${p.email}","displayName":"${p.email.substringBefore('@')}","role":"${p.role}","emailVerified":${p.verified},
                       "organizationId":"${p.organization}","organizationSlug":"org","organizationName":"Contact Center Andino","lastLoginAt":null}""",
                ),
            )
        }
    }.bindNow()

    val url: String = "http://127.0.0.1:${server.port()}"

    fun token(person: Person, issuer: String = "stuvvion-management-tenant", expires: Instant = Instant.now().plusSeconds(600)): String {
        val claims = JWTClaimsSet.Builder().issuer(issuer).subject(person.id.toString()).expirationTime(Date.from(expires))
            .claim("org_id", person.organization.toString()).claim("role", person.role).claim("sid", person.session.toString()).build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(), claims).apply { sign(RSASSASigner(key)) }.serialize()
        people[jwt] = person
        return jwt
    }
}
