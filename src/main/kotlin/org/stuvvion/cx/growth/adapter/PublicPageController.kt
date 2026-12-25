package org.stuvvion.cx.growth.adapter

import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.reactor.awaitSingle
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.growth.application.PublicLandingService
import org.stuvvion.cx.growth.application.PublicPage
import org.stuvvion.cx.growth.application.Submission
import org.stuvvion.cx.growth.domain.PageImage
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Tope de peticiones por clave y ventana. Vive en memoria: cada réplica cuenta las suyas. */
class RequestLimiter(private val clock: Clock, private val windowMillis: Long, private val capacity: Int = 20_000) {
    private class Window(val startedAt: Long, val count: Int)
    private val windows = ConcurrentHashMap<String, Window>()

    fun allow(key: String, limit: Int): Boolean {
        val now = clock.millis()
        if (windows.size >= capacity) windows.values.removeIf { now - it.startedAt >= windowMillis }
        // Llena de claves vigentes: es un abuso repartido, y quien no cabe espera.
        if (windows.size >= capacity && !windows.containsKey(key)) return false
        return windows.compute(key) { _, w -> if (w == null || now - w.startedAt >= windowMillis) Window(now, 1) else Window(w.startedAt, w.count + 1) }!!.count <= limit
    }
}

/**
 * Páginas web abiertas a cualquiera, sin JavaScript ni cookies. Contra el abuso: topes por visitante y por página, y un campo trampa
 * que solo rellenan los robots.
 */
