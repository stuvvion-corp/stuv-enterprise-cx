package org.stuvvion.cx.load

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Se deja de subir cuando se pasa de aquí: el p95 de docs/arquitectura.md y un 1 % de errores. */
private const val MAX_P95 = 500.0
private const val MAX_ERRORS = 0.01

fun option(name: String, default: String): String = System.getProperty(name)?.takeIf { it.isNotBlank() } ?: default

/** Pruebas de carga en local (docs/capacidad.md). Cada escalón se calienta, se mide durante `hold` segundos y se escribe en build/reports/load. */
fun main() {
    val scenario = option("scenario", "desk")
    val hold = option("hold", "30").toInt()
    val table = when (scenario) {
        "desk" -> desks(steps("100,200,400,600,800"), hold, telephony = false)
        "dialer" -> desks(steps("50,100,200,300,400"), hold, telephony = true)
        "media" -> media(steps("25,50,100,150,200"), hold, option("phone", "sip"))
        else -> error("scenario = desk, dialer o media")
    }
    val report = Files.createDirectories(Path.of(option("report", "build/reports/load"))).resolve("$scenario.csv")
    Files.writeString(report, table.csv())
    println("\n${table.markdown()}\n\n$report")
    // Netty y el nodo simulado dejan hilos abiertos.
    System.exit(0)
}

private fun steps(default: String) = option("steps", default).split(',').map { it.trim().toInt() }

/** [telephony] = el marcador automático llama y el nodo simulado contesta; sin él, cada persona llama en vista previa con un teléfono externo. */
private fun desks(steps: List<Int>, hold: Int, telephony: Boolean): Table {
    val measures = Measures()
    val tenant = UUID.randomUUID()
    val node = if (telephony) SimulatedNode(measures) else null
    val table = Table(
        "agentes", "peticiones/s", "p50 ms", "p95 ms", "p99 ms", "errores %", "cerradas/min", "en vivo p95 ms", "llamadas a la vez", "conectar p95 ms", "abandono %", "CPU CX", "CPU PG", "CPU generador", "RAM CX MB", "RAM PG MB",
        "transacciones/s", "WAL KB/s", "fsync/s", "eventos pendientes",
    )
    Lab(option("jar", "build/libs/stuv-enterprise-cx.jar"), Cores.parse(option("cores", "//")), option("pool", "10").toInt(), tenant, node?.address, option("processes", "web,voice,jobs,ingestion").split('/')).use { lab ->
        runBlocking {
            val center = Center(lab, measures, tenant, steps.max(), customers = option("customers", "20000").toInt())
            center.prepare()
            if (telephony) center.trunk("203.0.113.10") // dirección de documentación: el nodo es simulado y no sale nada a la red
            center.campaign(*if (telephony) arrayOf("strategy" to "POWER", "linesPerAgent" to 1, "recorded" to true) else emptyArray())
            withContext(Dispatchers.Default) {
                val crowd = CoroutineScope(coroutineContext)
                var present = 0
                for (step in steps) {
                    for ((id, session) in center.members.subList(present, step)) {
                        node?.openLine(tenant, id)
                        crowd.launch { Agent(session, center, measures, telephony).work() }
                    }
                    repeat(step / SUPERVISED - present / SUPERVISED) { crowd.launch { supervise(center.admin) } }
                    present = step
                    delay(WARM_UP)
                    if (!table.window(step, hold, lab, measures, node, tenant)) break
                }
                crowd.coroutineContext.cancelChildren()
            }
        }
    }
    return table
}

/** false = se pasó del límite y no tiene sentido subir más. */
private suspend fun Table.window(agents: Int, hold: Int, lab: Lab, measures: Measures, node: SimulatedNode?, tenant: UUID): Boolean {
    lab.forgetQueries()
    val before = lab.usage()
    measures.start()
    var open = 0L
    repeat(hold) { delay(1_000); open += node?.open ?: 0 }
    measures.stop()
    val after = lab.usage()
    val seconds = (after.at - before.at) / 1e9
    val own = STEPS.map(measures::of)
    val requests = own.sumOf { it.samples }
    val desk = measures.of("consulta")
    val errors = measures.countedWith("error ")
    val share = errors.values.sum().toDouble() / requests.coerceAtLeast(1)
    val answered = measures.counted("contestadas")
    add(
        agents, requests / seconds, desk.p50, desk.p95, desk.p99, share * 100, measures.counted("cerradas") * 60 / seconds, measures.of("en vivo").p95,
        if (node == null) "-" else open / hold, measures.of("contestó→conectado").p95, if (answered == 0L) Double.NaN else measures.counted("abandonadas") * 100.0 / answered,
        (after.appCpu - before.appCpu).toNanos() / 1e9 / seconds, (after.databaseCpu - before.databaseCpu) / 1e9 / seconds, (after.generatorCpu - before.generatorCpu).toNanos() / 1e9 / seconds,
        lab.appMemory(), lab.databaseMemory(), (after.commits - before.commits) / seconds, (after.walBytes - before.walBytes) / 1024 / seconds, (after.walSyncs - before.walSyncs) / seconds,
        lab.number("SELECT count(*) FROM outbox_event WHERE status = 'PENDING'", tenant),
    )
    if (errors.isNotEmpty()) println("  errores: $errors")
    if (measures.counted("fuera de línea") > 0) println("  volvieron a ponerse disponibles: ${measures.counted("fuera de línea")}")
    println("  " + STEPS.zip(own).filter { it.second.samples > 0 }.joinToString { (name, s) -> "$name n=${s.samples} p95=${"%.0f".format(s.p95)}" })
    println("  consultas más caras:\n${lab.costliest()}")
    return desk.p95 <= MAX_P95 && share <= MAX_ERRORS
}

private val STEPS = listOf("consulta", "estado", "ficha de la llamada", "aceptar", "colgar", "tipificar", "en vivo")
private const val SUPERVISED = 20
/** Lo que tardan en entrar y en completar la primera llamada. */
private const val WARM_UP = 60_000L
