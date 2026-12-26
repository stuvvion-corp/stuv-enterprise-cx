package org.stuvvion.cx.ingestion.application

import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.ingestion.domain.Batch
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ChannelPlan
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** [apiKey] solo llega al crear la clave: después no se puede volver a ver. */
data class ChannelView(val channel: IntakeChannel, val apiKey: String? = null) { override fun toString() = "ChannelView(${channel.id})" }
/** Qué canales tiene listos el servidor. [sftpAddress] null = SFTP sin configurar. */
data class ChannelSupport(val sftpAddress: String?, val sftpFingerprint: String?, val email: Boolean, val antivirus: Boolean)

/** Canales por los que una institución entrega archivos sin entrar a la aplicación. Cada uno pertenece a una sola institución: un archivo nunca dice de quién es. */
class ChannelService(
    private val channels: IntakeChannelRepository, private val batches: BatchRepository, private val templates: TemplateRepository, private val directory: IngestionDirectory, private val intake: IntakeService, private val spool: Spool, private val secrets: ChannelSecrets,
    private val keys: PublicKeyCheck, private val institutions: Institutions, private val gate: AccessGate, private val tx: TenantTransaction, private val audit: AuditTrail, private val clock: Clock,
) {
    private val random = SecureRandom()

    suspend fun all(caller: Caller): List<IntakeChannel> = gate.allow(caller, Permission.INGESTION_CHANNELS) { actor ->
        val scope = institutions.scope(caller, actor)
        channels.all(caller.tenantId).filter { scope.sees(it.institutionId) }.map { it.shown() }
    }

    /** [secret] es la contraseña del buzón o, para entrar al servidor SFTP de un banco, su contraseña o una clave privada; null al editar la deja como está. */
    suspend fun create(caller: Caller, institutionId: UUID, kind: Channel, plan: ChannelPlan, secret: String?): ChannelView = gate.allow(caller, Permission.INGESTION_CHANNELS) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val checked = checked(caller, institutionId, kind, plan)
        if (kind == Channel.EMAIL && secret.isNullOrEmpty()) throw InvalidInputException("Escribe la contraseña del buzón.")
        if (kind == Channel.SFTP_PULL && secret.isNullOrEmpty()) throw InvalidInputException("Escribe la contraseña o la clave privada con la que se entra al servidor.")
        val id = UUID.randomUUID()
        val apiKey = if (kind == Channel.API) newKey() else null
        val handle = when (kind) { Channel.API -> fingerprint(apiKey!!); Channel.SFTP -> "sftp-" + letters(10); else -> null }
        val channel = IntakeChannel(id, institutionId, kind, checked, true, handle, secret != null && kind.polled, actor.memberId, actor.email, null, null, 1)
        channels.insert(caller.tenantId, channel, sealed(kind, secret, id))
        record(caller, actor, "intake_channel.created", id, after = snapshot(channel))
        ChannelView(channel.shown(), apiKey)
    }

    suspend fun update(caller: Caller, id: UUID, plan: ChannelPlan, active: Boolean, secret: String?, version: Long): ChannelView = gate.allow(caller, Permission.INGESTION_CHANNELS) { actor ->
        val before = visible(caller, actor, id)
        val checked = checked(caller, before.institutionId, before.kind, plan)
        // Con otro servidor o usuario, la contraseña guardada no se envía: hay que escribirla de nuevo.
        if (before.kind.polled && secret.isNullOrEmpty() && (checked.host != before.plan.host || checked.port != before.plan.port || checked.username != before.plan.username)) {
            throw InvalidInputException("Cambiaste el servidor o el usuario: escribe también su contraseña.")
        }
        val after = before.copy(plan = checked, active = active, ownerId = actor.memberId, ownerEmail = actor.email, version = version)
        if (!channels.update(caller.tenantId, after, sealed(before.kind, secret, id))) throw staleVersion()
        record(caller, actor, "intake_channel.updated", id, snapshot(before), snapshot(after) + ("secretChanged" to !secret.isNullOrEmpty()))
        ChannelView(after.copy(version = version + 1).shown())
    }

    /** La clave anterior deja de servir al momento. */
    suspend fun rotateKey(caller: Caller, id: UUID, version: Long): ChannelView = gate.allow(caller, Permission.INGESTION_CHANNELS) { actor ->
        val before = visible(caller, actor, id)
        if (before.kind != Channel.API) throw InvalidInputException("Solo los canales de API tienen clave.")
        val apiKey = newKey()
        val after = before.copy(handle = fingerprint(apiKey), ownerId = actor.memberId, ownerEmail = actor.email, version = version)
        if (!channels.update(caller.tenantId, after, null)) throw staleVersion()
        record(caller, actor, "intake_channel.key_rotated", id)
        ChannelView(after.copy(version = version + 1).shown(), apiKey)
    }

    // ---- lo que usan los canales ----
    /** Canal activo de esa clave, o null. */
    suspend fun byKey(apiKey: String): Pair<UUID, IntakeChannel>? = if (apiKey.length !in 20..100) null else identify(Channel.API, fingerprint(apiKey))

    suspend fun identify(kind: Channel, handle: String): Pair<UUID, IntakeChannel>? {
        val (tenantId, id) = directory.channel(kind, handle) ?: return null
        return tx.inTenant(tenantId) { channels.find(tenantId, id) }?.takeIf { it.active }?.let { tenantId to it }
    }

    /** El canal se vuelve a leer: pudo desactivarse mientras llegaba el archivo. */
    suspend fun deliver(tenantId: UUID, channelId: UUID, name: String, sender: String?, content: Flow<ByteArray>, distrust: String? = null): Batch = spool.receive(content) { file ->
        tx.inTenant(tenantId) {
            val channel = channels.find(tenantId, channelId)?.takeIf { it.active } ?: throw ConflictException("El canal está desactivado.")
            channels.used(tenantId, channelId, clock.instant(), null)
            intake.accept(channel.arrival(tenantId, name, sender ?: channel.plan.name, distrust), file)
        }
    }

    /** Cómo va un lote que entregó este mismo canal. */
    suspend fun delivered(tenantId: UUID, channelId: UUID, batchId: UUID): BatchSummary? = tx.inTenant(tenantId) { batches.summary(tenantId, batchId)?.takeIf { it.batch.channelId == channelId } }

    // ---- interno ----
    private suspend fun checked(caller: Caller, institutionId: UUID, kind: Channel, plan: ChannelPlan): ChannelPlan {
        val checked = plan.checked(kind)
        checked.publicKeys.firstOrNull { !keys.valid(it) }?.let { throw InvalidInputException("Una de las claves públicas SSH no es válida. Se admiten Ed25519, ECDSA y RSA de 2048 bits o más.") }
        checked.templateId?.let { t ->
            if (templates.find(caller.tenantId, t)?.takeIf { it.institutionId == institutionId } == null) throw InvalidInputException("La plantilla no existe o es de otra institución.")
        }
        return checked
    }

    private fun sealed(kind: Channel, secret: String?, id: UUID): ByteArray? {
        if (!kind.polled || secret.isNullOrEmpty()) return null
        if (kind == Channel.SFTP_PULL && secret.trimStart().startsWith("-----BEGIN")) {
            if (secret.length > 16_000 || !keys.validPrivate(secret)) throw InvalidInputException("La clave privada no es válida o está protegida con contraseña.")
        } else if (secret.length > 200 || secret.any { it.isISOControl() }) throw InvalidInputException("La contraseña admite hasta 200 caracteres.")
        if (!secrets.ready) throw ConflictException("El servidor no tiene clave para guardar contraseñas. Falta configurarla.")
        return secrets.seal(secret, id)
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): IntakeChannel =
        channels.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese canal.")

    /** La huella de una clave no le sirve a nadie fuera del servidor. */
    private fun IntakeChannel.shown() = if (kind == Channel.API) copy(handle = null) else this

    private fun newKey() = "cxk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
    private fun letters(n: Int) = (1..n).map { "abcdefghijkmnpqrstuvwxyz23456789"[random.nextInt(32)] }.joinToString("")

    private fun snapshot(c: IntakeChannel) = mapOf(
        "name" to c.plan.name, "kind" to c.kind.name, "institutionId" to c.institutionId, "active" to c.active, "templateId" to c.plan.templateId, "keys" to c.plan.publicKeys.size, "host" to c.plan.host, "hostKey" to c.plan.hostKey, "pattern" to c.plan.pattern, "senders" to c.plan.senders,
    )
    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "intake_channel", id.toString(), before, after))
}
