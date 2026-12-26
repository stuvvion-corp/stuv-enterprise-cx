package org.stuvvion.cx.load

import com.github.dockerjava.api.async.ResultCallback
import com.github.dockerjava.api.model.Statistics
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.stuvvion.cx.support.FakeManagement
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/** Núcleos de cada pieza, para que la carga no le quite CPU a lo que se mide. Vacío = sin repartir. */
data class Cores(val app: String, val database: String, val generator: String) {
    companion object {
        /** «0,1/2/3» = CX / PostgreSQL / generador. */
        fun parse(text: String) = text.split('/').let { require(it.size == 3) { "cores=app/base/generador, por ejemplo 0,1/2/3" }; Cores(it[0], it[1], it[2]) }
    }
}

/** Gasto de CX y de PostgreSQL en un momento. */
data class Usage(val at: Long, val appCpu: Duration, val databaseCpu: Long, val generatorCpu: Duration, val commits: Long, val walBytes: Long, val walSyncs: Long)

fun cpuNanos(container: GenericContainer<*>): Long = stats(container).cpuStats.cpuUsage!!.totalUsage!!
fun memoryMegabytes(container: GenericContainer<*>): Long = stats(container).memoryStats.let { it.usage!! - (it.stats?.totalInactiveFile ?: it.stats?.inactiveFile ?: 0) } / 1_048_576
private fun stats(container: GenericContainer<*>): Statistics {
    val read = CompletableFuture<Statistics>()
    container.dockerClient.statsCmd(container.containerId).withNoStream(true).exec(object : ResultCallback.Adapter<Statistics>() {
        override fun onNext(value: Statistics) { read.complete(value) }
    })
    return read.get(10, TimeUnit.SECONDS)
}

fun pin(container: GenericContainer<*>, cores: String) { if (cores.isNotBlank()) container.withCreateContainerCmdModifier { it.hostConfig!!.withCpusetCpus(cores) } }

/**
 * CX tal como se despliega (el jar, en su propio proceso) con PostgreSQL 17, los dos roles y sus límites de producción (db/init), y Management simulado.
 * [processes] = los papeles de cada proceso; todos arrancan a la vez y comparten los núcleos de CX. Las personas se reparten entre los que atienden la web.
 * A diferencia de las pruebas de integración, PostgreSQL escribe a disco de verdad en cada transacción.
 */
class Lab(jar: String, private val cores: Cores, pool: Int, organization: UUID, telephonyNode: String?, processes: List<String>) : AutoCloseable {
    private val database = GenericContainer(DockerImageName.parse("postgres:17-alpine")).withExposedPorts(5432)
        .withEnv(mapOf("POSTGRES_PASSWORD" to PASSWORD, "DB_PASSWORD" to PASSWORD, "DB_MIGRATOR_PASSWORD" to PASSWORD))
        .withCopyFileToContainer(MountableFile.forHostPath("db/init/01-roles.sh", 0b111_101_101), "/docker-entrypoint-initdb.d/01-roles.sh")
        .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements").withSharedMemorySize(256L * 1_048_576)
        .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
    private class App(val process: Process, val port: Int, val web: Boolean, val log: Path)
    private val apps: List<App>
    private val next = AtomicInteger()
    /** Cada lectura da el siguiente proceso: quien la guarda se queda con él, como con un proxy que reparte por persona. */
    val url: String get() = apps.filter { it.web }.let { "http://127.0.0.1:${it[next.getAndIncrement() % it.size].port}" }

