package org.stuvvion.cx.identity.application

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.api.PersonRef
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText

data class ApiKey(
    val id: UUID, val memberId: UUID, val name: String, val hint: String, val roles: List<PersonRef>, val createdBy: String, val createdAt: Instant, val expiresAt: Instant, val lastUsedAt: Instant?, val revokedAt: Instant?,
)
/** [secret] solo se muestra una vez. */
data class IssuedKey(val key: ApiKey, val secret: String)

interface ApiKeyRepository {
    suspend fun all(tenantId: UUID): List<ApiKey>
    suspend fun insert(tenantId: UUID, key: ApiKey, hash: ByteArray)
    suspend fun replace(tenantId: UUID, id: UUID, hash: ByteArray, hint: String, expiresAt: Instant)
    suspend fun revoke(tenantId: UUID, id: UUID, at: Instant)
    /** Espacio y sujeto de una clave vigente. Se consulta sin saber el tenant. */
    suspend fun identify(hash: ByteArray): Pair<UUID, UUID>?
}

/** Claves para que otros sistemas usen la API de CX. Cada una es una persona técnica con los roles que se le den: lo que hace queda en la auditoría a su nombre. */
class ApiKeyService(
    private val keys: ApiKeyRepository, private val members: MemberRepository, private val service: MemberService, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<ApiKey> = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { keys.all(caller.tenantId) }

    suspend fun create(caller: Caller, name: String, roleIds: Set<UUID>, days: Int): IssuedKey = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        requireDays(days)
        val roles = service.grantable(caller, actor, roleIds)
        if (roles.any { it.system }) throw ForbiddenOperationException("Una clave no puede tener el rol Administrador. Crea un rol con lo justo.")
        val id = UUID.randomUUID()
        val now = clock.instant()
        val title = requiredText(name, "Nombre", 80)
        val member = Member(UUID.randomUUID(), "clave-${id.toString().take(13)}@api.cx", title, UUID.randomUUID(), MemberStatus.ACTIVE, now, now, 1, roles, machine = true)
        members.insert(caller.tenantId, member)
        members.replaceRoles(caller.tenantId, member.id, roleIds)
        val secret = newSecret()
        val key = ApiKey(id, member.id, title, secret.takeLast(4), roles.map { PersonRef(it.id, it.name) }, actor.email, now, now + Duration.ofDays(days.toLong()), null, null)
        keys.insert(caller.tenantId, key, hash(secret))
        audit.record(actor.entry(caller, "api_key.created", "api_key", id, after = mapOf("name" to title, "roles" to key.roles.map { it.name }, "expiresAt" to key.expiresAt)))
        IssuedKey(key, secret)
    }

    /** La clave anterior deja de servir de inmediato. */
    suspend fun rotate(caller: Caller, id: UUID, days: Int): IssuedKey = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        requireDays(days)
        val key = active(caller, id)
        requireMine(caller, actor, key)
        val secret = newSecret()
        val next = key.copy(hint = secret.takeLast(4), expiresAt = clock.instant() + Duration.ofDays(days.toLong()))
        keys.replace(caller.tenantId, id, hash(secret), next.hint, next.expiresAt)
        audit.record(actor.entry(caller, "api_key.rotated", "api_key", id, after = mapOf("expiresAt" to next.expiresAt)))
        IssuedKey(next, secret)
    }

    suspend fun revoke(caller: Caller, id: UUID) = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        val key = active(caller, id)
        keys.revoke(caller.tenantId, id, clock.instant())
        members.find(caller.tenantId, key.memberId)?.let { members.update(caller.tenantId, it.copy(status = MemberStatus.SUSPENDED)) }
        audit.record(actor.entry(caller, "api_key.revoked", "api_key", id, before = mapOf("name" to key.name)))
    }

    private suspend fun active(caller: Caller, id: UUID): ApiKey {
        val key = keys.all(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa clave.")
        if (key.revokedAt != null) throw ConflictException("Esa clave está revocada.")
        return key
    }

    /** Quien recibe la clave puede lo que ella puede. */
    private suspend fun requireMine(caller: Caller, actor: Actor, key: ApiKey) {
        if (!actor.permissions.containsAll(members.find(caller.tenantId, key.memberId)!!.permissions)) throw ForbiddenOperationException("Esa clave tiene permisos que tú no tienes.")
    }

    private fun requireDays(days: Int) { if (days !in 1..730) throw InvalidInputException("Una clave dura de 1 a 730 días.") }
    private fun newSecret() = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(RANDOM::nextBytes))

    companion object {
        const val KEY_PREFIX = "cxk_"
        private val RANDOM = SecureRandom()
        fun hash(secret: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray())
    }
}
