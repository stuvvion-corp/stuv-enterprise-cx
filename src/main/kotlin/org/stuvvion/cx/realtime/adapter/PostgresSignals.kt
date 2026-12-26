package org.stuvvion.cx.realtime.adapter

import io.micrometer.core.instrument.MeterRegistry
import io.r2dbc.postgresql.api.PostgresqlConnection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.reactive.TransactionSynchronization
import org.springframework.transaction.reactive.TransactionSynchronizationManager
import org.stuvvion.cx.realtime.api.Signal
import org.stuvvion.cx.realtime.api.Signals
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.realtime.application.LiveHub
import org.stuvvion.cx.realtime.application.TenantSignal
import reactor.core.publisher.Mono

/** Junta los avisos de una transacción y los entrega cuando se confirma. */
@Component
class CommittedSignals(private val bus: PostgresSignalBus) : Signals {
    override suspend fun changed(tenantId: UUID, vararg signals: Signal) {
        val all = signals.map { TenantSignal(tenantId, it) }
        val transaction = try { TransactionSynchronizationManager.forCurrentTransaction().awaitSingleOrNull() } catch (_: NoTransactionException) { null }
        if (transaction == null || !transaction.isSynchronizationActive) return bus.publish(all)
        val pending = transaction.synchronizations.filterIsInstance<Pending>().firstOrNull() ?: Pending().also(transaction::registerSynchronization)
        pending.signals += all
    }

    private inner class Pending : TransactionSynchronization {
        val signals = LinkedHashSet<TenantSignal>()
        override fun afterCommit(): Mono<Void> = Mono.fromRunnable { bus.publish(signals) }
    }
}

/**
 * Lleva los avisos a todas las réplicas con NOTIFY, por dos conexiones propias a la base principal, fuera del pool y de las transacciones: NOTIFY pone en fila los COMMIT de toda la base.
 * Los avisos seguidos viajan juntos. Aquí se entregan al momento, sin esperar a PostgreSQL. Si la conexión cae se pierden avisos, no datos: al volver, todos miran de nuevo, y mientras
 * tanto cada conexión sigue mirando cada pocos segundos.
 */
@Component
class PostgresSignalBus(
    private val hub: LiveHub, private val meters: MeterRegistry,
    @Value("\${spring.r2dbc.url}") private val url: String, @Value("\${spring.r2dbc.username}") private val user: String, @Value("\${spring.r2dbc.password}") private val password: String,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val me = UUID.randomUUID().toString()
    private val outgoing = Channel<TenantSignal>(CAPACITY)
    @Volatile private var scope: CoroutineScope? = null

    fun publish(signals: Collection<TenantSignal>) {
        hub.deliver(signals)
        // Sin sitio, el aviso se pierde para las demás réplicas: mejor eso que frenar el trabajo.
        for (s in signals) if (outgoing.trySend(s).isFailure) meters.counter("cx.realtime.signals.lost").increment()
    }

    override fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { s ->
            s.launch { connected("listen") { listen(it) } }
            s.launch { connected("notify") { send(it) } }
        }
    }
    override fun stop() { scope?.cancel(); scope = null }
    override fun isRunning() = scope != null

    private suspend fun connected(task: String, work: suspend (PostgresqlConnection) -> Unit) {
        while (true) {
            var connection: PostgresqlConnection? = null
            try {
                val options = ConnectionFactoryOptions.parse(url).mutate().option(ConnectionFactoryOptions.USER, user).option(ConnectionFactoryOptions.PASSWORD, password).build()
                connection = Mono.from(ConnectionFactories.get(options).create()).awaitSingle() as PostgresqlConnection
                work(connection)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("realtime {} failed: {}", task, e.javaClass.name)
            } finally {
                connection?.close()?.subscribe({}, {})
            }
            delay(RETRY.toMillis())
        }
    }

    private suspend fun listen(connection: PostgresqlConnection) {
        connection.createStatement("LISTEN $CHANNEL").execute().asFlow().collect { it.rowsUpdated.awaitFirstOrNull() }
        hub.wakeAll()
        connection.notifications.asFlow().collect { n -> n.parameter?.let(::read)?.let(hub::deliver) }
        error("notifications ended")
    }

    private suspend fun send(connection: PostgresqlConnection) {
        while (true) {
            val batch = linkedSetOf(outgoing.receive())
            delay(GATHER.toMillis())
            while (batch.size < BATCH) batch += outgoing.tryReceive().getOrNull() ?: break
            connection.createStatement("SELECT pg_notify($1, $2)").bind("$1", CHANNEL).bind("$2", write(batch)).execute().asFlow().collect { r -> r.map { _, _ -> true }.awaitFirstOrNull() }
        }
    }

    // Una línea por aviso; la primera dice quién lo manda.
    private fun write(batch: Collection<TenantSignal>) =
        (listOf(me) + batch.map { (tenant, s) -> "$tenant ${s.topic} ${s.audience ?: "-"} ${s.atMost ?: "-"}" }).joinToString("\n")

    private fun read(text: String): List<TenantSignal> {
        val lines = text.split('\n')
        if (lines.first() == me) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            // Una réplica de otra versión puede mandar temas que esta no conoce.
            runCatching { line.split(' ').let { (tenant, topic, audience, most) -> TenantSignal(UUID.fromString(tenant), Signal(Topic.valueOf(topic), audience.takeIf { it != "-" }?.let(UUID::fromString), most.toIntOrNull())) } }.getOrNull()
        }
    }

    private companion object {
        const val CHANNEL = "cx_realtime"
        const val CAPACITY = 10_000
        /** Cada aviso ocupa menos de 100 bytes y NOTIFY admite 8.000. */
        const val BATCH = 75
        val GATHER: Duration = Duration.ofMillis(50)
        val RETRY: Duration = Duration.ofSeconds(3)
    }
}
