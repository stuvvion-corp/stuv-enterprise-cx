package org.stuvvion.cx.config

import com.nimbusds.jwt.JWTParser
import java.util.UUID
import javax.crypto.spec.SecretKeySpec
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.core.userdetails.MapReactiveUserDetailsService
import org.springframework.security.core.userdetails.User
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.CorsConfigurationSource
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource
import org.stuvvion.cx.identity.adapter.ApiKeyDecoder
import org.stuvvion.cx.identity.application.ApiKeyRepository
import org.stuvvion.cx.shared.adapter.COMPANY_ISSUER
import org.stuvvion.cx.shared.adapter.companyTokenKey
import org.stuvvion.cx.shared.application.SecretBox

/**
 * Además de la cadena de métricas:
 *  - rutas /api → JWT de cliente emitido por Management (se valida con su JWKS, sin secreto compartido), por CX a quien entró con el proveedor de su empresa, o una clave de API de CX.
 *  - nodo de voz → clave propia, por la red privada.
 *  - chat web y avisos de proveedores → públicos: cada uno comprueba su propia clave o firma.
 *  - páginas web publicadas → abiertas; `PublicPageController` limita su uso.
 *  - entrada con el proveedor de la empresa → abierta; termina en un token propio de CX.
 *  - enlaces de los mensajes enviados → abiertos: el identificador del mensaje es la llave.
 *  - /intake   → clave del canal de cada institución.
 *  - resto     → solo salud; todo lo demás denegado.
 * Los permisos de CX no van en el token: los comprueba cada operación contra la base.
 */
