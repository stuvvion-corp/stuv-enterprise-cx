package org.stuvvion.cx.shared.adapter

import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.core.MethodParameter
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.reactive.BindingContext
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.IdentityUnavailableException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.TooManyRequestsException
import org.stuvvion.cx.shared.domain.WorkspaceUnavailableException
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

/** El tenant sale siempre del token, nunca de la dirección ni del cuerpo. */
@Component
class CallerArgumentResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == Caller::class.java

    override fun resolveArgument(parameter: MethodParameter, context: BindingContext, exchange: ServerWebExchange): Mono<Any> =
        ReactiveSecurityContextHolder.getContext().map { security ->
            val jwt = (security.authentication as JwtAuthenticationToken).token
            Caller(
                tenantId = UUID.fromString(jwt.getClaimAsString("org_id")),
                subject = UUID.fromString(jwt.subject),
                owner = jwt.getClaimAsString("role") == "OWNER",
                correlationId = exchange.request.headers.getFirst("X-Correlation-Id")?.takeIf(CORRELATION::matches) ?: UUID.randomUUID().toString(),
                accessToken = jwt.tokenValue,
            )
        }

    private companion object { val CORRELATION = Regex("[A-Za-z0-9._-]{8,64}") }
}
