package org.stuvvion.cx.integrations.application

import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.integrations.api.Integrations
import org.stuvvion.cx.integrations.domain.Delivery
import org.stuvvion.cx.integrations.domain.DeliveryStatus
import org.stuvvion.cx.integrations.domain.Integration
import org.stuvvion.cx.integrations.domain.IntegrationPlan
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** [secret] solo se muestra al crearla o al cambiarla. */
data class IssuedSecret(val integration: Integration, val secret: String)
data class IntegrationOptions(val events: Map<String, String>)

interface IntegrationRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<Integration>
    suspend fun find(tenantId: UUID, id: UUID): Integration?
    suspend fun insert(tenantId: UUID, integration: Integration, secret: ByteArray)
    suspend fun update(tenantId: UUID, integration: Integration): Boolean
    suspend fun setSecret(tenantId: UUID, id: UUID, secret: ByteArray)
    suspend fun secret(tenantId: UUID, id: UUID): ByteArray
    /** Las activas que esperan ese evento en esa institución. */
    suspend fun listening(tenantId: UUID, event: String, institutionId: UUID?): List<UUID>
    /** Devuelve desde cuándo fallaba, si fallaba. */
    suspend fun mark(tenantId: UUID, id: UUID, ok: Boolean, at: Instant): Instant?

    suspend fun enqueue(tenantId: UUID, delivery: Delivery)
    suspend fun deliveries(tenantId: UUID, integrationId: UUID, limit: Int): List<Delivery>
    suspend fun delivery(tenantId: UUID, id: UUID): Delivery?
    /** Toma la siguiente pendiente: suma el intento y la aparta hasta [again], por si este proceso se corta. */
    suspend fun claim(tenantId: UUID, now: Instant, again: Instant): Delivery?
    suspend fun save(tenantId: UUID, delivery: Delivery)
    suspend fun tenantsWithDueDeliveries(): List<UUID>
}

/** Cómo contestó el otro sistema. [status] null = no se pudo hablar con él. */
data class WebhookReply(val status: Int?, val error: String?) { val ok get() = status in 200..299 }

fun interface WebhookSender {
    suspend fun post(url: String, headers: Map<String, String>, body: String): WebhookReply
}

/** Registro de integraciones: a quién se avisa, de qué y cómo va. */
class IntegrationService(
    private val integrations: IntegrationRepository, private val institutions: Institutions, private val box: SecretBox, private val catalog: Map<String, String>, private val gate: AccessGate,
    private val audit: AuditTrail, private val writer: (Any) -> String, private val clock: Clock, private val insecure: Boolean,
) : Integrations, EventConsumer {
    override val name = "integrations.webhooks"
    override val types = catalog.keys

    suspend fun options(caller: Caller): IntegrationOptions = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { IntegrationOptions(catalog) }

    suspend fun all(caller: Caller): List<Integration> = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor -> integrations.all(caller.tenantId, institutions.scope(caller, actor)) }

    suspend fun create(caller: Caller, plan: IntegrationPlan): IssuedSecret = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        if (!box.ready) throw ConflictException("Falta la clave de cifrado en el servidor (CX_TELEPHONY_KEY).")
        val integration = Integration(UUID.randomUUID(), checked(caller, actor, plan), null, null, actor.email, 1)
        val secret = newSecret()
        integrations.insert(caller.tenantId, integration, box.seal(secret, integration.id))
        record(caller, actor, "integration.created", integration, null)
        IssuedSecret(integration, secret)
    }

    suspend fun update(caller: Caller, id: UUID, plan: IntegrationPlan, version: Long): Integration = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        val after = before.copy(plan = checked(caller, actor, plan), version = version)
        if (!integrations.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, "integration.updated", after, before)
        after.copy(version = version + 1)
    }

    /** La clave anterior deja de servir de inmediato. */
    suspend fun rotate(caller: Caller, id: UUID): IssuedSecret = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        val integration = visible(caller, actor, id)
        val secret = newSecret()
        integrations.setSecret(caller.tenantId, id, box.seal(secret, id))
        record(caller, actor, "integration.secret_rotated", integration, null)
        IssuedSecret(integration, secret)
    }

    suspend fun deliveries(caller: Caller, id: UUID, limit: Int): List<Delivery> = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor -> integrations.deliveries(caller.tenantId, visible(caller, actor, id).id, limit.coerceIn(1, 200)) }

    /** Envía un mensaje de prueba por el mismo camino que los demás. */
    suspend fun test(caller: Caller, id: UUID): Delivery = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        val integration = visible(caller, actor, id)
        if (!integration.plan.active) throw ConflictException("Activa la integración para probarla.")
        queue(caller.tenantId, id, "test", UUID.randomUUID(), id, clock.instant(), mapOf("detail" to "Prueba enviada desde STUV Enterprise CX"))
    }

    suspend fun retry(caller: Caller, id: UUID, deliveryId: UUID): Delivery = gate.allow(caller, Permission.INTEGRATIONS_MANAGE) { actor ->
        visible(caller, actor, id)
        val delivery = integrations.delivery(caller.tenantId, deliveryId)?.takeIf { it.integrationId == id } ?: throw NotFoundException("No existe ese envío.")
        if (delivery.status != DeliveryStatus.FAILED) throw ConflictException("Solo se reintenta lo que falló.")
        delivery.copy(status = DeliveryStatus.PENDING, attempts = 0, nextAttemptAt = clock.instant(), finishedAt = null).also { integrations.save(caller.tenantId, it) }
    }

    // ---- para otros contextos ----
    override suspend fun usable(tenantId: UUID, institutionId: UUID?) =
        integrations.all(tenantId, InstitutionScope(true, emptySet())).filter { it.plan.active && (it.plan.institutionId == null || it.plan.institutionId == institutionId) }.associate { it.id to it.plan.name }

    override suspend fun send(tenantId: UUID, id: UUID, type: String, entityId: UUID, data: Map<String, Any?>): Boolean {
        if (integrations.find(tenantId, id)?.plan?.active != true) return false
        queue(tenantId, id, type, UUID.randomUUID(), entityId, clock.instant(), data)
        return true
    }

    override suspend fun handle(event: DomainEvent) {
        val institution = event.payload["institutionId"]?.let { UUID.fromString(it.toString()) }
        for (id in integrations.listening(event.tenantId, event.type, institution)) queue(event.tenantId, id, event.type, event.id, event.entityId, event.occurredAt ?: clock.instant(), event.payload - "runId")
    }

    // ---- interno ----
    /** [eventId] permite a quien recibe descartar repetidos: el envío es al menos una vez. */
    private suspend fun queue(tenantId: UUID, integrationId: UUID, type: String, eventId: UUID, entityId: UUID, at: Instant, data: Map<String, Any?>): Delivery {
        val now = clock.instant()
        val body = writer(mapOf("id" to eventId, "type" to type, "occurredAt" to at.toString(), "entityId" to entityId, "data" to data))
        return Delivery(UUID.randomUUID(), integrationId, type, body, DeliveryStatus.PENDING, 0, now, null, null, now, null).also { integrations.enqueue(tenantId, it) }
    }

    /** Sin institución recibe los datos de todas: solo la configura quien las ve todas. */
    private suspend fun checked(caller: Caller, actor: Actor, plan: IntegrationPlan): IntegrationPlan {
        institutions.requireUsable(caller, actor, plan.institutionId)
        if (plan.institutionId == null && !institutions.scope(caller, actor).all) throw ForbiddenOperationException("Esta integración recibiría datos de todas las instituciones y tú no las ves todas. Elige una.")
        return plan.checked(catalog.keys, insecure)
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Integration {
        val scope = institutions.scope(caller, actor)
        return integrations.find(caller.tenantId, id)?.takeIf { if (it.plan.institutionId == null) scope.all else scope.sees(it.plan.institutionId) } ?: throw NotFoundException("No existe esa integración.")
    }

    private fun newSecret() = "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(RANDOM::nextBytes))

    private suspend fun record(caller: Caller, actor: Actor, action: String, after: Integration, before: Integration?) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "integration", after.id.toString(), before?.let(::snapshot), snapshot(after)))

    private fun snapshot(i: Integration) = mapOf("name" to i.plan.name, "url" to i.plan.url, "events" to i.plan.events.sorted(), "active" to i.plan.active, "institutionId" to i.plan.institutionId)

    private companion object { val RANDOM = SecureRandom() }
}

