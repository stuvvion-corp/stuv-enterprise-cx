package org.stuvvion.cx.intelligence.domain

import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.stuvvion.cx.shared.domain.ConflictException

/** [lingers] = cuánto sigue abierto un hallazgo que ya no se repite. Una anomalía ocurre un día y no vuelve a verse al siguiente. */
enum class FindingKind(val label: String, val area: Area, val lingers: Duration) {
    CONTACT_ANOMALY("Comportamiento fuera de lo normal", Area.CONTACT_CENTER, Duration.ofDays(7)),
    MARKETING_ANOMALY("Comportamiento fuera de lo normal", Area.MARKETING, Duration.ofDays(7)),
    SALES_ANOMALY("Comportamiento fuera de lo normal", Area.SALES, Duration.ofDays(7)),
    OPERATIONS_ANOMALY("Comportamiento fuera de lo normal", Area.OPERATIONS, Duration.ofDays(7)),
    REVENUE_ANOMALY("Comportamiento fuera de lo normal", Area.REVENUE, Duration.ofDays(7)),
    IMPORT_ANOMALY("Comportamiento fuera de lo normal", Area.DATA_QUALITY, Duration.ofDays(7)),
    CALL_WINDOW("Mejor franja para llamar", Area.CONTACT_CENTER, Duration.ZERO),
    USELESS_ATTEMPTS("Intentos que no rinden", Area.CONTACT_CENTER, Duration.ZERO),
    WEAK_CAMPAIGN("Campaña por debajo de las demás", Area.MARKETING, Duration.ZERO),
    BACKLOG("Trabajo que se acumula", Area.OPERATIONS, Duration.ZERO),
    STUCK_STATUS("Operaciones detenidas", Area.OPERATIONS, Duration.ZERO),
    UNMAPPED_STATUS("Estados del banco sin equivalencia", Area.OPERATIONS, Duration.ZERO),
    RECONCILIATION_RATE("Conciliación con más diferencias de lo habitual", Area.OPERATIONS, Duration.ZERO),
    REPEATED_DIFFERENCE("La misma diferencia se repite", Area.OPERATIONS, Duration.ZERO),
    UNBILLED("Activadas que no se cobran", Area.REVENUE, Duration.ZERO),
    REJECTED_ROWS("Archivos con muchos rechazos", Area.DATA_QUALITY, Duration.ZERO),
    UNREACHABLE("Clientes sin forma de contacto", Area.DATA_QUALITY, Duration.ZERO),
    PENDING_DUPLICATES("Duplicados sin revisar", Area.DATA_QUALITY, Duration.ZERO),
}

enum class Severity { LOW, MEDIUM, HIGH }

/** Un dato que respalda el hallazgo. [value] ya viene escrito para leerlo. */
data class Evidence(val label: String, val value: String)

/** Algo que el sistema vio. [key] lo identifica mientras siga abierto: volver a verlo no crea otro. */
data class Observation(
    val kind: FindingKind, val institutionId: UUID?, val key: String, val severity: Severity, val title: String, val detail: String, val advice: String, val method: String, val evidence: List<Evidence>, val subjectId: UUID? = null,
)

enum class FindingStatus { OPEN, ACCEPTED, DISMISSED, EXPIRED }

/** Una recomendación y lo que una persona decidió. CX nunca la aplica por su cuenta. */
data class Finding(
    val id: UUID, val seen: Observation, val firstSeenAt: Instant, val lastSeenAt: Instant, val status: FindingStatus = FindingStatus.OPEN, val note: String? = null, val taskId: UUID? = null,
    val closedAt: Instant? = null, val closedBy: String? = null, val version: Long = 1,
) {
    fun close(status: FindingStatus, note: String?, taskId: UUID?, by: String, at: Instant): Finding {
        if (this.status != FindingStatus.OPEN) throw ConflictException("Ese hallazgo ya se cerró.")
        return copy(status = status, note = note, taskId = taskId, closedBy = by, closedAt = at)
    }
}

/** Días en que no se vuelve a avisar de lo mismo. A lo aceptado se le da tiempo para que surta efecto. */
fun silence(status: FindingStatus): Duration = when (status) {
    FindingStatus.DISMISSED -> Duration.ofDays(30)
    FindingStatus.ACCEPTED -> Duration.ofDays(14)
    else -> Duration.ZERO
}

