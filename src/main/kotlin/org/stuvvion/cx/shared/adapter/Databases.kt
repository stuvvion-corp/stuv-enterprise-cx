package org.stuvvion.cx.shared.adapter

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.postgresql.PostgresqlConnectionConfiguration
import io.r2dbc.postgresql.PostgresqlConnectionFactory
import io.r2dbc.spi.ConnectionFactory
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.reactor.asCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import org.springframework.boot.r2dbc.metrics.ConnectionPoolMetrics
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.r2dbc.connection.R2dbcTransactionManager
import org.springframework.r2dbc.connection.lookup.AbstractRoutingConnectionFactory
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.ReactiveTransactionManager
import org.stuvvion.cx.shared.domain.WorkspaceUnavailableException
import reactor.core.publisher.Mono
import reactor.util.context.Context

/** Una base de datos para un solo espacio. */
data class DedicatedDatabase(val name: String, val tenantId: UUID, val host: String, val port: Int, val database: String) {
    companion object {
        /** nombre|espacio|servidor|puerto|base, separadas por «;». */
        fun parse(text: String): List<DedicatedDatabase> = text.split(';').filter { it.isNotBlank() }.map { entry ->
            val p = entry.trim().split('|').map(String::trim)
            require(p.size == 5 && p[0].matches(Regex("[a-z][a-z0-9-]{0,30}")) && p[2].isNotEmpty() && p[4].isNotEmpty()) { "CX_DEDICATED_DATABASES: cada base es nombre|espacio|servidor|puerto|base" }
            DedicatedDatabase(p[0], UUID.fromString(p[1]), p[2], p[3].toInt(), p[4])
        }.also { all -> require(all.distinctBy { it.name }.size == all.size && all.distinctBy { it.tenantId }.size == all.size) { "CX_DEDICATED_DATABASES: nombre o espacio repetido" } }
    }
}

/**
 * La base principal, que comparten los espacios, y las dedicadas a uno solo. Cada transacción va a la de su espacio; el resto de la aplicación no se entera.
 * Que una base dedicada falle solo afecta a su espacio: CX arranca sin ella y la vuelve a intentar.
 */