/** Entrega lo que está en cola. La petición va fuera de la transacción: un sistema lento no retiene conexiones. */
class WebhookCourier(
    private val integrations: IntegrationRepository, private val sender: WebhookSender, private val box: SecretBox, private val notices: Notices, private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun drain() {
        for (tenant in integrations.tenantsWithDueDeliveries()) for (i in 1..BATCH) if (!deliverNext(tenant)) break
    }

    private suspend fun deliverNext(tenantId: UUID): Boolean {
        val now = clock.instant()
        val (delivery, integration, secret) = tx.inTenant(tenantId) {
            integrations.claim(tenantId, now, now + Duration.ofMinutes(2))?.let { d -> Triple(d, integrations.find(tenantId, d.integrationId)!!, box.open(integrations.secret(tenantId, d.integrationId), d.integrationId)) }
        } ?: return false
        val reply = if (!integration.plan.active) WebhookReply(null, "La integración está desactivada.") else sender.post(integration.plan.url, signed(delivery, secret, now), delivery.body)
        tx.inTenant(tenantId) { finish(tenantId, delivery, integration, reply) }
        return true
    }

    private suspend fun finish(tenantId: UUID, delivery: Delivery, integration: Integration, reply: WebhookReply) {
        val now = clock.instant()
        val giveUp = delivery.attempts >= MAX_ATTEMPTS || !integration.plan.active
        integrations.save(
            tenantId,
            when {
                reply.ok -> delivery.copy(status = DeliveryStatus.SENT, nextAttemptAt = null, response = reply.status, error = null, finishedAt = now)
                giveUp -> delivery.copy(status = DeliveryStatus.FAILED, nextAttemptAt = null, response = reply.status, error = reply.error, finishedAt = now)
                else -> delivery.copy(nextAttemptAt = now + Duration.ofSeconds(minOf(10L shl (2 * (delivery.attempts - 1)), 21_600)), response = reply.status, error = reply.error)
            },
        )
        if (!integration.plan.active) return
        val before = integrations.mark(tenantId, integration.id, reply.ok, now)
        if (!reply.ok && before == null) notices.tellThoseWith(
            tenantId, Permission.INTEGRATIONS_MANAGE, integration.plan.institutionId, "La integración «${integration.plan.name}» no responde: ${reply.error}. CX lo seguirá intentando.", NoticeSubject("integration", integration.id),
        )
    }

    /** Quien recibe calcula el HMAC-SHA256 de «momento.cuerpo» con la clave y lo compara. */
    private fun signed(delivery: Delivery, secret: String, now: Instant): Map<String, String> {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }.doFinal("${now.epochSecond}.${delivery.body}".toByteArray())
        return mapOf("X-Cx-Delivery" to delivery.id.toString(), "X-Cx-Event" to delivery.type, "X-Cx-Signature" to "t=${now.epochSecond},v1=${HexFormat.of().formatHex(mac)}")
    }

    private companion object {
        const val BATCH = 50
        const val MAX_ATTEMPTS = 9
    }
}
