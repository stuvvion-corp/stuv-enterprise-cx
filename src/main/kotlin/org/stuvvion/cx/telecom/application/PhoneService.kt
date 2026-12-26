package org.stuvvion.cx.telecom.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.RecordingPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.application.ContentVault
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.telecom.api.LineView
import org.stuvvion.cx.telecom.domain.Configured
import org.stuvvion.cx.telecom.domain.TrunkPlan

/** [available] = hay un nodo de voz que responde. [device] = usuario del teléfono SIP propio, si lo tiene. */
data class PhoneStatus(val available: Boolean, val line: LineView?, val web: Boolean, val device: String?, val deviceAddress: String?)

/** Paso del audio por un servidor TURN, para redes que no dejan salir la voz de otra forma. La clave caduca sola. */
data class TurnAccess(val urls: List<String>, val username: String, val credential: String, val expiresAt: Instant)

/** Para abrir la línea desde el navegador. Vale un minuto. */
data class WebTicket(val url: String, val login: String, val password: String, val iceServers: List<String>, val turn: TurnAccess?)

/** Servidores TURN y el secreto que comparten con CX. Sin direcciones o sin secreto, no se usan. */
class TurnServers(private val urls: List<String>, private val secret: String) {
    /** Usuario con fecha de caducidad y su firma, como los espera coturn con `use-auth-secret`. */
    fun access(now: Instant): TurnAccess? {
        if (urls.isEmpty() || secret.isBlank()) return null
        val until = now + VALID
        val username = "${until.epochSecond}:${UUID.randomUUID()}"
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret.encodeToByteArray(), "HmacSHA1")) }
        return TurnAccess(urls, username, Base64.getEncoder().encodeToString(mac.doFinal(username.encodeToByteArray())), until)
    }

    /** Una jornada: la línea sigue abierta mientras la persona trabaja. */
    private companion object { val VALID: Duration = Duration.ofHours(12) }
}

/** La contraseña solo se ve al crearla. */
data class DeviceCredentials(val address: String, val username: String, val password: String)

/** Lo que la central necesita saber de quien abre una línea. */
data class LineLogin(val tenantId: UUID, val memberId: UUID, val password: String, val web: Boolean)
data class GatewayLogin(val trunk: Configured<TrunkPlan>, val secret: String?)