// ---- anomalías ----

/** Indicadores que se vigilan. [floor] = la menor diferencia que importa, en su propia unidad. [volume] = cuántos casos hacen falta para que una proporción diga algo. */
enum class Watched(val kpi: Kpi, val kind: FindingKind, val floor: Double, val volume: Int = 0) {
    CALLS(Kpi.CALLS, FindingKind.CONTACT_ANOMALY, 20.0), SERVICE_LEVEL(Kpi.SERVICE_LEVEL, FindingKind.CONTACT_ANOMALY, 10.0, 30), ABANDONMENT(Kpi.ABANDONMENT, FindingKind.CONTACT_ANOMALY, 5.0, 30),
    HANDLE_TIME(Kpi.HANDLE_TIME, FindingKind.CONTACT_ANOMALY, 30.0, 30), SUCCESS_RATE(Kpi.SUCCESS_RATE, FindingKind.CONTACT_ANOMALY, 5.0, 50), CHATS(Kpi.CHATS, FindingKind.CONTACT_ANOMALY, 20.0),
    LEADS(Kpi.LEADS, FindingKind.MARKETING_ANOMALY, 10.0), SALES(Kpi.SALES, FindingKind.SALES_ANOMALY, 10.0), SALES_AMOUNT(Kpi.SALES_AMOUNT, FindingKind.SALES_ANOMALY, 500.0),
    TASKS(Kpi.TASKS, FindingKind.OPERATIONS_ANOMALY, 20.0), ACTIVATED(Kpi.ACTIVATED, FindingKind.OPERATIONS_ANOMALY, 10.0), EXCEPTIONS(Kpi.EXCEPTIONS, FindingKind.OPERATIONS_ANOMALY, 10.0),
    CHARGED(Kpi.CHARGED, FindingKind.REVENUE_ANOMALY, 500.0), REJECTED(Kpi.REJECTED, FindingKind.IMPORT_ANOMALY, 10.0, 100),
}

/** [values] por día; un día sin datos es cero para lo que se suma y no existe para una proporción. */
data class DailySeries(val institutionId: UUID?, val values: Map<LocalDate, Map<Metric, BigDecimal>>)

/** Compara [day] con los mismos días de la semana de las 8 anteriores. La mediana no se deja arrastrar por un feriado o por otra anomalía. */
fun anomaly(watched: Watched, series: DailySeries, day: LocalDate): Observation? {
    val kpi = watched.kpi
    val firstDay = series.values.keys.minOrNull() ?: return null
    fun at(d: LocalDate): Double? {
        val sums = series.values[d].orEmpty()
        if (kpi.over != null && (sums[kpi.over]?.toDouble() ?: 0.0) < watched.volume) return null
        return kpi.value(sums)?.toDouble()
    }
    val today = at(day) ?: return null
    val before = (1L..8L).map { day.minusWeeks(it) }.filter { it >= firstDay }.mapNotNull(::at)
    if (before.size < 5) return null
    val usual = median(before)
    val spread = max(1.4826 * median(before.map { abs(it - usual) }), if (kpi.over == null) max(0.1 * usual, if (kpi.format == Format.COUNT) sqrt(usual) else 0.0) else watched.floor / 3)
    val gap = today - usual
    if (abs(gap) < watched.floor || spread <= 0 || abs(gap) < 3.5 * spread) return null
    val bad = kpi.upIsGood != null && kpi.upIsGood != gap > 0
    return Observation(
        watched.kind, series.institutionId, "${watched.name}:$day", if (!bad) Severity.LOW else if (abs(gap) >= 6 * spread) Severity.HIGH else Severity.MEDIUM,
        "${kpi.label}: ${kpi.show(today)} el ${day.written()}, ${if (gap > 0) "por encima" else "por debajo"} de lo habitual", "Lo habitual los ${weekday(day)} es ${kpi.show(usual)}.",
        "Comprueba si hubo un feriado, una campaña o un fallo ese día antes de sacar conclusiones.", "Mediana y desviación mediana de los ${before.size} ${weekday(day)} anteriores; se avisa a partir de 3,5 desviaciones.",
        listOf(Evidence(kpi.label, kpi.show(today)), Evidence("Habitual", kpi.show(usual)), Evidence("Entre", "${kpi.show(before.min())} y ${kpi.show(before.max())}")),
    )
}

