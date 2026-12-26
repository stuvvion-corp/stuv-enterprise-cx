package org.stuvvion.cx.mail.adapter

import jakarta.mail.internet.InternetAddress
import java.net.URLEncoder
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.util.LinkedMultiValueMap
import org.stuvvion.cx.mail.api.MailInbox
import org.stuvvion.cx.mail.application.MailFailure
import org.stuvvion.cx.mail.application.MicrosoftGrant
import org.stuvvion.cx.mail.application.MicrosoftMail
import org.stuvvion.cx.mail.application.MicrosoftToken
import org.stuvvion.cx.mail.domain.MailAccount
import org.stuvvion.cx.mail.domain.MailKind
import org.stuvvion.cx.mail.domain.MailServer
import org.stuvvion.cx.shared.adapter.MailLogin
import org.stuvvion.cx.shared.adapter.MailServers
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.adapter.ProviderReply
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Direcciones de Microsoft. Solo las pruebas usan otras. */
class MicrosoftAddresses(val login: String, val graph: String, val smtp: MailServer, val imap: MailServer)

/**
 * Las dos clases de cuenta entran igual, pero no envían igual. Las de organización usan Graph: muchas tienen SMTP apagado.
 * Las personales usan SMTP e IMAP con OAuth: desde noviembre de 2026 hay informes de que Graph acepta sus envíos y no los entrega.
 */
