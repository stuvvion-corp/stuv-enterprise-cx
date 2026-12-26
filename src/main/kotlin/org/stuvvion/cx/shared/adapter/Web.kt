package org.stuvvion.cx.shared.adapter

import java.net.InetSocketAddress
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.MethodParameter
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.reactive.BindingContext
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.IdentityUnavailableException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.SecondStepRequiredException
import org.stuvvion.cx.shared.domain.Session
import org.stuvvion.cx.shared.domain.SessionEndedException
import org.stuvvion.cx.shared.domain.TooManyRequestsException
import org.stuvvion.cx.shared.domain.WorkspaceUnavailableException
import org.stuvvion.cx.shared.domain.fingerprint
import reactor.core.publisher.Mono

data class ErrorResponse(val code: String, val message: String)

/** Los errores inesperados devuelven un mensaje genérico y se registran solo por tipo, sin datos personales. */
@RestControllerAdvice
class ApiExceptionHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun reply(status: HttpStatusCode, code: String, message: String) = ResponseEntity.status(status).body(ErrorResponse(code, message))

    @ExceptionHandler(CxException::class)
    fun business(e: CxException) = when (e) {
        is NotFoundException -> reply(HttpStatus.NOT_FOUND, "not_found", e.message!!)
        is ConflictException -> reply(HttpStatus.CONFLICT, "conflict", e.message!!)
        is InvalidInputException -> reply(HttpStatus.BAD_REQUEST, "invalid_input", e.message!!)
        is ForbiddenOperationException -> reply(HttpStatus.FORBIDDEN, "forbidden", e.message!!)
        is TooManyRequestsException -> reply(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", e.message!!)
        is WorkspaceUnavailableException -> reply(HttpStatus.SERVICE_UNAVAILABLE, "workspace_unavailable", e.message!!)
        is SecondStepRequiredException -> reply(HttpStatus.FORBIDDEN, if (e.enrolled) "mfa_required" else "mfa_enrollment_required", e.message!!)
        is SessionEndedException -> reply(HttpStatus.UNAUTHORIZED, "session_ended", e.message!!)
        is IdentityUnavailableException -> reply(HttpStatus.BAD_GATEWAY, "identity_unavailable", e.message!!)
    }

    /** Dos peticiones a la vez pueden pasar la comprobación previa; la restricción de la base decide. */
    @ExceptionHandler(DataIntegrityViolationException::class)
    fun integrity(e: DataIntegrityViolationException) = reply(HttpStatus.CONFLICT, "conflict", "Ya existe un registro igual o este dato está en uso.")

    @ExceptionHandler(ResponseStatusException::class)
    fun http(e: ResponseStatusException) = reply(e.statusCode, HttpStatus.resolve(e.statusCode.value())?.name?.lowercase() ?: "http_error", "La solicitud no es válida.")

    @ExceptionHandler(Exception::class)
    fun other(e: Exception): ResponseEntity<ErrorResponse> {
        log.error("unhandled {}", e.javaClass.name)
        return reply(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Ocurrió un error inesperado.")
    }
}

/** Emisor de los tokens que da CX a quien entra con el proveedor de su empresa. */
const val COMPANY_ISSUER = "stuv-enterprise-cx"
/** La clave con la que se firman, derivada de la del servidor. */
fun companyTokenKey(box: SecretBox): ByteArray = box.sign("company-session-token").encodeToByteArray()

/** Dirección de quien llama. Detrás de un proxy, la cabecera que este escribe siempre; sin configurarla, la de la conexión. */
@Component
class ClientAddress(@Value("\${cx.public.client-ip-header:}") private val header: String) {
    fun of(exchange: ServerWebExchange): String? = of(exchange.request.headers, exchange.request.remoteAddress)
    fun of(headers: HttpHeaders, connection: InetSocketAddress?): String? =
        if (header.isNotBlank()) headers.getFirst(header)?.trim()?.take(64) else connection?.address?.hostAddress?.substringBefore('%')
}

/** Quién llama y desde dónde. Lleva siempre sesión: sin ella pasaría por un proceso interno, al que no se le piden ni el segundo paso ni las reglas de acceso. */
fun Jwt.toCaller(correlationId: String, address: String?): Caller {
    val session = getClaimAsString("sid")
    return Caller(
        tenantId = UUID.fromString(getClaimAsString("org_id")), subject = UUID.fromString(subject), owner = getClaimAsString("role") == "OWNER", correlationId = correlationId, accessToken = tokenValue,
        // Sin identificador de sesión, el segundo paso vale solo para este token.
        session = Session(key = fingerprint(session ?: tokenValue), address = address, company = if (getClaimAsString("iss") == COMPANY_ISSUER) UUID.fromString(session) else null),
    )
}

/** El tenant sale siempre del token, nunca de la dirección ni del cuerpo. */
@Component
class CallerArgumentResolver(private val addresses: ClientAddress) : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == Caller::class.java

    override fun resolveArgument(parameter: MethodParameter, context: BindingContext, exchange: ServerWebExchange): Mono<Any> =
        ReactiveSecurityContextHolder.getContext().map { security ->
            val jwt = (security.authentication as JwtAuthenticationToken).token
            jwt.toCaller(exchange.request.headers.getFirst("X-Correlation-Id")?.takeIf(CORRELATION::matches) ?: UUID.randomUUID().toString(), addresses.of(exchange))
        }

    private companion object { val CORRELATION = Regex("[A-Za-z0-9._-]{8,64}") }
}