// ---- comparaciones ----

/** Intervalo de Wilson al 95 % de una proporción, de 0 a 1. */
fun interval(hits: Long, total: Long): ClosedFloatingPointRange<Double> {
    if (total == 0L) return 0.0..1.0
    val p = hits.toDouble() / total
    val z = 1.96
    val center = p + z * z / (2 * total)
    val half = z * sqrt(p * (1 - p) / total + z * z / (4.0 * total * total))
    val scale = 1 + z * z / total
    return ((center - half) / scale).coerceAtLeast(0.0)..((center + half) / scale).coerceAtMost(1.0)
}

/** Llamadas salientes de una campaña, por hora local de inicio. */
data class HourTally(val hour: Int, val calls: Long, val reached: Long)
data class CampaignHours(val campaignId: UUID, val institutionId: UUID?, val name: String, val hours: List<HourTally>)

fun callWindow(c: CampaignHours): Observation? {
    val calls = c.hours.sumOf { it.calls }
    val reached = c.hours.sumOf { it.reached }
    if (calls < 300) return null
    val all = interval(reached, calls)
    val good = c.hours.filter { it.calls >= 40 && interval(it.reached, it.calls).start > all.endInclusive }.sortedBy { it.hour }
    val share = good.sumOf { it.calls }.toDouble() / calls
    // Si ya se llama sobre todo a esas horas, no hay nada que recomendar.
    if (good.isEmpty() || share > 0.4) return null
    val hours = good.joinToString { "${it.hour}:00 a ${it.hour + 1}:00" }
    val rate = good.sumOf { it.reached }.toDouble() / good.sumOf { it.calls }
    return Observation(
        FindingKind.CALL_WINDOW, c.institutionId, "window:${c.campaignId}", Severity.MEDIUM, "«${c.name}» contacta mejor de $hours", "En esa franja se contacta al ${percent(rate)}, frente al ${percent(reached.toDouble() / calls)} de toda la campaña.",
        "Concentra más llamadas en esa franja con el horario de la campaña.", "Llamadas salientes tipificadas de los últimos 60 días. La diferencia supera el margen de error del 95 %.",
        listOf(Evidence("Llamadas analizadas", "$calls"), Evidence("Llamadas en esa franja", percent(share))) + good.map { Evidence("${it.hour}:00", "${it.reached} contactos de ${it.calls} llamadas") }, c.campaignId,
    )
}

/** [attempt] = cuántas veces se había llamado ya a ese contacto, contando esta. */
data class AttemptTally(val attempt: Int, val calls: Long, val reached: Long)
data class CampaignAttempts(val campaignId: UUID, val institutionId: UUID?, val name: String, val maxAttempts: Int, val attempts: List<AttemptTally>)

fun uselessAttempts(c: CampaignAttempts): Observation? {
    val limit = (2 until c.maxAttempts).firstOrNull { cut ->
        val later = c.attempts.filter { it.attempt > cut }
        val calls = later.sumOf { it.calls }
        calls >= 150 && interval(later.sumOf { it.reached }, calls).endInclusive < 0.05
    } ?: return null
    val later = c.attempts.filter { it.attempt > limit }
    val calls = later.sumOf { it.calls }
    return Observation(
        FindingKind.USELESS_ATTEMPTS, c.institutionId, "attempts:${c.campaignId}", Severity.LOW, "«${c.name}» casi no contacta a nadie después del intento $limit", "De $calls llamadas a partir del intento ${limit + 1}, ${later.sumOf { it.reached }} llegaron a la persona.",
        "Baja el máximo de intentos de ${c.maxAttempts} a $limit y dedica ese tiempo a contactos nuevos.", "Llamadas tipificadas de los últimos 60 días, por número de intento. Con un 95 % de confianza, el contacto a partir de ahí es menor del 5 %.",
        c.attempts.sortedBy { it.attempt }.take(12).map { Evidence("Intento ${it.attempt}", "${it.reached} contactos de ${it.calls} llamadas") }, c.campaignId,
    )
}

data class CampaignYield(val campaignId: UUID, val institutionId: UUID?, val name: String, val active: Boolean, val budget: BigDecimal, val leads: Long, val converted: Long)