@RestController
class PublicPageController(private val pages: PublicLandingService, clock: Clock, @Value("\${cx.public.client-ip-header:}") private val ipHeader: String) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val visits = RequestLimiter(clock, 60_000)
    private val images = RequestLimiter(clock, 60_000)
    private val submissions = RequestLimiter(clock, 600_000)

    @GetMapping("/p/{slug}")
    suspend fun show(@PathVariable slug: String, exchange: ServerWebExchange): ResponseEntity<String> {
        val preview = exchange.request.queryParams.getFirst("preview") ?: return show(exchange) { pages.visit(slug, host(exchange)) }
        return guarded {
            if (!visits.allow(visitor(exchange), VISITS_PER_MINUTE)) return@guarded busy()
            val found = pages.preview(slug, preview) ?: return@guarded message(HttpStatus.NOT_FOUND, "Vista previa caducada", "Vuelve a abrirla desde la aplicación.")
            form(found, exchange, emptyMap(), emptySet(), null, preview)
        }
    }

    /** La portada de un dominio propio. */
    @GetMapping("/")
    suspend fun home(exchange: ServerWebExchange): ResponseEntity<String> = show(exchange) { pages.home(host(exchange)) }

    @GetMapping("/p/{slug}/i/{id}")
    suspend fun image(@PathVariable slug: String, @PathVariable id: String, exchange: ServerWebExchange): ResponseEntity<ByteArray> {
        if (!images.allow(visitor(exchange), IMAGES_PER_MINUTE)) return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build()
        val preview = exchange.request.queryParams.getFirst("preview")
        val image = runCatching { UUID.fromString(id) }.getOrNull()?.let { pages.image(slug, host(exchange), it, preview) } ?: return ResponseEntity.notFound().build()
        // Una imagen no cambia: otra es otra dirección. Una hora, para que al retirar la página deje de verse pronto.
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(image.contentType)).header("X-Content-Type-Options", "nosniff").header("Content-Security-Policy", "default-src 'none'")
            .cacheControl(if (preview == null) CacheControl.maxAge(Duration.ofHours(1)).cachePublic() else CacheControl.noStore()).body(image.content)
    }

    /** Los buscadores leen las páginas; lo demás no es para ellos. */
    @GetMapping("/robots.txt")
    suspend fun robots(exchange: ServerWebExchange): ResponseEntity<String> {
        val host = host(exchange)
        val own = pages.serves(host)
        return ResponseEntity.ok().contentType(MediaType("text", "plain", StandardCharsets.UTF_8)).body("User-agent: *\nAllow: /p/\n" + (if (own) "Allow: /$\nDisallow: /\nSitemap: https://$host/sitemap.xml\n" else "Disallow: /\n"))
    }

    /** Solo en un dominio propio: en la dirección común diría qué empresas usan el servicio. */
    @GetMapping("/sitemap.xml")
    suspend fun sitemap(exchange: ServerWebExchange): ResponseEntity<String> {
        val host = host(exchange)
        val entries = pages.sitemap(host) ?: return ResponseEntity.notFound().build()
        val body = entries.joinToString("") { "<url><loc>${publicUrl(exchange.request, it.slug, host, it.home).html()}</loc></url>" }
        return ResponseEntity.ok().contentType(MediaType("application", "xml", StandardCharsets.UTF_8)).body("<?xml version=\"1.0\" encoding=\"UTF-8\"?><urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">$body</urlset>")
    }

    /** El proxy pregunta antes de pedir un certificado: 204 si el dominio es de una empresa, 404 si no. */
    @GetMapping("/public/landing-domains")
    suspend fun serves(@RequestParam domain: String): ResponseEntity<Void> = if (domain.length <= 253 && pages.serves(domain)) ResponseEntity.noContent().build() else ResponseEntity.notFound().build()

    private suspend fun show(exchange: ServerWebExchange, find: suspend () -> PublicPage?): ResponseEntity<String> = guarded {
        if (!visits.allow(visitor(exchange), VISITS_PER_MINUTE)) return@guarded busy()
        val found = find() ?: return@guarded missing()
        val query = exchange.request.queryParams
        form(found, exchange, UTM.associateWith { query.getFirst(it).orEmpty().take(80) } + ("id" to UUID.randomUUID().toString()), emptySet(), null)
    }

    @PostMapping("/p/{slug}", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    suspend fun submit(@PathVariable slug: String, exchange: ServerWebExchange): ResponseEntity<String> = guarded {
        if (!submissions.allow("v:${visitor(exchange)}", SUBMISSIONS_PER_VISITOR) || !submissions.allow("p:$slug", SUBMISSIONS_PER_PAGE)) {
            return@guarded message(HttpStatus.TOO_MANY_REQUESTS, "Hemos recibido demasiados envíos", "Espera unos minutos y vuelve a intentarlo.")
        }
        val data = exchange.formData.awaitSingle()
        fun value(name: String) = data.getFirst(name)?.take(1000)
        // Un robot recibe la misma respuesta que una persona, pero sus datos no se guardan.
        if (!value(TRAP).isNullOrEmpty()) return@guarded pages.visit(slug, host(exchange))?.let(::thanks) ?: missing()
        val channels = data["consent"].orEmpty().mapNotNull { name -> ContactChannel.entries.find { it.name == name } }.toSet()
        val id = runCatching { UUID.fromString(value("id")) }.getOrNull() ?: UUID.randomUUID()
        try {
            val submission = Submission(
                id, value("name").orEmpty(), value("email"), value("phone"), value("company"), value("interest"), channels, value("policy") == "on",
                value("utm_source"), value("utm_medium"), value("utm_campaign"), UUID.randomUUID().toString(),
            )
            pages.submit(slug, host(exchange), submission)?.let(::thanks) ?: missing()
        } catch (e: InvalidInputException) {
            val found = pages.visit(slug, host(exchange)) ?: return@guarded missing()
            form(found, exchange, (UTM + FIELDS).associateWith { value(it).orEmpty() } + ("id" to id.toString()), channels, e.message)
        }
    }

    private suspend fun guarded(action: suspend () -> ResponseEntity<String>): ResponseEntity<String> = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("public page failed: {}", e.javaClass.name)
        message(HttpStatus.INTERNAL_SERVER_ERROR, "Algo salió mal", "Vuelve a intentarlo en unos minutos.")
    }

    /** Detrás de un proxy, la cabecera que este escribe siempre. Sin configurarla se usa la dirección de la conexión. */
    private fun visitor(exchange: ServerWebExchange) =
        ipHeader.takeIf { it.isNotBlank() }?.let { exchange.request.headers.getFirst(it) }?.take(64) ?: exchange.request.remoteAddress?.address?.hostAddress ?: "?"

    private fun host(exchange: ServerWebExchange) = exchange.request.uri.host.orEmpty().lowercase()

    // ---- HTML ----
    private fun form(found: PublicPage, exchange: ServerWebExchange, values: Map<String, String>, chosen: Set<ContactChannel>, error: String?, preview: String? = null): ResponseEntity<String> {
        val page = found.page
        val c = page.content
        fun v(name: String) = values[name].orEmpty().html()
        val url = publicUrl(exchange.request, page.slug, found.host, found.home).html()
        val title = (c.seoTitle ?: c.title).html()
        val description = (c.seoDescription ?: c.body.lineSequence().first().take(160)).html()
        val head = """<title>$title</title><meta name="description" content="$description"><link rel="canonical" href="$url"><meta name="robots" content="${if (c.indexable && preview == null) "index,follow" else "noindex"}">
<meta property="og:type" content="website"><meta property="og:title" content="$title"><meta property="og:description" content="$description"><meta property="og:url" content="$url">
<meta property="og:site_name" content="${found.company.html()}"><meta property="og:locale" content="es_EC">""" + (found.images.firstOrNull()?.let {
            val cover = publicUrl(exchange.request, page.slug, found.host) + "/i/${it.id}"
            """<meta property="og:image" content="${cover.html()}"><meta property="og:image:alt" content="${it.alt.html()}"><meta name="twitter:card" content="summary_large_image">"""
        } ?: """<meta name="twitter:card" content="summary">""")
        fun picture(image: PageImage, lazy: Boolean) = """<img src="/p/${page.slug}/i/${image.id}${preview?.let { "?preview=${it.html()}" }.orEmpty()}" alt="${image.alt.html()}"${if (lazy) " loading=\"lazy\"" else ""}>"""
        val consents = c.consentChannels.sorted().joinToString("") {
            """<label class="check"><input type="checkbox" name="consent" value="${it.name}"${if (it in chosen) " checked" else ""}> ${LABELS.getValue(it)}</label>"""
        }
        val body = """${if (preview == null) "" else """<p class="error">Vista previa: ${if (page.status == PageStatus.PUBLISHED) "la página está publicada" else "la página no está publicada"} y este formulario no envía nada.</p>"""}${found.images.firstOrNull()?.let { picture(it, false) }.orEmpty()}<h1>${c.title.html()}</h1>${c.body.split(Regex("\n\\s*\n")).joinToString("") { "<p>${it.html().replace("\n", "<br>")}</p>" }}${found.images.drop(1).joinToString("") { picture(it, true) }}
${error?.let { """<p class="error" role="alert">${it.html()}</p>""" }.orEmpty()}<form method="post" action="/p/${page.slug}">
${(UTM + "id").joinToString("") { """<input type="hidden" name="$it" value="${v(it)}">""" }}
<label>Nombre<input name="name" required maxlength="160" autocomplete="name" value="${v("name")}"></label>
<label>Correo<input name="email" type="email" maxlength="254" autocomplete="email" value="${v("email")}"></label>
<label>Teléfono<input name="phone" type="tel" maxlength="30" autocomplete="tel" value="${v("phone")}"></label>
<p class="hint">Escribe al menos uno de los dos: correo o teléfono.</p>
${if (c.askCompany) """<label>Empresa (opcional)<input name="company" maxlength="160" autocomplete="organization" value="${v("company")}"></label>""" else ""}
${if (c.askInterest) """<label>¿Qué te interesa? (opcional)<input name="interest" maxlength="300" value="${v("interest")}"></label>""" else ""}
<div class="trap" aria-hidden="true"><label>No escribas aquí<input name="$TRAP" tabindex="-1" autocomplete="off"></label></div>
${if (consents.isEmpty()) "" else "<fieldset><legend>Acepto recibir publicidad de ${found.company.html()} por (opcional):</legend>$consents</fieldset>"}
<label class="check"><input type="checkbox" name="policy" required> Acepto que ${found.company.html()} use mis datos para atender esta solicitud, según su <a href="${c.policyUrl.html()}" target="_blank" rel="noopener noreferrer">política de privacidad</a>.</label>
<button${if (preview == null) "" else " disabled"}>${c.button.html()}</button></form>"""
        return document(if (error == null) HttpStatus.OK else HttpStatus.BAD_REQUEST, head, body)
    }

    private fun thanks(found: PublicPage) = message(HttpStatus.OK, "¡Gracias!", found.page.content.thanks)
    private fun busy() = message(HttpStatus.TOO_MANY_REQUESTS, "Demasiadas visitas seguidas", "Espera un minuto y vuelve a intentarlo.")
    private fun missing() = message(HttpStatus.NOT_FOUND, "Página no disponible", "Es posible que la dirección esté mal escrita o que la página ya no esté publicada.")

    private fun message(status: HttpStatus, title: String, text: String) =
        document(status, """<title>${title.html()}</title><meta name="robots" content="noindex">""", "<h1>${title.html()}</h1><p>${text.html()}</p>")

    /** Todo lo que escriben las personas pasa por [html]; la política de contenido impide además ejecutar cualquier script. */
    private fun document(status: HttpStatus, head: String, body: String): ResponseEntity<String> {
        val nonce = Base64.getEncoder().encodeToString(Random.nextBytes(16))
        return ResponseEntity.status(status).contentType(MediaType("text", "html", StandardCharsets.UTF_8))
            .header("Content-Security-Policy", "default-src 'none'; style-src 'nonce-$nonce'; img-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
            .header("Referrer-Policy", "no-referrer")
            .body(
                """<!DOCTYPE html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">$head
<style nonce="$nonce">$STYLE</style></head><body><main>$body</main></body></html>""",
            )
    }

    private companion object {
        const val VISITS_PER_MINUTE = 60
        const val IMAGES_PER_MINUTE = 360
        /** Holgado: en una oficina o un evento, muchas personas comparten dirección. */
        const val SUBMISSIONS_PER_VISITOR = 20
        const val SUBMISSIONS_PER_PAGE = 600
        const val TRAP = "website"
        val UTM = listOf("utm_source", "utm_medium", "utm_campaign")
        val FIELDS = listOf("name", "email", "phone", "company", "interest")
        val LABELS = mapOf(ContactChannel.VOICE to "Llamadas", ContactChannel.WHATSAPP to "WhatsApp", ContactChannel.SMS to "SMS", ContactChannel.EMAIL to "Correo")
        const val STYLE = """*{box-sizing:border-box}body{margin:0;background:#f4f5f7;color:#1c2330;font:16px/1.5 system-ui,sans-serif}main{max-width:560px;margin:0 auto;padding:32px 20px;background:#fff;min-height:100vh}
img{display:block;width:100%;height:auto;margin:0 0 20px;border-radius:8px}
h1{font-size:28px;line-height:1.2;margin:0 0 16px}label{display:block;margin:12px 0 0;font-weight:600}input{display:block;width:100%;margin-top:4px;padding:10px;font:inherit;font-weight:400;border:1px solid #6b7485;border-radius:6px}
fieldset{margin:20px 0 0;padding:12px;border:1px solid #c9ced8;border-radius:6px}legend{font-weight:600}.check{font-weight:400}.check input{display:inline;width:auto;margin:0 6px 0 0}.hint{margin:6px 0 0;font-size:14px;color:#4d5666}
.error{padding:12px;border-radius:6px;background:#fdecea;color:#8c1d18}.trap{position:absolute;left:-9999px}button{width:100%;margin-top:20px;padding:12px;font:inherit;font-weight:600;color:#fff;background:#1f4fd1;border:0;border-radius:6px;cursor:pointer}button:disabled{background:#6b7485;cursor:default}
:focus-visible{outline:3px solid #8fb0ff;outline-offset:1px}"""
    }
}

internal fun String.html() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
