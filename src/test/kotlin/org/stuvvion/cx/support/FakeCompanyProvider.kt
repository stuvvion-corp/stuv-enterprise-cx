package org.stuvvion.cx.support

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.stuvvion.cx.shared.domain.fingerprint
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer

/** Proveedor de identidad de una empresa, con lo que CX usa de OpenID Connect. [approve] hace lo que haría la persona en su página. */
object FakeCompanyProvider {
    const val CLIENT = "cx-andino"
    const val SECRET = "clave-del-cliente"
    private val key = RSAKeyGenerator(2048).keyID("empresa").generate()
    private val other = RSAKeyGenerator(2048).keyID("empresa").generate()
    private class Grant(val challenge: String, val redirect: String, val claims: JWTClaimsSet, val forged: Boolean)
    private val grants = ConcurrentHashMap<String, Grant>()

    private val server = HttpServer.create().host("127.0.0.1").port(0).route { routes ->
        fun json(text: () -> String) = Mono.fromCallable(text)
        routes.get("/.well-known/openid-configuration") { _, r ->
            r.header("Content-Type", "application/json").sendString(json { """{"issuer":"$url","authorization_endpoint":"$url/authorize","token_endpoint":"$url/token","jwks_uri":"$url/keys"}""" })
        }
        routes.get("/keys") { _, r -> r.header("Content-Type", "application/json").sendString(json { JWKSet(key.toPublicJWK()).toString() }) }
        routes.post("/token") { q, r ->
            q.receive().aggregate().asString().flatMap { body ->
                val form = query(body)
                val grant = grants.remove(form["code"])
                val basic = "Basic " + java.util.Base64.getEncoder().encodeToString("$CLIENT:$SECRET".toByteArray())
                val ok = grant != null && q.requestHeaders()["Authorization"] == basic && form["redirect_uri"] == grant.redirect && org.stuvvion.cx.shared.domain.fingerprint(form["code_verifier"]!!) == grant.challenge
                if (!ok) r.status(400).send().then()
                else {
                    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("empresa").build(), grant.claims).apply { sign(RSASSASigner(if (grant.forged) other else key)) }.serialize()
                    r.header("Content-Type", "application/json").sendString(Mono.just("""{"access_token":"x","token_type":"Bearer","id_token":"$jwt"}""")).then()
                }
            }
        }
    }.bindNow()

    val url: String get() = "http://127.0.0.1:${server.port()}"

    fun query(text: String) = text.split('&').associate { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }

    /** Devuelve la dirección de CX a la que vuelve el navegador. */
    fun approve(address: String, email: String, subject: String = UUID.randomUUID().toString(), verified: Boolean? = true, methods: List<String> = emptyList(), nonce: String? = null, audience: String = CLIENT, forged: Boolean = false): String {
        val asked = query(URI(address).rawQuery)
        val claims = JWTClaimsSet.Builder().issuer(url).subject(subject).audience(audience).issueTime(Date()).expirationTime(Date.from(Instant.now().plusSeconds(300)))
            .claim("nonce", nonce ?: asked["nonce"]).claim("email", email).claim("amr", methods)
        verified?.let { claims.claim("email_verified", it) }
        val code = UUID.randomUUID().toString()
        grants[code] = Grant(asked["code_challenge"]!!, asked["redirect_uri"]!!, claims.build(), forged)
        return "${asked["redirect_uri"]}?code=$code&state=${asked["state"]}"
    }
}