@Component
class Databases(
    primary: ConnectionFactory, environment: Environment, meters: MeterRegistry,
    @Value("\${cx.databases.dedicated}") dedicated: String, @Value("\${cx.databases.dedicated-pool-max}") poolMax: Int,
    @Value("\${spring.r2dbc.username}") private val user: String, @Value("\${spring.flyway.user}") private val migrator: String,
    @Value("\${spring.flyway.url}") private val primaryUrl: String, @Value("\${spring.flyway.password}") private val primaryPassword: String,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private class Home(val database: DedicatedDatabase, val pool: ConnectionPool, val migratorPassword: String)

    private val homes: Map<UUID, Home> = DedicatedDatabase.parse(dedicated).associate { d ->
        fun secret(suffix: String) = "CX_DB_${d.name.uppercase().replace('-', '_')}_$suffix".let { name ->
            requireNotNull(environment.getProperty(name)?.takeIf { it.isNotBlank() }) { "Falta $name, de la base dedicada «${d.name}»." }
        }
        d.tenantId to Home(d, pool(d, secret("PASSWORD"), poolMax), secret("MIGRATOR_PASSWORD"))
    }.onEach { (_, h) -> ConnectionPoolMetrics(h.pool, "dedicated-${h.database.name}", Tags.empty()).bindTo(meters) }

    /** Migradas y con su espacio dentro. */
    private val ready = ConcurrentHashMap.newKeySet<UUID>()
    /** Todavía no se han mudado: se les sigue atendiendo en la compartida. */
    private val staying = ConcurrentHashMap.newKeySet<UUID>()
    /** Hasta cuándo se deja en paz a una base que no respondió: esperarla cada segundo retrasaría a los demás espacios. */
    private val resting = ConcurrentHashMap<UUID, Long>()

    val routing: ConnectionFactory = object : AbstractRoutingConnectionFactory() {
        override fun determineCurrentLookupKey(): Mono<Any> = Mono.deferContextual { c -> Mono.justOrEmpty(c.getOrEmpty<Any>(HOME)) }
    }.apply {
        setDefaultTargetConnectionFactory(primary)
        setTargetConnectionFactories(homes.mapValues { it.value.pool })
        setLenientFallback(false)
        afterPropertiesSet()
    }

    private fun pool(d: DedicatedDatabase, password: String, max: Int) = ConnectionPool(
        ConnectionPoolConfiguration.builder(
            PostgresqlConnectionFactory(
                PostgresqlConnectionConfiguration.builder().host(d.host).port(d.port).database(d.database).username(user).password(password).connectTimeout(Duration.ofSeconds(3)).build(),
            ),
        ).initialSize(0).maxSize(max).maxAcquireTime(Duration.ofSeconds(5)).build(),
    )

    /** [alone] = fuera de la transacción en curso, que ya está atada a una base. */
    private suspend fun <T> at(home: UUID?, alone: Boolean = false, block: suspend () -> T): T {
        val context = if (alone) Context.empty() else currentCoroutineContext()[ReactorContext]?.context ?: Context.empty()
        return withContext((if (home == null) context.delete(HOME) else context.put(HOME, home)).asCoroutineContext()) { block() }
    }

    /** Ejecuta [block] contra la base de [tenantId]. */
    suspend fun <T> of(tenantId: UUID, block: suspend () -> T): T {
        if (homes.isEmpty()) return block()
        if (tenantId !in homes || tenantId in staying) return at(null, block = block)
        if (tenantId !in ready) throw WorkspaceUnavailableException()
        return at(tenantId, block = block)
    }

    /**
     * Repite [read] en todas las bases y se queda con lo que cada una dice de los espacios que viven en ella.
     * [complete] = si una base dedicada no responde, se avisa en lugar de callarlo.
     */
    suspend fun <T> everywhere(tenantOf: (T) -> UUID, complete: Boolean, read: suspend () -> List<T>): List<T> {
        if (homes.isEmpty()) return read()
        var missing = homes.keys.any { it !in ready && it !in staying }
        val found = coroutineScope {
            val shared = async { at(null, alone = true) { read() }.filter { row -> tenantOf(row).let { it !in homes || it in staying } } }
            val own = homes.keys.filter { it in ready }.map { tenant ->
                async {
                    if ((resting[tenant] ?: 0) > System.nanoTime()) return@async null
                    try {
                        withTimeout(ANSWER_MILLIS) { at(tenant, alone = true) { read() } }.filter { tenantOf(it) == tenant }.also { resting -= tenant }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        resting[tenant] = System.nanoTime() + REST_NANOS
                        log.error("dedicated database {} does not answer: {}", homes.getValue(tenant).database.name, e.javaClass.name)
                        null
                    }
                }
            }
            shared.await() + own.awaitAll().onEach { if (it == null) missing = true }.filterNotNull().flatten()
        }
        if (complete && missing && found.isEmpty()) throw WorkspaceUnavailableException()
        return found
    }

    /** Prepara las bases dedicadas que falten, y pasa a cada una a su espacio en cuanto se haya mudado. Bloquea: usa JDBC, como Flyway. */
    fun open(primary: Flyway) {
        for ((tenant, home) in homes) if (tenant !in ready) try {
            val d = home.database
            // Darle ya una base vacía a un espacio que tiene sus datos en la compartida lo partiría en dos.
            if (stillShared(tenant)) staying += tenant
            Flyway.configure().configuration(primary.configuration).dataSource("jdbc:postgresql://${d.host}:${d.port}/${d.database}?connectTimeout=5", migrator, home.migratorPassword).load().migrate()
            if (stillShared(tenant)) continue
            ready += tenant
            staying -= tenant
            log.info("dedicated database {} in use", d.name)
        } catch (e: Exception) {
            log.error("dedicated database {} not ready: {}", home.database.name, e.javaClass.name)
        }
    }

    val pending: Boolean get() = homes.keys.any { it !in ready }

    private fun stillShared(tenant: UUID): Boolean = DriverManager.getConnection(primaryUrl, migrator, primaryPassword).use { c ->
        c.prepareStatement("SELECT set_config('app.tenant_id', ?, false)").use { it.setString(1, tenant.toString()); it.execute() }
        c.prepareStatement("SELECT EXISTS (SELECT 1 FROM tenant WHERE id = ?) AND NOT EXISTS (SELECT 1 FROM tenant_closure WHERE tenant_id = ? AND reason = 'MOVED')").use { q ->
            q.setObject(1, tenant)
            q.setObject(2, tenant)
            q.executeQuery().use { it.next(); it.getBoolean(1) }
        }
    }

    override fun destroy() = homes.values.forEach { it.pool.dispose() }

    private companion object {
        const val HOME = "org.stuvvion.cx.home"
        const val ANSWER_MILLIS = 3_000L
        const val REST_NANOS = 30_000_000_000L
    }
}

