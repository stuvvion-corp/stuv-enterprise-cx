package org.stuvvion.cx.identity.application

import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.domain.CompanyIdentity
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.SsoLogin
import org.stuvvion.cx.identity.domain.SsoPlan
import org.stuvvion.cx.identity.domain.SsoProvider
import org.stuvvion.cx.identity.domain.SsoSession
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.SessionEndedException
import org.stuvvion.cx.shared.domain.fingerprint
import org.stuvvion.cx.shared.domain.staleVersion

/** [redirectUri]: la dirección de vuelta que hay que registrar en el proveedor. null = falta la dirección pública del servidor. */
data class SsoConfiguration(val redirectUri: String?, val code: String?, val plan: SsoPlan?, val active: Boolean, val version: Long)

/** [refreshToken] sirve una sola vez: cada renovación trae otro. */
data class CompanySession(val accessToken: String, val expiresAt: Instant, val refreshToken: String, val sessionEndsAt: Instant)

/** Lo que necesita saber de su sitio en la red. [returnOrigins]: páginas web a las que se puede volver después de entrar. [insecure]: solo desarrollo. */
class SsoSettings(publicUrl: String, val returnOrigins: Set<String>, val insecure: Boolean) {
    val redirectUri: String? = publicUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }?.let { "$it/public/sso/callback" }

    /** La web del panel, la aplicación instalada o un programa de escritorio que escucha en su propio equipo (RFC 8252). */
    fun accepts(address: String): Boolean {
        val uri = runCatching { URI(address) }.getOrNull() ?: return false
        if (uri.userInfo != null || uri.fragment != null || uri.query != null) return false
        if (address == APP) return true
        if (uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port in 1024..65535) return true
        return "${uri.scheme}://${uri.rawAuthority}" in returnOrigins
    }

    private companion object { const val APP = "org.stuvvion.cx://sso" }
}

