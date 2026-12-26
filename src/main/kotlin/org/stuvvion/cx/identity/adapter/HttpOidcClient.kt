package org.stuvvion.cx.identity.adapter

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.text.ParseException
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.reactor.awaitSingle
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.bodyToMono
import org.stuvvion.cx.identity.application.OidcClient
import org.stuvvion.cx.identity.application.OidcEndpoints
import org.stuvvion.cx.identity.domain.CompanyIdentity
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import reactor.netty.http.client.HttpClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Las direcciones las escribe un cliente: solo https y solo a equipos públicos, comprobado sobre la dirección a la que de verdad se conecta. [insecure]: solo desarrollo. */
@Component
class HttpOidcClient(private val mapper: JsonMapper, @Value("\${cx.sso.insecure:false}") private val insecure: Boolean) : OidcClient {
    private val log = LoggerFactory.getLogger(javaClass)
    private val web = WebClient.builder()
        .clientConnector(ReactorClientHttpConnector(HttpClient.create().responseTimeout(TIMEOUT).resolvedAddressesSelector { _, found -> if (insecure) found else found.filter { (it as? InetSocketAddress)?.address?.reachable() == true } }))
        .codecs { it.defaultCodecs().maxInMemorySize(512 * 1024) }.build()

    override suspend fun discover(issuer: String): OidcEndpoints {
        val found = json("discovery") { web.get().uri(safe("${issuer.trimEnd('/')}/.well-known/openid-configuration")).retrieve().bodyToMono<String>() }
        fun field(name: String) = found[name]?.takeIf { it.isString }?.stringValue() ?: throw unusable()
        val stated = field("issuer")
        // Otra identidad de emisor permitiría que un proveedor hable por otro.
        if (stated.trimEnd('/') != issuer.trimEnd('/')) throw InvalidInputException("El proveedor dice llamarse «${stated.take(200)}». Escribe exactamente esa dirección.")
        val methods = found["token_endpoint_auth_methods_supported"]?.toList()?.map { it.asString() }.orEmpty()
        val endpoints = OidcEndpoints(stated, field("authorization_endpoint"), field("token_endpoint"), field("jwks_uri"), secretInBody = methods.isNotEmpty() && "client_secret_basic" !in methods)
        for (address in listOf(endpoints.authorization, endpoints.token, endpoints.keys)) safe(address)
        return endpoints
    }

    override suspend fun identify(endpoints: OidcEndpoints, clientId: String, secret: String, code: String, verifier: String, redirectUri: String, nonce: String): CompanyIdentity {
        val form = BodyInserters.fromFormData("grant_type", "authorization_code").with("code", code).with("redirect_uri", redirectUri).with("code_verifier", verifier)
        if (endpoints.secretInBody) form.with("client_id", clientId).with("client_secret", secret)
        val answer = json("token") {
            web.post().uri(safe(endpoints.token)).headers { if (!endpoints.secretInBody) it.setBasicAuth(clientId.encoded(), secret.encoded()) }.body(form).retrieve().bodyToMono<String>()
        }
        val token = answer["id_token"]?.takeIf { it.isString }?.stringValue() ?: throw unusable()
        val keys = json("keys") { web.get().uri(safe(endpoints.keys)).retrieve().bodyToMono<String>() }.toString()
        val claims = try { verified(token, keys, endpoints.issuer, clientId, nonce) } catch (e: Exception) {
            if (e !is BadJOSEException && e !is JOSEException && e !is ParseException) throw e
            log.warn("company id token rejected: {}", e.javaClass.simpleName)
            throw unusable()
        }
        val verified = when (val v = claims.getClaim("email_verified")) { null -> null; is Boolean -> v; else -> v.toString() == "true" }
        return CompanyIdentity(
            claims.issuer, claims.subject, claims.text("email")?.trim()?.lowercase(), verified, claims.text("name"), claims.text("hd"),
            (claims.getClaim("amr") as? List<*>).orEmpty().filterIsInstance<String>().toSet(),
        )
    }

    private fun verified(token: String, keys: String, issuer: String, clientId: String, nonce: String): JWTClaimsSet {
        val processor = DefaultJWTProcessor<SecurityContext>()
        // Solo firmas de clave pública: con una simétrica, o sin firma, bastaría conocer el secreto del cliente para inventar identidades.
        processor.jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.Family.SIGNATURE, ImmutableJWKSet(JWKSet.parse(keys)))
        processor.jwtClaimsSetVerifier = DefaultJWTClaimsVerifier(clientId, JWTClaimsSet.Builder().issuer(issuer).claim("nonce", nonce).build(), setOf("sub", "exp", "iat"))
        val claims = processor.process(token, null)
        // Emitido para varios: tiene que decir que lo pidió este cliente.
        if (claims.audience.size > 1 && claims.text("azp") != clientId) throw BadJOSEException("azp")
        return claims
    }

    private fun JWTClaimsSet.text(name: String) = getClaim(name) as? String

    private suspend fun json(step: String, request: () -> reactor.core.publisher.Mono<String>): JsonNode = try {
        mapper.readTree(request().timeout(TIMEOUT).awaitSingle())
    } catch (e: Exception) {
        if (e is CancellationException || e is InvalidInputException) throw e
        log.warn("company identity provider failed at {}: {}", step, e.javaClass.simpleName)
        throw unusable()
    }

    private fun safe(address: String): URI {
        val uri = runCatching { URI(address) }.getOrNull()
        if (uri?.host == null || uri.userInfo != null || (uri.scheme != "https" && !(insecure && uri.scheme == "http"))) throw InvalidInputException("El proveedor usa una dirección que no es https.")
        // Una IP escrita no pasa por DNS: se comprueba aquí.
        val literal = uri.host.trim('[', ']').takeIf { ':' in it || it.all { c -> c.isDigit() || c == '.' } }
        if (!insecure && literal != null && runCatching { InetAddress.getByName(literal).reachable() }.getOrDefault(false).not()) throw InvalidInputException("El proveedor usa una dirección interna.")
        return uri
    }

    /** Fuera las redes internas, incluidas las del propio servidor y la de metadatos de la nube. */
    private fun InetAddress.reachable() = !(
        isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress || (address.size == 16 && (address[0].toInt() and 0xFE) == 0xFC) ||
            (address.size == 4 && address[0].toInt() == 100 && (address[1].toInt() and 0xC0) == 64)
        )

    private fun unusable() = ConflictException("El proveedor de tu empresa no respondió como se esperaba. Revisa la dirección y vuelve a intentarlo.")
    private fun String.encoded() = URLEncoder.encode(this, Charsets.UTF_8)

    private companion object { val TIMEOUT: Duration = Duration.ofSeconds(8) }
}