@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    @Bean @Order(0)
    fun metricsChain(
        http: ServerHttpSecurity,
        @Value("\${cx.metrics.username:prometheus}") username: String,
        @Value("\${cx.metrics.password:}") password: String,
    ): SecurityWebFilterChain {
        val encoder = BCryptPasswordEncoder()
        val users = MapReactiveUserDetailsService(User.withUsername(username).password(encoder.encode(password.ifBlank { UUID.randomUUID().toString() })).roles("METRICS").build())
        val manager = UserDetailsRepositoryReactiveAuthenticationManager(users).apply { setPasswordEncoder(encoder) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/actuator/prometheus"))
            .csrf { it.disable() }.formLogin { it.disable() }.logout { it.disable() }
            .authenticationManager(manager).httpBasic { }
            .authorizeExchange { it.anyExchange().hasRole("METRICS") }.build()
    }

    @Bean @Order(1)
    fun apiChain(http: ServerHttpSecurity, decoder: ReactiveJwtDecoder, keys: ApiKeyRepository, @Value("\${cx.cors.allowed-origins:}") origins: List<String>): SecurityWebFilterChain {
        // Para la web del panel, que se sirve desde otro origen. Sin cookies: solo Bearer.
        val cors = CorsConfiguration().apply {
            allowedOrigins = origins.filter { it.isNotBlank() }
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf("Authorization", "Content-Type", "X-Correlation-Id")
            maxAge = 600
        }
        val source: CorsConfigurationSource = UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/api/**", cors) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/api/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .cors { it.configurationSource(source) }
            .oauth2ResourceServer { rs -> rs.jwt { it.jwtDecoder(ApiKeyDecoder(decoder, keys)) } }
            .authorizeExchange { it.pathMatchers(HttpMethod.OPTIONS).permitAll().anyExchange().authenticated() }.build()
    }

    /** Lo que pregunta el nodo de voz: `NodeController` comprueba su clave. */
    @Bean @Order(2)
    fun nodeChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.securityMatcher(ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/internal/telephony/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange { it.anyExchange().permitAll() }.build()

    /** El chat se incrusta en cualquier página y no usa cookies; las páginas permitidas las decide cada canal. Los avisos de proveedores van firmados. */
    @Bean @Order(3)
    fun channelChain(http: ServerHttpSecurity): SecurityWebFilterChain {
        val cors = CorsConfiguration().apply {
            allowedOrigins = listOf("*")
            allowedMethods = listOf("GET", "POST", "OPTIONS")
            allowedHeaders = listOf("Content-Type", "X-Chat-Token")
            maxAge = 600
        }
        val source: CorsConfigurationSource = UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/public/webchat/**", cors) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/public/webchat/**", "/webhooks/channels/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .cors { it.configurationSource(source) }
            .authorizeExchange { it.anyExchange().permitAll() }.build()
    }

    /** Entrega de archivos desde sistemas de instituciones: `IntakeApiController` comprueba la clave del canal. */
    @Bean @Order(4)
    fun intakeChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/intake/v1/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange { it.anyExchange().permitAll() }.build()

    @Bean @Order(5)
    fun publicPagesChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/", "/p/**", "/m/**", "/robots.txt", "/sitemap.xml", "/public/landing-domains", "/public/mail/callback"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange { it.pathMatchers(HttpMethod.GET).permitAll().pathMatchers(HttpMethod.POST).permitAll().anyExchange().denyAll() }.build()

    /** Entrar con el proveedor de la empresa: todavía no hay sesión. `SsoController` limita su uso. */
    @Bean @Order(6)
    fun companySignInChain(http: ServerHttpSecurity, @Value("\${cx.cors.allowed-origins:}") origins: List<String>): SecurityWebFilterChain {
        val cors = CorsConfiguration().apply {
            allowedOrigins = origins.filter { it.isNotBlank() }
            allowedMethods = listOf("POST", "OPTIONS")
            allowedHeaders = listOf("Content-Type")
            maxAge = 600
        }
        val source: CorsConfigurationSource = UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/public/sso/**", cors) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/public/sso/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .cors { it.configurationSource(source) }
            .authorizeExchange { it.anyExchange().permitAll() }.build()
    }

    /**
     * El contrato OpenAPI y Swagger UI solo existen si `API_DOCS_ENABLED=true` (springdoc responde 404 si no); aquí solo se deja de
     * bloquearlos para que esa opción funcione en desarrollo y staging. En producción sigue desactivado por defecto.
     */
    @Bean @Order(7)
    fun defaultChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange {
                it.pathMatchers("/actuator/health", "/actuator/health/**").permitAll()
                    .pathMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**", "/webjars/**").permitAll()
                    .anyExchange().denyAll()
            }.build()

    /**
     * Valida firma (JWKS de Management), caducidad e issuer; exige `org_id` y `sub` UUID y `role`. No acepta tokens de administradores ni de cuentas de servicio (issuer distinto).
     * Los que emite CX se validan con su propia clave: el emisor que declara el token solo decide con cuál se comprueba.
     */
    @Bean
    fun tenantJwtDecoder(@Value("\${cx.security.jwks-uri}") jwksUri: String, @Value("\${cx.security.tenant-issuer:stuvvion-management-tenant}") issuer: String, box: SecretBox): ReactiveJwtDecoder {
        val management = NimbusReactiveJwtDecoder.withJwkSetUri(jwksUri).build().apply { setJwtValidator(validator(issuer) { true }) }
        if (!box.ready) return management
        val company = NimbusReactiveJwtDecoder.withSecretKey(SecretKeySpec(companyTokenKey(box), "HmacSHA256")).macAlgorithm(MacAlgorithm.HS256).build().apply { setJwtValidator(validator(COMPANY_ISSUER) { isUuid(it.getClaimAsString("sid")) }) }
        return ReactiveJwtDecoder { token -> if (runCatching { JWTParser.parse(token).jwtClaimsSet.issuer }.getOrNull() == COMPANY_ISSUER) company.decode(token) else management.decode(token) }
    }

    private fun validator(issuer: String, more: (Jwt) -> Boolean): OAuth2TokenValidator<Jwt> {
        val claims = OAuth2TokenValidator<Jwt> { jwt ->
            val ok = isUuid(jwt.getClaimAsString("org_id")) && isUuid(jwt.subject) && !jwt.getClaimAsString("role").isNullOrBlank() && more(jwt)
            if (ok) OAuth2TokenValidatorResult.success() else OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", "missing organization or role", null))
        }
        return DelegatingOAuth2TokenValidator(JwtValidators.createDefaultWithIssuer(issuer), claims)
    }

    private fun isUuid(value: String?) = value != null && runCatching { UUID.fromString(value) }.isSuccess
}
