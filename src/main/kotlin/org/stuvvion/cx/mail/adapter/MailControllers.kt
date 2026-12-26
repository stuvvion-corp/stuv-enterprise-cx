package org.stuvvion.cx.mail.adapter

import java.time.Clock
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.DeleteMapping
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
import org.springframework.web.util.HtmlUtils
import org.stuvvion.cx.mail.application.MailAccountService
import org.stuvvion.cx.mail.application.MailRelay
import org.stuvvion.cx.mail.application.MailReturn
import org.stuvvion.cx.mail.domain.MailKind
import org.stuvvion.cx.mail.domain.SmtpPlan
import org.stuvvion.cx.shared.adapter.ClientAddress
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TokenBuckets
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.TooManyRequestsException

data class ConnectMailRequest(val plan: SmtpPlan, val password: String, val institutionId: UUID? = null, val main: Boolean = false)
data class ChangeMailRequest(val plan: SmtpPlan, val password: String? = null, val main: Boolean, val version: Long)
data class RenameMailRequest(val name: String?, val main: Boolean, val version: Long)
data class MicrosoftMailRequest(val kind: MailKind = MailKind.MICROSOFT, val reads: Boolean = true, val institutionId: UUID? = null, val main: Boolean = false, val accountId: UUID? = null)
data class MailCodeRequest(val code: String)

@RestController
@RequestMapping("/api/v1/mail")
class MailController(private val mail: MailAccountService) {
    @GetMapping suspend fun overview(caller: Caller) = mail.overview(caller)
    @PostMapping("/accounts") @ResponseStatus(HttpStatus.CREATED) suspend fun connect(caller: Caller, @RequestBody b: ConnectMailRequest) = mail.connect(caller, b.plan, b.password, b.institutionId, b.main)
    @PutMapping("/accounts/{id}") suspend fun change(caller: Caller, @PathVariable id: UUID, @RequestBody b: ChangeMailRequest) = mail.change(caller, id, b.plan, b.password, b.main, b.version)
    @PutMapping("/accounts/{id}/name") suspend fun rename(caller: Caller, @PathVariable id: UUID, @RequestBody b: RenameMailRequest) = mail.rename(caller, id, b.name, b.main, b.version)
    @DeleteMapping("/accounts/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun disconnect(caller: Caller, @PathVariable id: UUID) = mail.disconnect(caller, id)
    @PostMapping("/accounts/{id}/test") suspend fun test(caller: Caller, @PathVariable id: UUID) = mail.test(caller, id)

    @PostMapping("/microsoft") @ResponseStatus(HttpStatus.CREATED) suspend fun start(caller: Caller, @RequestBody b: MicrosoftMailRequest) = mail.startMicrosoft(caller, b.kind, b.reads, b.institutionId, b.main, b.accountId)
    @PostMapping("/microsoft/{id}/completion") suspend fun complete(caller: Caller, @PathVariable id: UUID, @RequestBody b: MailCodeRequest) = mail.completeMicrosoft(caller, id, b.code)
}

/** Aquí devuelve Microsoft a la persona. Sin sesión: el tope es por dirección. */
@RestController
class MailReturnController(private val mail: MailAccountService, private val addresses: ClientAddress, clock: Clock) {
    private val visits = TokenBuckets(120, clock)

    @GetMapping("/public/mail/callback") suspend fun callback(@RequestParam state: String?, @RequestParam code: String?, @RequestParam error: String?, x: ServerWebExchange): ResponseEntity<String> {
        if (visits.take(addresses.of(x) ?: "?") > 0) throw TooManyRequestsException("Demasiados intentos. Espera un momento.")
        val result = mail.returned(state.orEmpty(), code, error)
        return ResponseEntity.status(if (result.code == null) HttpStatus.BAD_REQUEST else HttpStatus.OK).contentType(MediaType("text", "html", Charsets.UTF_8)).header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'").body(page(result))
    }

    private fun page(r: MailReturn): String {
        val body = if (r.code == null) "<h1>No se conectó el correo</h1><p>${r.problem.orEmpty().escaped()}</p><p>Ya puedes cerrar esta página.</p>"
        else "<h1>Falta un paso</h1><p>Para conectar <strong>${r.address.orEmpty().escaped()}</strong>, vuelve a STUV Enterprise CX y escribe este código:</p><p class=\"code\">${r.code}</p>" +
            "<p class=\"note\">Escríbelo solo si tú empezaste la conexión en CX. No se lo des a nadie: quien lo tenga podría enviar y leer correos de esta cuenta.</p>"
        return "<!doctype html><html lang=\"es\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><meta name=\"robots\" content=\"noindex\"><title>Conectar correo</title><style>" +
            ":root{color-scheme:light dark}body{font:17px/1.5 system-ui,sans-serif;max-width:30rem;margin:12vh auto;padding:0 1.25rem}h1{font-size:1.5rem}.code{font-size:2.5rem;font-weight:600;letter-spacing:.2em;font-variant-numeric:tabular-nums}.note{font-size:.95rem;opacity:.8}" +
            "</style></head><body>$body</body></html>"
    }

    private fun String.escaped() = HtmlUtils.htmlEscape(this)
}

@Component
@RunsIn(ProcessRole.JOBS)
class MailSchedule(private val relay: MailRelay) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 6, initialDelay = 0, timeUnit = TimeUnit.HOURS)
    suspend fun keepAlive() {
        try { relay.keepAlive() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("mail renewal failed: {}", e.javaClass.name) }
    }
}
