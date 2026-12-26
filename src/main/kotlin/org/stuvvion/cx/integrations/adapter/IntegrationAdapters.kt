package org.stuvvion.cx.integrations.adapter

import io.netty.resolver.AddressResolver
import io.netty.resolver.AddressResolverGroup
import io.netty.resolver.DefaultNameResolver
import io.netty.util.concurrent.EventExecutor
import io.netty.util.concurrent.Promise
import io.r2dbc.spi.Readable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Optional
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.cx.integrations.application.IntegrationRepository
import org.stuvvion.cx.integrations.application.IntegrationService
import org.stuvvion.cx.integrations.application.WebhookCourier
import org.stuvvion.cx.integrations.application.WebhookReply
import org.stuvvion.cx.integrations.application.WebhookSender
import org.stuvvion.cx.integrations.domain.Delivery
import org.stuvvion.cx.integrations.domain.DeliveryStatus
import org.stuvvion.cx.integrations.domain.Integration
import org.stuvvion.cx.integrations.domain.IntegrationPlan
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.bytes
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.internal
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InstitutionScope
import reactor.netty.http.client.HttpClient

@Repository
class R2dbcIntegrationRepository(private val db: DatabaseClient, private val search: TenantSearch) : IntegrationRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<Integration> =
        db.sql("SELECT * FROM integration i WHERE i.tenant_id = :tenant AND (:scope_all OR i.institution_id = ANY(:scope_ids)) ORDER BY lower(i.name)").bind("tenant", tenantId).bindScope(scope).map { r -> r.toIntegration() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): Integration? = db.sql("SELECT * FROM integration WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toIntegration() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, integration: Integration, secret: ByteArray) = db.sql(
        "INSERT INTO integration (id, tenant_id, institution_id, name, url, events, secret, active, created_by) VALUES (:id, :tenant, :institution, :name, :url, :events, :secret, :active, :by)",
    ).bindPlan(tenantId, integration).bind("secret", secret).bind("by", integration.createdBy).await()

    override suspend fun update(tenantId: UUID, integration: Integration): Boolean = db.sql(
        """UPDATE integration SET institution_id = :institution, name = :name, url = :url, events = :events, active = :active, version = version + 1,
           failing_since = CASE WHEN url = :url THEN failing_since END WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindPlan(tenantId, integration).bind("version", integration.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun setSecret(tenantId: UUID, id: UUID, secret: ByteArray) = db.sql("UPDATE integration SET secret = :secret WHERE tenant_id = :tenant AND id = :id").bind("secret", secret).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun secret(tenantId: UUID, id: UUID): ByteArray = db.sql("SELECT secret FROM integration WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.bytes("secret")!! }.awaitOne()

    override suspend fun listening(tenantId: UUID, event: String, institutionId: UUID?): List<UUID> =
        db.sql("SELECT id FROM integration WHERE tenant_id = :tenant AND active AND :event = ANY(events) AND (institution_id IS NULL OR institution_id = :institution)")
            .bind("tenant", tenantId).bind("event", event).bindOrNull("institution", institutionId).map { r -> r.uuid("id") }.flow().toList()

    override suspend fun mark(tenantId: UUID, id: UUID, ok: Boolean, at: Instant): Instant? {
        val before = db.sql("SELECT failing_since FROM integration WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> Optional.ofNullable(r.instantOrNull("failing_since")) }.awaitOne().orElse(null)
        db.sql("UPDATE integration SET failing_since = CASE WHEN :ok THEN NULL ELSE coalesce(failing_since, :at) END, last_ok_at = CASE WHEN :ok THEN :at ELSE last_ok_at END WHERE tenant_id = :tenant AND id = :id")
            .bind("ok", ok).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()
        return before
    }

    override suspend fun enqueue(tenantId: UUID, delivery: Delivery) = db.sql(
        "INSERT INTO integration_delivery (id, tenant_id, integration_id, type, body, status, next_attempt_at, created_at) VALUES (:id, :tenant, :integration, :type, :body, 'PENDING', :next, :at)",
    ).bind("id", delivery.id).bind("tenant", tenantId).bind("integration", delivery.integrationId).bind("type", delivery.type).bind("body", delivery.body).bind("next", delivery.nextAttemptAt!!.utc()).bind("at", delivery.createdAt.utc()).await()

    override suspend fun deliveries(tenantId: UUID, integrationId: UUID, limit: Int): List<Delivery> =
        db.sql("SELECT * FROM integration_delivery WHERE tenant_id = :tenant AND integration_id = :id ORDER BY created_at DESC, id LIMIT :limit").bind("tenant", tenantId).bind("id", integrationId).bind("limit", limit)
            .map { r -> r.toDelivery() }.flow().toList()

    override suspend fun delivery(tenantId: UUID, id: UUID): Delivery? = db.sql("SELECT * FROM integration_delivery WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toDelivery() }.awaitSingleOrNull()

    override suspend fun claim(tenantId: UUID, now: Instant, again: Instant): Delivery? = db.sql(
        """UPDATE integration_delivery SET attempts = attempts + 1, next_attempt_at = :again WHERE tenant_id = :tenant AND id = (
           SELECT id FROM integration_delivery WHERE tenant_id = :tenant AND status = 'PENDING' AND next_attempt_at <= :now ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *""",
    ).bind("tenant", tenantId).bind("now", now.utc()).bind("again", again.utc()).map { r -> r.toDelivery() }.awaitSingleOrNull()

    override suspend fun save(tenantId: UUID, delivery: Delivery) = db.sql(
        "UPDATE integration_delivery SET status = :status, attempts = :attempts, next_attempt_at = :next, response = :response, error = :error, finished_at = :finished WHERE tenant_id = :tenant AND id = :id",
    ).bind("status", delivery.status.name).bind("attempts", delivery.attempts).bindOrNull<OffsetDateTime>("next", delivery.nextAttemptAt?.utc()).bindOrNull("response", delivery.response).bindOrNull("error", delivery.error)
        .bindOrNull<OffsetDateTime>("finished", delivery.finishedAt?.utc()).bind("tenant", tenantId).bind("id", delivery.id).await()

    override suspend fun tenantsWithDueDeliveries(): List<UUID> = search.withWork("tenants_with_due_deliveries()")

    private fun DatabaseClient.GenericExecuteSpec.bindPlan(tenantId: UUID, i: Integration) = bind("id", i.id).bind("tenant", tenantId).bindOrNull("institution", i.plan.institutionId).bind("name", i.plan.name)
        .bind("url", i.plan.url).bind("events", i.plan.events.sorted().toTypedArray()).bind("active", i.plan.active)

    private fun Readable.toIntegration() = Integration(
        uuid("id"), IntegrationPlan(text("name"), text("url"), texts("events").toSet(), uuidOrNull("institution_id"), bool("active")), instantOrNull("failing_since"), instantOrNull("last_ok_at"), text("created_by"), long("version"),
    )

    private fun Readable.toDelivery() = Delivery(
        uuid("id"), uuid("integration_id"), text("type"), text("body"), DeliveryStatus.valueOf(text("status")), int("attempts"), instantOrNull("next_attempt_at"), intOrNull("response"), textOrNull("error"),
        instant("created_at"), instantOrNull("finished_at"),
    )
}

/**
 * Las direcciones las escribe una persona: nunca se llega a la red propia, ni siquiera si el nombre cambia de dirección entre la comprobación y la conexión.
 * No sigue redirecciones.
 */
@Component
class HttpWebhookSender(builder: WebClient.Builder, @Value("\${cx.integrations.allow-internal}") private val insecure: Boolean) : WebhookSender {
    private val web = builder.clone().clientConnector(ReactorClientHttpConnector(HttpClient.create().followRedirect(false).let { if (insecure) it else it.resolver(OutsideOnly) })).build()

    override suspend fun post(url: String, headers: Map<String, String>, body: String): WebhookReply = try {
        val address = URI(url)
        // Una dirección escrita con números no pasa por el resolutor.
        if (!insecure && withContext(Dispatchers.IO) { InetAddress.getAllByName(address.host) }.any { it.internal() }) WebhookReply(null, "la dirección es interna")
        else web.post().uri(address).contentType(MediaType.APPLICATION_JSON).headers { h -> headers.forEach(h::set) }.bodyValue(body)
            .exchangeToMono { r -> r.releaseBody().thenReturn(r.statusCode().value()) }.timeout(Duration.ofSeconds(10)).awaitSingle()
            .let { WebhookReply(it, if (it in 200..299) null else "respondió $it") }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        WebhookReply(null, if (e is UnknownHostException || e.cause is UnknownHostException) "no se encuentra la dirección" else "no hubo respuesta")
    }

    private object OutsideOnly : AddressResolverGroup<InetSocketAddress>() {
        override fun newResolver(executor: EventExecutor): AddressResolver<InetSocketAddress> = object : DefaultNameResolver(executor) {
            override fun doResolve(host: String, promise: Promise<InetAddress>) = resolve(host, promise) { it.first() }
            override fun doResolveAll(host: String, promise: Promise<MutableList<InetAddress>>) = resolve(host, promise) { it.toMutableList() }
            private fun <T> resolve(host: String, promise: Promise<T>, pick: (List<InetAddress>) -> T) {
                try {
                    val found = InetAddress.getAllByName(host).toList()
                    if (found.any { it.internal() }) promise.setFailure(UnknownHostException(host)) else promise.setSuccess(pick(found))
                } catch (e: UnknownHostException) {
                    promise.setFailure(e)
                }
            }
        }.asAddressResolver()
    }
}

data class SaveIntegrationRequest(val plan: IntegrationPlan, val version: Long)

@RestController
@RequestMapping("/api/v1/integrations")
class IntegrationController(private val integrations: IntegrationService) {
    @GetMapping suspend fun all(caller: Caller) = integrations.all(caller)
    @GetMapping("/options") suspend fun options(caller: Caller) = integrations.options(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody plan: IntegrationPlan) = integrations.create(caller, plan)
    @PutMapping("/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveIntegrationRequest) = integrations.update(caller, id, b.plan, b.version)
    @PostMapping("/{id}/secret") suspend fun rotate(caller: Caller, @PathVariable id: UUID) = integrations.rotate(caller, id)
    @PostMapping("/{id}/test") @ResponseStatus(HttpStatus.ACCEPTED) suspend fun test(caller: Caller, @PathVariable id: UUID) = integrations.test(caller, id)
    @GetMapping("/{id}/deliveries") suspend fun deliveries(caller: Caller, @PathVariable id: UUID, @RequestParam(defaultValue = "50") limit: Int) = integrations.deliveries(caller, id, limit)
    @PostMapping("/{id}/deliveries/{delivery}/retry") suspend fun retry(caller: Caller, @PathVariable id: UUID, @PathVariable delivery: UUID) = integrations.retry(caller, id, delivery)
}

@Component
@RunsIn(ProcessRole.JOBS)
class IntegrationSchedule(private val courier: WebhookCourier) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.integrations.interval}")
    suspend fun deliver() {
        try { courier.drain() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("webhook delivery failed: {}", e.javaClass.name) }
    }
}
