package org.stuvvion.cx.identity.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.identity.domain.AccessRule
import org.stuvvion.cx.identity.domain.CompanyIdentity
import org.stuvvion.cx.identity.domain.SecondStep
import org.stuvvion.cx.identity.domain.SsoLogin
import org.stuvvion.cx.identity.domain.SsoProvider
import org.stuvvion.cx.identity.domain.SsoSession

/** Lo que decide si una sesión puede seguir. Se lee en cada petición, de una vez. [companySession] null = no entró con su empresa, o esa sesión no existe. */
class AccessFacts(val secondStep: Boolean, val provenAt: Instant?, val rules: List<AccessRule>, val provider: SsoProvider?, val companySession: SsoSession?)

data class ConfigVersion(val version: Long, val plan: Any, val createdBy: String, val createdAt: Instant)

interface AccessSecurityRepository {
    /** Solo las reglas y el proveedor activos. */
    suspend fun facts(tenantId: UUID, memberId: UUID, sessionKey: String, companySession: UUID?): AccessFacts

    // ---- verificación en dos pasos ----
    /** Bloquea la fila hasta el fin de la transacción: dos intentos a la vez no se saltan el tope. */
    suspend fun lockSecondStep(tenantId: UUID, memberId: UUID): SecondStep
    suspend fun secondStepActive(tenantId: UUID, memberId: UUID): Boolean
    suspend fun save(tenantId: UUID, step: SecondStep)
    suspend fun removeSecondStep(tenantId: UUID, memberId: UUID)
    suspend fun replaceRecoveryCodes(tenantId: UUID, memberId: UUID, hashes: List<String>)
    /** false si no existe o ya se usó. */
    suspend fun useRecoveryCode(tenantId: UUID, memberId: UUID, hash: String): Boolean
    suspend fun recoveryCodes(tenantId: UUID, memberId: UUID): Int
    suspend fun prove(tenantId: UUID, memberId: UUID, sessionKey: String, at: Instant)

    // ---- reglas ----
    suspend fun rules(tenantId: UUID): List<AccessRule>
    suspend fun insert(tenantId: UUID, rule: AccessRule, by: String, at: Instant)
    /** false si la versión ya no es la de [rule]. */
    suspend fun update(tenantId: UUID, rule: AccessRule, by: String, at: Instant): Boolean
    suspend fun ruleVersions(tenantId: UUID, id: UUID): List<ConfigVersion>

    // ---- proveedor de la empresa ----
    suspend fun provider(tenantId: UUID): SsoProvider?
    suspend fun saveProvider(tenantId: UUID, provider: SsoProvider, by: String, at: Instant): Boolean
    suspend fun providerVersions(tenantId: UUID): List<ConfigVersion>
    suspend fun linkedMember(tenantId: UUID, issuer: String, subject: String): UUID?
    /** La persona ya está vinculada a una cuenta de [issuer]. */
    suspend fun linked(tenantId: UUID, issuer: String, memberId: UUID): Boolean
    suspend fun link(tenantId: UUID, issuer: String, subject: String, memberId: UUID, at: Instant)
    suspend fun unlink(tenantId: UUID, memberId: UUID)

    suspend fun insertLogin(login: SsoLogin, stateHash: String, now: Instant)
    /** Una entrada que todavía espera la respuesta del proveedor. */
    suspend fun findLogin(tenantId: UUID, stateHash: String, now: Instant): SsoLogin?
    /** false si otra petición ya la completó. */
    suspend fun completeLogin(tenantId: UUID, stateHash: String, ticketHash: String, memberId: UUID, strong: Boolean, expiresAt: Instant): Boolean
    /** Entrega la entrada y la borra. */
    suspend fun takeLogin(tenantId: UUID, ticketHash: String, now: Instant): SsoLogin?

    suspend fun insertSession(tenantId: UUID, session: SsoSession, refreshHash: String)
    suspend fun sessionByRefresh(tenantId: UUID, refreshHash: String): SsoSession?
    /** false si otra petición ya la renovó. */
    suspend fun rotate(tenantId: UUID, sessionId: UUID, from: String, to: String): Boolean
    /** La sesión a la que perteneció una clave de renovación ya cambiada. */
    suspend fun sessionByUsedRefresh(tenantId: UUID, refreshHash: String): SsoSession?
    suspend fun revokeSession(tenantId: UUID, sessionId: UUID, at: Instant)
    /** null = las de todo el espacio. */
    suspend fun revokeSessions(tenantId: UUID, memberId: UUID?, at: Instant)
}

/** Sin sesión todavía: solo dice a qué espacio pertenece un código en uso. */
interface SpaceDirectory {
    suspend fun tenantOf(code: String): UUID?
}

/** Direcciones que publica el proveedor. */
data class OidcEndpoints(val issuer: String, val authorization: String, val token: String, val keys: String, val secretInBody: Boolean)

/** Habla con el proveedor de identidad de una empresa. Nunca sigue direcciones internas. */
interface OidcClient {
    suspend fun discover(issuer: String): OidcEndpoints
    /** Cambia el código por la identidad y comprueba su firma, su destinatario, su caducidad y [nonce]. */
    suspend fun identify(endpoints: OidcEndpoints, clientId: String, secret: String, code: String, verifier: String, redirectUri: String, nonce: String): CompanyIdentity
}

/** Firma los tokens de quien entra con su empresa. */
interface CompanyTokens {
    fun issue(tenantId: UUID, subject: UUID, session: SsoSession, expiresAt: Instant): String
}