/** [all] = las campañas de una misma institución. */
fun weakCampaigns(all: List<CampaignYield>): List<Observation> = all.mapNotNull { c ->
    val others = all.filter { it !== c }
    val leads = others.sumOf { it.leads }
    val converted = others.sumOf { it.converted }
    if (!c.active || c.leads < 50 || leads < 50 || converted < 5 || interval(c.converted, c.leads).endInclusive >= interval(converted, leads).start) return@mapNotNull null
    val cost = if (c.budget.signum() > 0) listOf(Evidence("Presupuesto", money(c.budget)), Evidence("Presupuesto por conversión", if (c.converted == 0L) "sin conversiones" else money(c.budget.divide(BigDecimal(c.converted), 2, java.math.RoundingMode.HALF_UP)))) else emptyList()
    Observation(
        FindingKind.WEAK_CAMPAIGN, c.institutionId, "weak:${c.campaignId}", Severity.MEDIUM, "«${c.name}» convierte menos que las demás campañas", "Convirtió el ${percent(c.converted.toDouble() / c.leads)} de sus leads; las demás, el ${percent(converted.toDouble() / leads)}.",
        "Revisa a quién llega y qué promete antes de seguir invirtiendo en ella.", "Leads terminados que entraron en los últimos 180 días. La diferencia supera el margen de error del 95 %.",
        listOf(Evidence("Leads terminados", "${c.leads}"), Evidence("Convertidos", "${c.converted}")) + cost, c.campaignId,
    )
}

// ---- operación ----

/** Últimas cuatro semanas de una cola de trabajo. */
data class QueueFlow(val queueId: UUID, val institutionId: UUID?, val name: String, val created: Long, val closed: Long, val open: Long, val overdue: Long)

fun backlog(q: QueueFlow): Observation? {
    if (q.open < 15 || q.created < 1.15 * q.closed) return null
    val late = q.overdue.toDouble() / q.open
    val days = if (q.closed == 0L) null else (q.open * 28.0 / q.closed).roundToInt()
    return Observation(
        FindingKind.BACKLOG, q.institutionId, "backlog:${q.queueId}:${q.institutionId}", if (late >= 0.3) Severity.HIGH else Severity.MEDIUM, "«${q.name}» recibe más trabajo del que termina",
        "En cuatro semanas entraron ${q.created} tareas y se cerraron ${q.closed}." + (days?.let { " Al ritmo actual, vaciar la cola llevaría $it días sin recibir nada nuevo." } ?: ""),
        "Suma personas a la cola, repártela o revisa si todas las tareas que crea un flujo hacen falta.", "Tareas creadas y cerradas en los últimos 28 días.",
        listOf(Evidence("Abiertas", "${q.open}"), Evidence("Vencidas", "${q.overdue} (${percent(late)})"), Evidence("Creadas", "${q.created}"), Evidence("Cerradas", "${q.closed}")), q.queueId,
    )
}

/** [usualDays] = en cuántos días salió de ese estado el 90 % de las operaciones; [measured] = de cuántas se sabe. [stuck] = las que llevan más del doble. */
data class StatusDwell(val statusId: UUID, val institutionId: UUID?, val name: String, val usualDays: Double, val measured: Long, val open: Long, val stuck: Long, val oldestDays: Long)

fun stuckStatus(s: StatusDwell): Observation? {
    if (s.measured < 20 || s.stuck < 5) return null
    return Observation(
        FindingKind.STUCK_STATUS, s.institutionId, "stuck:${s.statusId}:${s.institutionId}", if (s.stuck * 2 >= s.open && s.stuck >= 20) Severity.HIGH else Severity.MEDIUM, "${s.stuck} operaciones llevan demasiado tiempo en «${s.name}»",
        "Nueve de cada diez salen de ese estado en ${s.usualDays.roundToInt()} días o menos. Estas llevan más del doble.", "Pide al banco el estado de esas operaciones o abre una tarea para hacerles seguimiento.",
        "Tiempo que ${s.measured} operaciones del último año pasaron en ese estado, según las fechas del banco.", listOf(Evidence("En ese estado", "${s.open}"), Evidence("Detenidas", "${s.stuck}"), Evidence("La más antigua", "${s.oldestDays} días")), s.statusId,
    )
}

data class Unmapped(val institutionId: UUID?, val texts: List<String>, val operations: Long, val oldestDays: Long)