@Configuration
class DatabasesConfig {
    @Bean fun databaseClient(databases: Databases): DatabaseClient = DatabaseClient.create(databases.routing)
    @Bean fun transactionManager(databases: Databases): ReactiveTransactionManager = R2dbcTransactionManager(databases.routing)
    /** Primero la principal; si falla, CX no arranca. */
    @Bean fun migrations(databases: Databases) = FlywayMigrationStrategy { primary -> primary.migrate(); databases.open(primary) }
}

@Component
@RunsIn(ProcessRole.WEB, ProcessRole.VOICE, ProcessRole.JOBS, ProcessRole.INGESTION)
class DatabasesSchedule(private val databases: Databases, private val flyway: Flyway) {
    @Scheduled(fixedDelayString = "\${cx.databases.retry-interval}", initialDelayString = "\${cx.databases.retry-interval}")
    suspend fun retry() { if (databases.pending) runInterruptible(Dispatchers.IO) { databases.open(flyway) } }
}

/**
 * Las pocas preguntas que se hacen sin saber el espacio: de quién es un número, o en qué espacios hay trabajo.
 * Van a funciones de PostgreSQL que solo devuelven el identificador, en todas las bases. Un espacio cerrado no aparece.
 */
@Component
class TenantSearch(private val db: DatabaseClient, private val databases: Databases, @Value("\${cx.jobs.only-tenants}") only: List<String>, @Value("\${cx.jobs.except-tenants}") except: List<String>) {
    private val only = ids(only)
    private val except = ids(except)
    private fun ids(texts: List<String>) = texts.filter { it.isNotBlank() }.map { UUID.fromString(it.trim()) }.toSet()

    /** Espacios con trabajo pendiente para este proceso. [function] recibe [key] como `:key`. */
    suspend fun withWork(function: String, key: Any? = null): List<UUID> =
        databases.everywhere({ it }, complete = false) { read(function, key) }.distinct().filter { (only.isEmpty() || it in only) && it !in except }

    /** El espacio al que pertenece [key], o null si no lo conoce nadie. Si una base no responde y podría ser suyo, se avisa; con [complete] false, se da por desconocido. */
    suspend fun owner(function: String, key: Any, complete: Boolean = true): UUID? = databases.everywhere({ it }, complete) { read(function, key) }.firstOrNull()

    private suspend fun read(function: String, key: Any?): List<UUID> = db.sql("SELECT DISTINCT t.id FROM $function AS t(id) WHERE t.id IS NOT NULL AND tenant_open(t.id)")
        .let { if (key == null) it else it.bind("key", key) }.map { r -> r.uuid("id") }.flow().toList()
}