/** Inicio de sesión con el proveedor de cada empresa: OpenID Connect con código de autorización y PKCE. Solo entra quien ya fue invitado. */
class SsoService(
    private val access: AccessService, private val members: MemberRepository, private val joining: MemberService, private val security: AccessSecurityRepository, private val spaces: SpaceDirectory,
    private val oidc: OidcClient, private val tokens: CompanyTokens, private val box: SecretBox, private val settings: SsoSettings, private val audit: AuditTrail, private val tx: TenantTransaction, private val clock: Clock,
) {
    // ---- configuración ----
    suspend fun configuration(caller: Caller): SsoConfiguration = access.allow(caller, Permission.SECURITY_READ) { security.provider(caller.tenantId).describe() }

    suspend fun versions(caller: Caller): List<ConfigVersion> = access.allow(caller, Permission.SECURITY_READ) { security.providerVersions(caller.tenantId) }

    /** [secret] null = conserva el guardado. Antes de guardar se comprueba que el proveedor responde. [version] 0 = todavía no hay ninguno. */
    suspend fun configure(caller: Caller, code: String, plan: SsoPlan, secret: String?, active: Boolean, version: Long): SsoConfiguration {
        access.allow(caller, Permission.SECURITY_MANAGE) { requireAdministrator(caller, it) }
        if (!box.ready) throw ConflictException("El servidor todavía no puede guardar la clave del proveedor: falta su clave de cifrado.")
        if (settings.redirectUri == null) throw ConflictException("Falta configurar la dirección pública del servidor.")
        val space = code.trim().lowercase()
        if (!CODE.matches(space)) throw InvalidInputException("El código del espacio lleva de 3 a 40 letras sin tilde, números o guiones.")
        val checked = plan.checked(settings.insecure)
        if (active) oidc.discover(checked.issuer)
        return access.allow(caller, Permission.SECURITY_MANAGE) { actor ->
            requireAdministrator(caller, actor)
            val before = security.provider(caller.tenantId)
            if ((before?.version ?: 0) != version) throw staleVersion()
            val holder = spaces.tenantOf(space)
            if (holder != null && holder != caller.tenantId) throw ConflictException("Ese código ya lo usa otro espacio.")
            val sealed = secret?.takeIf { it.isNotBlank() }?.let { box.seal(it.trim(), caller.tenantId) } ?: before?.secret ?: throw InvalidInputException("Escribe la clave del cliente que te dio el proveedor.")
            // Sin esto, exigirlo por error dejaría fuera a quien lo configura.
            if (active && checked.required && !caller.owner && caller.session?.company == null && checked.covers(actor.email)) throw ConflictException("Entra primero con el proveedor de tu empresa: así compruebas que funciona antes de exigirlo.")
            val after = SsoProvider(space, checked, sealed, active, version + 1)
            if (!security.saveProvider(caller.tenantId, after, actor.email, clock.instant())) throw staleVersion()
            // Quien entró con el proveedor anterior deja de estar respaldado por alguien.
            if (before != null && (!active || before.plan.issuer != checked.issuer || before.plan.clientId != checked.clientId || !checked.domains.containsAll(before.plan.domains))) security.revokeSessions(caller.tenantId, null, clock.instant())
            audit.record(actor.entry(caller, "sso.configured", "sso", caller.tenantId, before?.snapshot(), after.snapshot() + ("secretChanged" to !secret.isNullOrBlank())))
            after.describe()
        }
    }

    /** Quien configura el proveedor decide quién entra como quién: hace falta poder todo en el espacio. */
    private suspend fun requireAdministrator(caller: Caller, actor: Actor) {
        if (members.find(caller.tenantId, actor.memberId)?.administrator != true) throw ForbiddenOperationException("Solo un administrador puede configurar el inicio de sesión de la empresa.")
    }

    private fun SsoProvider?.describe() = SsoConfiguration(settings.redirectUri, this?.code, this?.plan, this?.active == true, this?.version ?: 0)
    private fun SsoProvider.snapshot(): Map<String, Any?> = mapOf(
        "code" to code, "issuer" to plan.issuer, "clientId" to plan.clientId, "domains" to plan.domains.sorted(), "required" to plan.required, "trustSecondStep" to plan.trustSecondStep, "active" to active,
    )

    // ---- entrada ----
    /** Dirección del proveedor que hay que abrir en el navegador. [challenge]: SHA-256 en Base64url de un secreto que la aplicación guarda y presenta al final. */
    suspend fun start(code: String, returnTo: String, challenge: String): String {
        if (!settings.accepts(returnTo)) throw InvalidInputException("No se puede volver a esa dirección después de entrar.")
        if (!CHALLENGE.matches(challenge)) throw InvalidInputException("Falta la comprobación de la aplicación.")
        val redirect = settings.redirectUri
        val tenantId = spaces.tenantOf(code.trim().lowercase())
        if (redirect == null || tenantId == null || !box.ready) throw NotFoundException("Ese código no corresponde a una empresa con inicio de sesión propio.")
        val provider = tx.inTenant(tenantId) { security.provider(tenantId) }?.takeIf { it.active } ?: throw NotFoundException("Ese código no corresponde a una empresa con inicio de sesión propio.")
        val endpoints = oidc.discover(provider.plan.issuer)
        val now = clock.instant()
        val state = ticket(tenantId)
        val login = SsoLogin(tenantId, random(), random(), challenge, returnTo, now + LOGIN)
        tx.inTenant(tenantId) { security.insertLogin(login, fingerprint(state), now) }
        val query = mapOf(
            "response_type" to "code", "client_id" to provider.plan.clientId, "redirect_uri" to redirect, "scope" to "openid email profile", "state" to state, "nonce" to login.nonce,
            "code_challenge" to fingerprint(login.verifier), "code_challenge_method" to "S256",
        )
        return endpoints.authorization + (if ('?' in endpoints.authorization) "&" else "?") + query.entries.joinToString("&") { "${it.key}=${it.value.encoded()}" }
    }

    /** El proveedor devuelve aquí a la persona. Responde a dónde llevarla, con un código de un solo uso o con el motivo del fallo. null = no hay una entrada en curso. */
    suspend fun callback(state: String, code: String?): String? {
        val tenantId = tenantOf(state) ?: return null
        val redirect = settings.redirectUri ?: return null
        val hash = fingerprint(state)
        val (login, provider) = tx.inTenant(tenantId) { security.findLogin(tenantId, hash, clock.instant())?.let { it to security.provider(tenantId) } } ?: return null
        fun failed(reason: String) = "${login.returnTo}?error=$reason"
        if (code == null || provider?.active != true) return failed("denied")
        val identity = try {
            oidc.identify(oidc.discover(provider.plan.issuer), provider.plan.clientId, box.open(provider.secret, tenantId), code, login.verifier, redirect, login.nonce)
        } catch (e: org.stuvvion.cx.shared.domain.CxException) { return failed("provider") }
        if (!identity.belongsTo(provider.plan)) return failed("not_company_email")

        val ticket = ticket(tenantId)
        val done = tx.inTenant(tenantId) {
            val member = recognize(tenantId, identity) ?: return@inTenant false
            security.completeLogin(tenantId, hash, fingerprint(ticket), member.id, identity.strong, clock.instant() + TICKET)
        }
        return if (done) "${login.returnTo}?code=$ticket" else failed("not_invited")
    }

    /** La primera vez, por el correo que afirma el proveedor; después, por su identificador, que no cambia aunque cambie el correo. */
    private suspend fun recognize(tenantId: UUID, identity: CompanyIdentity): Member? {
        val known = security.linkedMember(tenantId, identity.issuer, identity.subject)
        val member = (if (known != null) members.find(tenantId, known) else members.findByEmail(tenantId, identity.email!!.trim().lowercase())) ?: return null
        if (member.status == MemberStatus.SUSPENDED) return null
        // Ese correo ya es de otra cuenta del proveedor: puede haberse reasignado a alguien nuevo. Un administrador tiene que desvincularla antes.
        if (known == null && security.linked(tenantId, identity.issuer, member.id)) return null
        val present = if (member.status == MemberStatus.INVITED) joining.joinWithCompany(internal(tenantId), member) else member
        if (known == null) {
            security.link(tenantId, identity.issuer, identity.subject, member.id, clock.instant())
            audit.record(present.toActor().entry(internal(tenantId), "member.company_linked", "member", member.id))
        }
        return present
    }

    /** Termina la entrada en la aplicación que la empezó. */
    suspend fun redeem(ticket: String, verifier: String): CompanySession {
        val tenantId = tenantOf(ticket) ?: throw SessionEndedException()
        val now = clock.instant()
        val refresh = ticket(tenantId)
        // La entrada se borra aunque la comprobación falle: no hay segundo intento.
        return tx.inTenant(tenantId) {
            val login = security.takeLogin(tenantId, fingerprint(ticket), now)?.takeIf { fingerprint(verifier) == it.challenge } ?: return@inTenant null
            val member = active(tenantId, login.memberId!!) ?: return@inTenant null
            val session = SsoSession(UUID.randomUUID(), member.id, login.strong, now, now + SsoSession.LENGTH)
            security.insertSession(tenantId, session, fingerprint(refresh))
            audit.record(member.toActor().entry(internal(tenantId), "session.company_started", "member", member.id))
            issue(tenantId, member, session, refresh, now)
        } ?: throw SessionEndedException()
    }

    suspend fun refresh(token: String): CompanySession {
        val tenantId = tenantOf(token) ?: throw SessionEndedException()
        val now = clock.instant()
        val next = ticket(tenantId)
        return tx.inTenant(tenantId) {
            val hash = fingerprint(token)
            val session = security.sessionByRefresh(tenantId, hash)
            if (session == null) {
                // Una clave ya cambiada vuelve a aparecer: alguien la copió. Se cierra la sesión entera.
                security.sessionByUsedRefresh(tenantId, hash)?.let { security.revokeSession(tenantId, it.id, now) }
                return@inTenant null
            }
            val member = active(tenantId, session.memberId)
            if (!session.alive(now) || member == null || security.provider(tenantId)?.active != true || !security.rotate(tenantId, session.id, hash, fingerprint(next))) return@inTenant null
            issue(tenantId, member, session, next, now)
        } ?: throw SessionEndedException()
    }

    /** Sin error si ya estaba cerrada. */
    suspend fun close(token: String) {
        val tenantId = tenantOf(token) ?: return
        tx.inTenant(tenantId) { security.sessionByRefresh(tenantId, fingerprint(token))?.let { security.revokeSession(tenantId, it.id, clock.instant()) } }
    }

    private suspend fun active(tenantId: UUID, memberId: UUID) = members.find(tenantId, memberId)?.takeIf { it.status == MemberStatus.ACTIVE && it.subject != null }

    private fun issue(tenantId: UUID, member: Member, session: SsoSession, refresh: String, now: Instant): CompanySession {
        val expires = minOf(now + TOKEN, session.expiresAt)
        return CompanySession(tokens.issue(tenantId, member.subject!!, session, expires), expires, refresh, session.expiresAt)
    }

    /** Todavía no hay sesión: actúa la propia persona al entrar. */
    private fun internal(tenantId: UUID) = Caller(tenantId, NOBODY, false, UUID.randomUUID().toString(), "")

    /** El espacio va delante: sin él, la base no deja buscar nada. */
    private fun ticket(tenantId: UUID) = "${tenantId.toString().replace("-", "")}.${random()}"
    private fun tenantOf(ticket: String) = TICKET_FORMAT.matchEntire(ticket)?.let { m -> m.groupValues[1].let { UUID.fromString("${it.take(8)}-${it.substring(8, 12)}-${it.substring(12, 16)}-${it.substring(16, 20)}-${it.drop(20)}") } }
    private fun random() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(RANDOM::nextBytes))
    private fun String.encoded() = URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")

    private companion object {
        val RANDOM = SecureRandom()
        val NOBODY = UUID(0, 0)
        val CODE = Regex("[a-z0-9][a-z0-9-]{1,38}[a-z0-9]")
        val CHALLENGE = Regex("[A-Za-z0-9_-]{43}")
        val TICKET_FORMAT = Regex("([0-9a-f]{32})\\.[A-Za-z0-9_-]{43}")
        val LOGIN: Duration = Duration.ofMinutes(10)
        val TICKET: Duration = Duration.ofMinutes(1)
        val TOKEN: Duration = Duration.ofMinutes(10)
    }
}