fun unmapped(u: Unmapped): Observation? = if (u.operations == 0L || u.oldestDays < 2) null else Observation(
    FindingKind.UNMAPPED_STATUS, u.institutionId, "unmapped:${u.institutionId}", if (u.operations >= 50) Severity.HIGH else Severity.MEDIUM, "${u.operations} operaciones esperan a que se diga a qué equivale su estado",
    "El banco usó estados que nadie ha relacionado todavía: ${u.texts.take(5).joinToString { "«$it»" }}.", "Decide sus equivalencias en Back office → Estados. CX no las adivina.", "Operaciones que esperan una equivalencia desde hace dos días o más.",
    listOf(Evidence("Operaciones", "${u.operations}"), Evidence("Esperan desde hace", "${u.oldestDays} días")),
)

/** Una conciliación: [differences] de [items]. */
data class ReconciliationRate(val id: UUID, val institutionId: UUID?, val lastDay: LocalDate, val items: Long, val differences: Long)

/** [all] de una institución, de la más reciente a la más antigua. */
fun reconciliationRate(all: List<ReconciliationRate>): Observation? {
    val last = all.firstOrNull()?.takeIf { it.items >= 30 } ?: return null
    val before = all.drop(1).filter { it.items >= 30 }.take(6)
    if (before.size < 3) return null
    val usual = median(before.map { it.differences.toDouble() / it.items })
    val now = last.differences.toDouble() / last.items
    if (now < usual + 0.05 || interval(last.differences, last.items).start <= usual) return null
    return Observation(
        FindingKind.RECONCILIATION_RATE, last.institutionId, "reconciliation:${last.id}", if (now >= usual + 0.15) Severity.HIGH else Severity.MEDIUM, "La conciliación hasta el ${last.lastDay.written()} tiene más diferencias de lo habitual",
        "No coincide el ${percent(now)} de los registros; lo habitual es el ${percent(usual)}.", "Comprueba que el archivo del banco esté completo antes de explicar las diferencias una por una.", "Comparación con la mediana de las ${before.size} conciliaciones anteriores.",
        listOf(Evidence("Registros", "${last.items}"), Evidence("Diferencias", "${last.differences}"), Evidence("Habitual", percent(usual))), last.id,
    )
}

/** El banco reporta [difference] de más (o de menos) en [times] de las [total] diferencias de monto de los últimos 90 días. */
data class RepeatedGap(val institutionId: UUID?, val difference: BigDecimal, val times: Long, val total: Long)

fun repeatedGap(g: RepeatedGap): Observation? = if (g.times < 5 || g.times * 2 < g.total) null else Observation(
    FindingKind.REPEATED_DIFFERENCE, g.institutionId, "gap:${g.institutionId}:${g.difference.toPlainString()}", Severity.MEDIUM, "El banco reporta ${money(g.difference.abs())} ${if (g.difference.signum() > 0) "de más" else "de menos"} una y otra vez",
    "${g.times} de ${g.total} diferencias de monto son exactamente iguales.", "Una diferencia constante suele ser una comisión, un seguro o un impuesto que un lado incluye y el otro no. Acláralo con el banco.", "Conciliaciones de los últimos 90 días.",
    listOf(Evidence("Diferencia", money(g.difference)), Evidence("Veces", "${g.times} de ${g.total}")),
)

/** [obstacle]: el motivo que da Ingresos. */
data class Unbilled(val institutionId: UUID?, val obstacle: String, val operations: Long, val amount: BigDecimal)

fun unbilled(u: Unbilled): Observation? = if (u.operations < 5) null else Observation(
    FindingKind.UNBILLED, u.institutionId, "unbilled:${u.institutionId}:${u.obstacle}", if (u.operations >= 50) Severity.HIGH else Severity.MEDIUM, "${u.operations} operaciones activadas no se están cobrando: ${OBSTACLES[u.obstacle] ?: u.obstacle}",
    "Suman ${money(u.amount)} en montos de operación, que no es lo que se cobraría por ellas.", "Revisa el contrato de la institución en Ingresos → Sin cobrar.", "Operaciones activadas hace más de 7 días cuya última evaluación dio ese motivo.",
    listOf(Evidence("Operaciones", "${u.operations}"), Evidence("Motivo", OBSTACLES[u.obstacle] ?: u.obstacle)),
)
private val OBSTACLES = mapOf("NO_CONTRACT" to "no hay contrato", "NO_PRODUCT" to "el contrato no incluye el producto", "OUT_OF_TERM" to "fuera de la vigencia del contrato", "NO_SALE" to "sin venta registrada", "NO_AMOUNT" to "sin monto")