    init {
        pin(database, cores.database)
        database.start()
        if (cores.generator.isNotBlank()) ProcessBuilder("taskset", "-a", "-p", "-c", cores.generator, "${ProcessHandle.current().pid()}").start().waitFor()
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // Las mismas opciones que el Dockerfile, con memoria fija para que el resultado no dependa de la máquina.
        val command = listOf(java, "-Xmx1536m", "-XX:+ExitOnOutOfMemoryError", "-XX:+UseG1GC", "-jar", jar)
        apps = processes.map { roles ->
            val port = ServerSocket(0).use { it.localPort }
            val log = Files.createTempFile("cx-carga", ".log")
            val process = ProcessBuilder(if (cores.app.isBlank()) command else listOf("taskset", "-c", cores.app) + command).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
                environment() += mapOf(
                    "CX_ROLES" to roles,
                    "DB_HOST" to database.host, "DB_PORT" to "${database.firstMappedPort}", "DB_PASSWORD" to PASSWORD, "DB_MIGRATOR_PASSWORD" to PASSWORD, "DB_POOL_MAX" to "$pool",
                    "MANAGEMENT_API_URL" to FakeManagement.url, "MANAGEMENT_JWKS_URI" to "${FakeManagement.url}/.well-known/jwks.json", "PORT" to "$port", "CX_ALLOWED_ORGANIZATIONS" to "$organization",
                    "CX_TELEPHONY_NODES" to telephonyNode.orEmpty(), "CX_TELEPHONY_ESL_PASSWORD" to PASSWORD, "CX_TELEPHONY_KEY" to Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
                )
            }.start()
            App(process, port, "web" in roles, log)
        }
        Runtime.getRuntime().addShutdownHook(Thread { apps.forEach { it.process.destroyForcibly() } })
        apps.forEach(::waitUntilReady)
    }

    private fun waitUntilReady(app: App) {
        val http = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${app.port}/actuator/health/readiness")).timeout(Duration.ofSeconds(2)).build()
        repeat(120) {
            check(app.process.isAlive) { "CX no arrancó. Registro: ${app.log}" }
            if (runCatching { http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() }.getOrNull() == 200) return
            Thread.sleep(500)
        }
        error("CX no respondió a tiempo. Registro: ${app.log}")
    }

    fun <T> sql(user: String = "stuvcx_app", action: (Connection) -> T): T =
        DriverManager.getConnection("jdbc:postgresql://${database.host}:${database.firstMappedPort}/stuvcx", user, PASSWORD).use(action)

    fun number(query: String, tenant: UUID? = null): Long = sql(if (tenant == null) "postgres" else "stuvcx_app") { c ->
        if (tenant != null) c.createStatement().execute("SELECT set_config('app.tenant_id', '$tenant', false)")
        c.createStatement().executeQuery(query).use { it.next(); it.getLong(1) }
    }

    fun usage() = Usage(
        System.nanoTime(), apps.map { it.process.toHandle().info().totalCpuDuration().get() }.reduce(Duration::plus), cpuNanos(database), ProcessHandle.current().info().totalCpuDuration().get(),
        number("SELECT xact_commit FROM pg_stat_database WHERE datname = 'stuvcx'"), number("SELECT wal_bytes FROM pg_stat_wal"), number("SELECT wal_sync FROM pg_stat_wal"),
    )

    fun forgetQueries() { sql("postgres") { it.createStatement().execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements; SELECT pg_stat_statements_reset()") } }

    /** Las consultas que más tiempo de PostgreSQL se llevaron desde [forgetQueries]. */
    fun costliest(limit: Int = 10): String = sql("postgres") { c ->
        c.createStatement().executeQuery(
            """SELECT round((100 * total_exec_time / sum(total_exec_time) OVER ())::numeric, 1), calls, round(mean_exec_time::numeric, 2), rows / greatest(calls, 1), regexp_replace(query, '\s+', ' ', 'g')
               FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT $limit""",
        ).use { r -> generateSequence { if (r.next()) "  ${r.getString(1)} %  n=${r.getString(2)}  ${r.getString(3)} ms  filas=${r.getString(4)}  ${r.getString(5).take(180)}" else null }.joinToString("\n") }
    }

    /** Memoria residente de CX, en MB (solo Linux). */
    fun appMemory(): Long = apps.sumOf { app -> File("/proc/${app.process.pid()}/status").useLines { lines -> lines.first { it.startsWith("VmRSS") }.filter(Char::isDigit).toLong() / 1024 } }
    fun databaseMemory(): Long = memoryMegabytes(database)

    override fun close() {
        apps.forEach { it.process.destroy() }
        apps.forEach { if (!it.process.waitFor(20, TimeUnit.SECONDS)) it.process.destroyForcibly() }
        database.stop()
    }

    private companion object { const val PASSWORD = "solo-carga" }
}