/** Conecta el teléfono de cada persona: el del navegador o uno SIP. */
class PhoneService(
    private val calls: CallRepository, private val config: TelecomConfigRepository, private val telephony: TelephonyService, private val switch: VoiceSwitch, private val box: SecretBox, private val voices: VoiceDirectory,
    private val people: Directory, private val gate: AccessGate, private val tx: TenantTransaction, private val audit: AuditTrail, private val clock: Clock, private val iceServers: List<String>,
    private val turn: TurnServers,
) {
    suspend fun status(caller: Caller): PhoneStatus = own(caller) { actor ->
        val node = node()
        PhoneStatus(box.ready && node != null, telephony.line(caller.tenantId, actor.memberId), node?.webUrl != null, calls.device(caller.tenantId, actor.memberId)?.username, node?.deviceAddress)
    }

    suspend fun ticket(caller: Caller): WebTicket = own(caller) { actor ->
        val url = usable().webUrl ?: throw ConflictException("El teléfono del navegador no está configurado en el servidor.")
        val user = "$WEB${caller.tenantId}.${actor.memberId}.${(clock.instant() + TICKET).epochSecond}"
        WebTicket(url, "$user@$DOMAIN", box.sign(user), iceServers, turn.access(clock.instant()))
    }

    /** Crea o renueva la credencial de un teléfono SIP; la anterior deja de valer. */
    suspend fun createDevice(caller: Caller): DeviceCredentials = own(caller) { actor ->
        val address = usable().deviceAddress ?: throw ConflictException("Los teléfonos SIP no están habilitados en el servidor.")
        val now = clock.instant()
        val username = DEVICE + UUID.randomUUID().toString().replace("-", "").take(12)
        val password = box.sign("${UUID.randomUUID()}$username").take(24)
        calls.saveDevice(caller.tenantId, Device(actor.memberId, username, box.seal(password, actor.memberId), now))
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, "telephony_device.created", "member", actor.memberId.toString(), null, mapOf("username" to username)))
        DeviceCredentials(address, username, password)
    }

    suspend fun disconnect(caller: Caller) = own(caller) { actor -> calls.line(caller.tenantId, actor.memberId)?.let { switch.order(it.node, Order.Hangup(it.channel)) } ?: Unit }

    // ---- lo que pregunta la central ----
    /** null = no puede entrar. Se comprueba el permiso en el momento: una persona suspendida no abre línea. */
    suspend fun login(username: String): LineLogin? {
        if (!box.ready) return null
        val login = if (username.startsWith(WEB)) webLogin(username) else deviceLogin(username)
        return login?.takeIf { l -> tx.inTenant(l.tenantId) { people.permissionsOf(l.tenantId, l.memberId).orEmpty().any { it in PHONE_USERS } } }
    }

    private fun webLogin(username: String): LineLogin? {
        val parts = username.removePrefix(WEB).split('.')
        val expires = parts.getOrNull(2)?.toLongOrNull() ?: return null
        if (parts.size != 3 || Instant.ofEpochSecond(expires) < clock.instant()) return null
        return runCatching { LineLogin(UUID.fromString(parts[0]), UUID.fromString(parts[1]), box.sign(username), true) }.getOrNull()
    }

    private suspend fun deviceLogin(username: String): LineLogin? {
        val tenant = voices.ofDevice(username) ?: return null
        val device = tx.inTenant(tenant) { calls.deviceNamed(tenant, username) } ?: return null
        return LineLogin(tenant, device.memberId, box.open(device.secret, device.memberId), false)
    }

    /** Las troncales activas de todos los espacios. */
    suspend fun gateways(): List<GatewayLogin> = voices.tenantsWith(VoiceWork.TRUNKS).flatMap { tenant ->
        tx.inTenant(tenant) {
            val secrets = config.trunkSecrets(tenant)
            config.trunks(tenant).filter { it.plan.active }.map { t -> GatewayLogin(t, secrets[t.id]?.takeIf { box.ready }?.let { box.open(it, t.id) }) }
        }
    }

    // ---- interno ----
    private fun node() = switch.nodes().firstOrNull { it.up }
    private fun usable(): VoiceNode = node()?.takeIf { box.ready } ?: throw ConflictException("La telefonía no está disponible en este momento.")

    /** Atender y escuchar llamadas son permisos distintos; cualquiera de los dos necesita teléfono. */
    private suspend fun <T> own(caller: Caller, action: suspend (Actor) -> T): T = gate.allowAny(caller, PHONE_USERS, action)

    private companion object {
        const val WEB = "web."
        const val DEVICE = "tel-"
        const val DOMAIN = "cx"
        val TICKET: Duration = Duration.ofMinutes(1)
        val PHONE_USERS = setOf(Permission.CONTACT_AGENT, Permission.CALLS_MONITOR)
    }
}

/** Borra las grabaciones y los mensajes del buzón que cumplieron su plazo. Queda constancia de que existieron. */
class RecordingRetention(
    private val calls: CallRepository, private val store: RecordingStore, private val voices: VoiceDirectory, private val policy: RecordingPolicy, private val tx: TenantTransaction,
    private val clock: Clock,
) {
    suspend fun run() {
        for (tenant in voices.tenantsWith(VoiceWork.RECORDINGS)) tx.inTenant(tenant) {
            val now = clock.instant()
            for (r in calls.recordingsBefore(tenant, now - Duration.ofDays(policy.recordingDays().toLong()), 500)) {
                store.delete(r.file)
                calls.markDeleted(tenant, r.id, now)
            }
            for (v in calls.voicemailsBefore(tenant, now - Duration.ofDays(policy.recordingDays().toLong()), 500)) {
                store.delete(v.file)
                calls.markVoicemailDeleted(tenant, v.id, now)
            }
        }
    }
}

/** Cifra cada grabación y cada mensaje del buzón cuando el nodo de voz termina de escribirla. */
class RecordingSealer(private val calls: CallRepository, private val store: RecordingStore, private val vault: ContentVault, private val voices: VoiceDirectory, private val tx: TenantTransaction, private val clock: Clock) {
    suspend fun run() {
        if (!vault.ready || !store.ready) return
        for (tenant in voices.tenantsWith(VoiceWork.RECORDINGS)) {
            for (r in tx.inTenant(tenant) { calls.unsealed(tenant, clock.instant() - Duration.ofDays(1), 200) }) {
                // Si se eliminó mientras se cifraba, el archivo cifrado no debe quedarse.
                if (store.seal(tenant, r.file) && !tx.inTenant(tenant) { calls.markSealed(tenant, r.id, clock.instant()) }) store.delete(r.file)
            }
            for (v in tx.inTenant(tenant) { calls.unsealedVoicemails(tenant, clock.instant() - Duration.ofDays(1), 200) }) {
                if (store.seal(tenant, v.file) && !tx.inTenant(tenant) { calls.markVoicemailSealed(tenant, v.id, clock.instant()) }) store.delete(v.file)
            }
        }
    }
}