// ---- datos ----

data class TemplateRejects(val templateId: UUID, val institutionId: UUID?, val name: String, val rows: Long, val rejected: Long, val fields: List<Pair<String, Long>>)

fun rejectedRows(t: TemplateRejects): Observation? {
    if (t.rows < 100 || t.rejected * 10 < t.rows) return null
    val rate = t.rejected.toDouble() / t.rows
    val worst = t.fields.firstOrNull()?.first
    return Observation(
        FindingKind.REJECTED_ROWS, t.institutionId, "rejects:${t.templateId}", if (rate >= 0.3) Severity.HIGH else Severity.MEDIUM, "«${t.name}» rechaza el ${percent(rate)} de los registros", worst?.let { "La columna que más falla es «$it»." } ?: "No hay una columna que destaque.",
        "Pide a la institución que corrija esa columna, o ajusta la plantilla si la regla es demasiado estricta.", "Lotes de los últimos 30 días.",
        listOf(Evidence("Registros", "${t.rows}"), Evidence("Rechazados", "${t.rejected}")) + t.fields.take(5).map { Evidence("Columna «${it.first}»", "${it.second} errores") }, t.templateId,
    )
}

/** Fichas vigentes de una institución. [oldDuplicates] = posibles duplicados sin revisar desde hace más de dos semanas. */
data class CustomerHealth(val institutionId: UUID?, val customers: Long, val unreachable: Long, val oldDuplicates: Long)

fun customerHealth(h: CustomerHealth): List<Observation> = buildList {
    if (h.unreachable >= 50 && h.unreachable * 10 >= h.customers) add(Observation(
        FindingKind.UNREACHABLE, h.institutionId, "unreachable:${h.institutionId}", Severity.MEDIUM, "${h.unreachable} clientes no tienen teléfono ni correo", "Son el ${percent(h.unreachable.toDouble() / h.customers)} de las fichas: ninguna campaña puede llegar a ellos.",
        "Pide esos datos en el próximo archivo de la institución.", "Fichas vigentes sin ningún teléfono ni correo activo.", listOf(Evidence("Clientes", "${h.customers}"), Evidence("Sin contacto", "${h.unreachable}")),
    ))
    if (h.oldDuplicates >= 10) add(Observation(
        FindingKind.PENDING_DUPLICATES, h.institutionId, "duplicates:${h.institutionId}", Severity.LOW, "${h.oldDuplicates} posibles duplicados llevan más de dos semanas sin revisar", "Mientras no se revisen, a la misma persona se le puede llamar dos veces.",
        "Revísalos en Clientes → Duplicados.", "Coincidencias pendientes creadas hace más de 14 días.", listOf(Evidence("Pendientes", "${h.oldDuplicates}")),
    ))
}

// ---- texto ----
private fun decimal(value: Double, places: Int) = String.format(java.util.Locale.of("es", "EC"), "%,.${places}f", value)
private fun percent(share: Double) = decimal(share * 100, if (share < 0.1) 1 else 0) + " %"
private fun money(amount: BigDecimal) = (if (amount.signum() < 0) "-" else "") + "$" + decimal(amount.abs().toDouble(), 2)
private fun Kpi.show(value: Double) = when (format) {
    Format.COUNT -> decimal(value, 0)
    Format.MONEY -> money(BigDecimal(value))
    Format.PERCENT -> percent(value / 100)
    Format.SCORE -> decimal(value, 1)
    Format.DURATION -> "${value.toInt() / 60} min ${value.toInt() % 60} s"
}
private fun LocalDate.written() = "%02d/%02d/%d".format(dayOfMonth, monthValue, year)
private fun weekday(day: LocalDate) = when (day.dayOfWeek!!) {
    DayOfWeek.MONDAY -> "lunes"; DayOfWeek.TUESDAY -> "martes"; DayOfWeek.WEDNESDAY -> "miércoles"; DayOfWeek.THURSDAY -> "jueves"; DayOfWeek.FRIDAY -> "viernes"; DayOfWeek.SATURDAY -> "sábados"; DayOfWeek.SUNDAY -> "domingos"
}