class MicrosoftHttp(
    private val http: ProviderHttp, private val mapper: JsonMapper, private val servers: MailServers, private val addresses: MicrosoftAddresses, private val clientId: String, private val clientSecret: String, publicUrl: String, private val clock: Clock,
) : MicrosoftMail {
    private val log = LoggerFactory.getLogger(javaClass)
    private val redirect = publicUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }?.let { "$it/public/mail/callback" }
    override val ready = clientId.isNotBlank() && clientSecret.isNotBlank() && redirect != null

    // ---- entrar ----
    private fun scopes(kind: MailKind, reads: Boolean): String = (
        if (kind == MailKind.OUTLOOK) listOfNotNull("https://outlook.office.com/SMTP.Send", "https://outlook.office.com/IMAP.AccessAsUser.All".takeIf { reads })
        else listOfNotNull("https://graph.microsoft.com/User.Read", "https://graph.microsoft.com/Mail.Send", "https://graph.microsoft.com/Mail.Read".takeIf { reads })
        ).plus(listOf("openid", "email", "profile", "offline_access")).joinToString(" ")

    private fun authority(kind: MailKind) = "${addresses.login}/${if (kind == MailKind.OUTLOOK) "consumers" else "organizations"}/oauth2/v2.0"

    override fun signIn(kind: MailKind, reads: Boolean, state: String, challenge: String, hint: String?): String {
        val query = listOfNotNull(
            "client_id" to clientId, "response_type" to "code", "response_mode" to "query", "redirect_uri" to redirect!!, "scope" to scopes(kind, reads), "state" to state, "code_challenge" to challenge, "code_challenge_method" to "S256",
            if (hint == null) "prompt" to "select_account" else "login_hint" to hint,
        )
        return "${authority(kind)}/authorize?" + query.joinToString("&") { "${it.first}=${it.second.encoded()}" }
    }

    override suspend fun enter(kind: MailKind, reads: Boolean, code: String, verifier: String): MicrosoftGrant {
        val answer = token(kind, reads, mapOf("grant_type" to "authorization_code", "code" to code, "code_verifier" to verifier, "redirect_uri" to redirect!!))
        val token = answer.toToken()
        // El id_token llega directo de Microsoft por TLS: no hace falta comprobar su firma (OpenID Connect Core, 3.1.3.7).
        val claims = answer.text("id_token")?.split('.')?.getOrNull(1)?.let { json(Base64.getUrlDecoder().decode(it)) }
        val me = if (kind == MailKind.MICROSOFT) json(call(HttpMethod.GET, "/v1.0/me?\$select=mail,userPrincipalName,displayName", token.access).body) else null
        val address = if (kind == MailKind.MICROSOFT) me?.text("mail") else claims?.text("email") ?: claims?.text("preferred_username")
        if (address == null || '@' !in address) throw MailFailure("Esa cuenta de Microsoft no tiene buzón de correo.", false)
        return MicrosoftGrant(token, address.trim().lowercase(), me?.text("displayName") ?: claims?.text("name"))
    }

    override suspend fun renew(kind: MailKind, reads: Boolean, refresh: String): MicrosoftToken = token(kind, reads, mapOf("grant_type" to "refresh_token", "refresh_token" to refresh)).toToken()

    private suspend fun token(kind: MailKind, reads: Boolean, grant: Map<String, String>): JsonNode {
        if (!ready) throw MailFailure("Este servidor no puede entrar con Microsoft ahora.", true)
        val form = LinkedMultiValueMap<String, String>()
        (grant + mapOf("client_id" to clientId, "client_secret" to clientSecret, "scope" to scopes(kind, reads))).forEach(form::add)
        val reply = reaching { http.send(HttpMethod.POST, "${authority(kind)}/token", null, MediaType.APPLICATION_FORM_URLENCODED, form, TOKEN_SECONDS) }
        val answer = json(reply.body)
        if (reply.ok && answer?.text("access_token") != null) return answer
        val error = answer?.text("error")
        // El código AADSTS dice qué pasó y no lleva datos de la persona; el resto de la descripción, sí.
        log.warn("microsoft token refused: {} {} {}", reply.status, error, answer?.text("error_description")?.let { Regex("AADSTS\\d+").find(it)?.value })
        throw when {
            error in setOf("invalid_grant", "interaction_required", "consent_required", "login_required") -> MailFailure("Microsoft ya no acepta la conexión de este correo. Vuelve a conectarlo en la sección Correo.", false, account = true, expired = true)
            reply.passing || error == "temporarily_unavailable" -> MailFailure("Microsoft no está disponible en este momento.", true)
            // Clave de la aplicación caducada o mal puesta: lo arregla quien administra el servidor, no el cliente.
            else -> MailFailure("El servidor no pudo identificarse ante Microsoft. Avisa a STUVVION.", true)
        }
    }

    private fun JsonNode.toToken() = MicrosoftToken(text("access_token")!!, clock.instant().plusSeconds(this["expires_in"]?.asLong(3600) ?: 3600), text("refresh_token"))

    // ---- enviar y leer ----
    override suspend fun send(account: MailAccount, access: String, to: String, mime: ByteArray) {
        if (account.kind == MailKind.OUTLOOK) return servers.asToken { deliver(addresses.smtp, MailLogin(account.address, access, token = true), mime) }
        // Graph admite 4 MB por petición, y Base64 añade un tercio.
        if (mime.size > MAX_SENT) throw MailFailure("El correo pesa demasiado para enviarlo por Microsoft 365: los adjuntos admiten unos 2 MB en total.", false)
        call(HttpMethod.POST, "/v1.0/me/sendMail", access, MediaType.TEXT_PLAIN, Base64.getEncoder().encodeToString(mime))
    }

    override suspend fun read(account: MailAccount, access: String, cursor: String?): MailInbox {
        if (account.kind == MailKind.OUTLOOK) return servers.asToken { fetch(addresses.imap, MailLogin(account.address, access, token = true), cursor) }
        return inbox(access, cursor)
    }

    /** cursor = «momento del último|los que llegaron en ese mismo segundo»: Graph solo filtra por segundos. */
    private suspend fun inbox(access: String, cursor: String?): MailInbox {
        if (cursor.isNullOrEmpty()) return MailInbox(emptyList(), "${clock.instant().epochSecond}|")
        val since = cursor.substringBefore('|').toLong()
        val seen = cursor.substringAfter('|').split(',').filter { it.isNotEmpty() }.toSet()
        val filter = "receivedDateTime ge ${Instant.ofEpochSecond(since)}"
        val page = json(call(HttpMethod.GET, "/v1.0/me/mailFolders/inbox/messages?\$select=id,receivedDateTime,subject,from,internetMessageId&\$orderby=${"receivedDateTime asc".encoded()}&\$top=$PAGE&\$filter=${filter.encoded()}", access).body)
        val all = page?.get("value")?.toList().orEmpty().mapNotNull { m -> m.text("id")?.let { Found(it, Instant.parse(m.text("receivedDateTime")!!).epochSecond, m) } }
        val fresh = all.filter { it.id !in seen }
        // Una página entera ya leída no avanzaría nunca.
        if (fresh.isEmpty()) return MailInbox(emptyList(), if (all.size == PAGE) "${since + 1}|" else cursor)
        val last = fresh.last().at
        val at = all.filter { it.at == last }.map { it.id } + if (last == since) seen else emptySet()
        return MailInbox(fresh.map { content(access, it) }, "$last|${at.distinct().joinToString(",")}")
    }

    private class Found(val id: String, val at: Long, val summary: JsonNode)

    private suspend fun content(access: String, found: Found): ByteArray = try { call(HttpMethod.GET, "/v1.0/me/messages/${found.id.encoded()}/\$value", access, seconds = 60).body } catch (e: TooLarge) {
        val sender = found.summary["from"]?.get("emailAddress")
        withoutFiles(sender?.text("address")?.let { InternetAddress(it, sender.text("name"), "UTF-8") }, found.summary.text("subject"), found.summary.text("internetMessageId"))
    }

    private class TooLarge : Exception()

    private suspend fun call(method: HttpMethod, path: String, access: String, type: MediaType? = null, body: Any? = null, seconds: Long = 30): ProviderReply {
        val reply = reaching { http.send(method, addresses.graph + path, "Bearer $access", type, body, seconds) }
        if (reply.ok) return reply
        val error = json(reply.body)?.get("error")
        val code = error?.text("code").orEmpty()
        val detail = listOfNotNull(error?.text("message")?.take(200)?.takeIf { it.isNotBlank() }, code.takeIf { it.isNotBlank() }).joinToString(" · ").ifEmpty { "código ${reply.status}" }
        throw when {
            reply.status == 401 -> MailFailure(EXPIRED, false, account = true, expired = true)
            reply.status == 403 && code == "ErrorAccessDenied" -> MailFailure("Microsoft 365 no permite a CX usar este correo. El administrador de tu empresa tiene que aprobar la aplicación.", false, account = true)
            code == "MailboxNotEnabledForRESTAPI" -> MailFailure("Esa cuenta de Microsoft no tiene un buzón de Microsoft 365.", false, account = true)
            reply.status == 429 -> MailFailure("Microsoft 365 pide enviar más despacio.", true)
            else -> MailFailure("Microsoft 365 respondió: $detail", reply.passing)
        }
    }

    /** Un fallo de red no dice nada de la cuenta. */
    private suspend fun reaching(action: suspend () -> ProviderReply): ProviderReply = try { action() } catch (e: CancellationException) { throw e } catch (e: Exception) {
        if (generateSequence<Throwable>(e) { it.cause.takeIf { c -> c !== it } }.take(5).any { it is DataBufferLimitException }) throw TooLarge()
        throw MailFailure(if (e is TimeoutException) "Microsoft no respondió a tiempo." else "No se pudo conectar con Microsoft.", true)
    }

    /** Aquí la clave es un token: si no vale, se pide otro. */
    private suspend fun <T> MailServers.asToken(action: suspend MailServers.() -> T): T = try { action() } catch (e: MailFailure) { throw if (e.account) MailFailure(EXPIRED, false, account = true, expired = true) else e }

    private fun json(bytes: ByteArray): JsonNode? = try { mapper.readTree(bytes) } catch (_: JacksonException) { null }
    private fun JsonNode.text(name: String): String? = this[name]?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() }
    private fun String.encoded() = URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")

    private companion object {
        const val PAGE = 25
        const val MAX_SENT = 3_000_000
        const val TOKEN_SECONDS = 10L
        const val EXPIRED = "Microsoft ya no acepta la conexión de este correo. Vuelve a conectarlo en la sección Correo."
    }
}
