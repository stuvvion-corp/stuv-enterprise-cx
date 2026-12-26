package org.stuvvion.cx.identity.adapter

import java.net.URI
import java.time.Clock
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import org.stuvvion.cx.identity.application.AccessRuleService
import org.stuvvion.cx.identity.application.SecondStepService
import org.stuvvion.cx.identity.application.SsoService
import org.stuvvion.cx.identity.domain.AccessRulePlan
import org.stuvvion.cx.identity.domain.SsoPlan
import org.stuvvion.cx.shared.adapter.ClientAddress
import org.stuvvion.cx.shared.adapter.TokenBuckets
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.TooManyRequestsException

data class CodeRequest(val code: String)
data class AccessRuleRequest(val name: String, val plan: AccessRulePlan, val active: Boolean = true, val version: Long = 0)
data class SsoRequest(val code: String, val plan: SsoPlan, val secret: String? = null, val active: Boolean, val version: Long)

/** Lo que la persona hace con su propia verificación en dos pasos. */
@RestController
@RequestMapping("/api/v1/security/second-step")
class SecondStepController(private val steps: SecondStepService) {
    @GetMapping suspend fun state(caller: Caller) = steps.state(caller)
    @PostMapping("/enrollment") suspend fun enroll(caller: Caller) = steps.enroll(caller)
    @PostMapping("/confirmation") suspend fun confirm(caller: Caller, @RequestBody body: CodeRequest) = steps.confirm(caller, body.code)
    @PostMapping("/verification") suspend fun verify(caller: Caller, @RequestBody body: CodeRequest) = steps.verify(caller, body.code)
    @PostMapping("/removal") suspend fun remove(caller: Caller, @RequestBody body: CodeRequest) = steps.remove(caller, body.code)
    @PostMapping("/recovery-codes") suspend fun renewCodes(caller: Caller, @RequestBody body: CodeRequest) = steps.renewCodes(caller, body.code)
}

@RestController
@RequestMapping("/api/v1/security")
class SecurityConfigController(private val rules: AccessRuleService, private val sso: SsoService) {
    @GetMapping("/access-rules") suspend fun rules(caller: Caller) = rules.all(caller)
    @PostMapping("/access-rules") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: AccessRuleRequest) = rules.create(caller, b.name, b.plan, b.active)
    @PutMapping("/access-rules/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: AccessRuleRequest) = rules.update(caller, id, b.name, b.plan, b.active, b.version)
    /** Para volver a una anterior se guarda su contenido como versión nueva. */
    @GetMapping("/access-rules/{id}/versions") suspend fun versions(caller: Caller, @PathVariable id: UUID) = rules.versions(caller, id)

    @GetMapping("/sso") suspend fun sso(caller: Caller) = sso.configuration(caller)
    @PutMapping("/sso") suspend fun configure(caller: Caller, @RequestBody b: SsoRequest) = sso.configure(caller, b.code, b.plan, b.secret, b.active, b.version)
    @GetMapping("/sso/versions") suspend fun ssoVersions(caller: Caller) = sso.versions(caller)
}

/** [space]: el código de la empresa. [challenge]: SHA-256 en Base64url, sin relleno, del secreto que después va en [CompanyTokenRequest.verifier]. */
data class CompanySignInRequest(val space: String, val returnTo: String, val challenge: String)
data class CompanySignInResponse(val url: String)
data class CompanyTokenRequest(val code: String, val verifier: String)
data class CompanyRefreshRequest(val refreshToken: String)

/** Entrar con el proveedor de la empresa. Sin sesión: el tope es por dirección. */
@RestController
@RequestMapping("/public/sso")
class SsoController(private val sso: SsoService, private val addresses: ClientAddress, clock: Clock) {
    // Muchas personas de una misma oficina salen por una sola dirección.
    private val starts = TokenBuckets(120, clock)
    private val others = TokenBuckets(600, clock)

    @PostMapping("/start") suspend fun start(@RequestBody b: CompanySignInRequest, x: ServerWebExchange): CompanySignInResponse {
        limit(starts, x)
        return CompanySignInResponse(sso.start(b.space, b.returnTo, b.challenge))
    }

    @GetMapping("/callback") suspend fun callback(@RequestParam state: String?, @RequestParam code: String?, x: ServerWebExchange): ResponseEntity<String> {
        limit(others, x)
        val target = state?.let { sso.callback(it, code) }
            ?: return ResponseEntity.badRequest().contentType(MediaType("text", "plain", Charsets.UTF_8)).body("Este inicio de sesión ya no vale. Vuelve a la aplicación y empieza de nuevo.")
        return ResponseEntity.status(HttpStatus.FOUND).location(URI(target)).header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer").build()
    }

    @PostMapping("/token") suspend fun token(@RequestBody b: CompanyTokenRequest, x: ServerWebExchange) = limited(x) { sso.redeem(b.code, b.verifier) }
    @PostMapping("/refresh") suspend fun refresh(@RequestBody b: CompanyRefreshRequest, x: ServerWebExchange) = limited(x) { sso.refresh(b.refreshToken) }
    @PostMapping("/logout") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun logout(@RequestBody b: CompanyRefreshRequest, x: ServerWebExchange) { limit(others, x); sso.close(b.refreshToken) }

    /** Los códigos llevan 256 bits al azar: el tope no protege de adivinarlos, sino de saturar la base. */
    private suspend fun <T : Any> limited(x: ServerWebExchange, action: suspend () -> T): ResponseEntity<T> { limit(others, x); return ResponseEntity.ok().header("Cache-Control", "no-store").body(action()) }
    private fun limit(buckets: TokenBuckets, x: ServerWebExchange) { if (buckets.take(addresses.of(x) ?: "?") > 0) throw TooManyRequestsException("Demasiados intentos. Espera un momento.") }
}
