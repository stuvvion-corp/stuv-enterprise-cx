package org.stuvvion.cx.intelligence.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Lo que se suma cada día. Todo indicador sale de aquí. El nombre se guarda en metric_day: no cambiarlo sin migrar. */
enum class Metric {
    CALLS, CALLS_QUEUED, CALLS_ANSWERED, CALLS_IN_TIME, CALLS_ABANDONED, CALLS_HANDLED, CALLS_REACHED, CALLS_SUCCESS, CALLS_TIMED, HANDLE_SECONDS, WAIT_SECONDS, QUALITY_POINTS, QUALITY_REVIEWS,
    CHATS, CHATS_REPLIED, CHATS_DUE, CHATS_IN_TIME, CHATS_ESCALATED, REPLY_SECONDS,
    VISITS, LEADS, LEADS_QUALIFIED, LEADS_CONVERTED,
    OPPORTUNITIES, OPPORTUNITIES_WON, OPPORTUNITIES_CLOSED, SALES, SALES_ALL, SALES_CANCELLED, SALES_AMOUNT,
    TASKS_CREATED, TASKS_DONE, TASKS_DUE, TASKS_IN_TIME, TASK_SECONDS, OPERATIONS, OPERATIONS_DELIVERED, OPERATIONS_ACTIVATED, DELIVERIES, DELIVERIES_FAILED, EXCEPTIONS, CASES,
    CHARGED, INVOICED, COLLECTED,
    IMPORT_ROWS, IMPORT_REJECTED,
}

/** Por qué se puede desglosar. En INSTITUTION, la entidad es la institución de la propia fila. */
enum class Dimension(val label: String) {
    TOTAL("Total"), INSTITUTION("Institución"), CONTACT_CAMPAIGN("Campaña de contacto"), QUEUE("Cola"), AGENT("Persona"), CHANNEL("Canal"), CAMPAIGN("Campaña"), OWNER("Responsable"), PRODUCT("Producto"),
    WORK_QUEUE("Cola de trabajo"), CONTRACT("Contrato"), TEMPLATE("Plantilla"),
}

/** Cómo se muestra un valor. PERCENT va de 0 a 100; DURATION, en segundos. */
enum class Format { COUNT, MONEY, PERCENT, DURATION, SCORE }

/** Un tablero. Hace falta alguno de [permissions], además del de inteligencia. */
enum class Area(val label: String, val permissions: Set<Permission>) {
    CONTACT_CENTER("Contact Center", setOf(Permission.CONTACT_SUPERVISE)),
    MARKETING("Marketing", setOf(Permission.GROWTH_READ)),
    SALES("Ventas", setOf(Permission.GROWTH_READ)),
    OPERATIONS("Operaciones", setOf(Permission.TASKS_SUPERVISE, Permission.BACKOFFICE_READ)),
    REVENUE("Ingresos", setOf(Permission.REVENUE_READ)),
    DATA_QUALITY("Calidad de datos", setOf(Permission.INGESTION_READ));

    fun openTo(held: Set<Permission>) = permissions.any { it in held }
}

/** [over] null = se suma tal cual; si no, es la proporción entre los dos. [upIsGood] null = subir no es ni bueno ni malo. */
enum class Kpi(val area: Area, val label: String, val metric: Metric, val over: Metric?, val format: Format, val upIsGood: Boolean?, val help: String) {
    CALLS(Area.CONTACT_CENTER, "Llamadas", Metric.CALLS, null, Format.COUNT, null, "Entrantes y salientes, sin las canceladas antes de sonar."),
    SERVICE_LEVEL(Area.CONTACT_CENTER, "Nivel de servicio", Metric.CALLS_IN_TIME, Metric.CALLS_QUEUED, Format.PERCENT, true, "De las llamadas que pasaron por una cola, las atendidas dentro del plazo de su cola."),
    ABANDONMENT(Area.CONTACT_CENTER, "Abandono", Metric.CALLS_ABANDONED, Metric.CALLS_QUEUED, Format.PERCENT, false, "De las llamadas que pasaron por una cola, las que colgaron antes de ser atendidas."),
    WAIT(Area.CONTACT_CENTER, "Espera media", Metric.WAIT_SECONDS, Metric.CALLS_ANSWERED, Format.DURATION, false, "Tiempo en cola de las llamadas atendidas."),
    HANDLE_TIME(Area.CONTACT_CENTER, "Tiempo medio de atención", Metric.HANDLE_SECONDS, Metric.CALLS_TIMED, Format.DURATION, null, "Conversación y trabajo posterior."),
    CONTACT_RATE(Area.CONTACT_CENTER, "Contactabilidad", Metric.CALLS_REACHED, Metric.CALLS_HANDLED, Format.PERCENT, true, "De las llamadas tipificadas, las que llegaron a la persona buscada."),
    SUCCESS_RATE(Area.CONTACT_CENTER, "Efectividad", Metric.CALLS_SUCCESS, Metric.CALLS_HANDLED, Format.PERCENT, true, "De las llamadas tipificadas, las que terminaron con resultado exitoso."),
    QUALITY(Area.CONTACT_CENTER, "Calidad", Metric.QUALITY_POINTS, Metric.QUALITY_REVIEWS, Format.SCORE, true, "Nota media de las llamadas evaluadas."),
    CHATS(Area.CONTACT_CENTER, "Conversaciones", Metric.CHATS, null, Format.COUNT, null, "Conversaciones escritas iniciadas."),
    FIRST_REPLY(Area.CONTACT_CENTER, "Primera respuesta a tiempo", Metric.CHATS_IN_TIME, Metric.CHATS_DUE, Format.PERCENT, true, "De las conversaciones con plazo, las respondidas dentro de él."),
    REPLY_TIME(Area.CONTACT_CENTER, "Tiempo hasta la primera respuesta", Metric.REPLY_SECONDS, Metric.CHATS_REPLIED, Format.DURATION, false, "Incluye las horas fuera de horario."),
    ESCALATION(Area.CONTACT_CENTER, "Conversaciones escaladas", Metric.CHATS_ESCALATED, Metric.CHATS, Format.PERCENT, false, "Las que vencieron su plazo y pasaron a otra cola."),

    VISITS(Area.MARKETING, "Visitas", Metric.VISITS, null, Format.COUNT, true, "Visitas a las páginas web publicadas en CX."),
    LEADS(Area.MARKETING, "Leads", Metric.LEADS, null, Format.COUNT, true, "Leads recibidos, sin los repetidos."),
    QUALIFIED(Area.MARKETING, "Leads calificados", Metric.LEADS_QUALIFIED, Metric.LEADS, Format.PERCENT, true, "De los leads que entraron en el periodo, los que ya se calificaron o convirtieron."),
    CONVERSION(Area.MARKETING, "Conversión", Metric.LEADS_CONVERTED, Metric.LEADS, Format.PERCENT, true, "De los leads que entraron en el periodo, los que ya son clientes. Los más recientes aún pueden convertirse."),

    SALES_AMOUNT(Area.SALES, "Monto vendido", Metric.SALES_AMOUNT, null, Format.MONEY, true, "Ventas registradas y no anuladas. No equivale a lo facturable."),
    SALES(Area.SALES, "Ventas", Metric.SALES, null, Format.COUNT, true, "Ventas registradas y no anuladas."),
    AVERAGE_SALE(Area.SALES, "Venta media", Metric.SALES_AMOUNT, Metric.SALES, Format.MONEY, true, "Monto vendido entre el número de ventas."),
    CANCELLED_SALES(Area.SALES, "Ventas anuladas", Metric.SALES_CANCELLED, Metric.SALES_ALL, Format.PERCENT, false, "De todas las ventas del periodo."),
    OPPORTUNITIES(Area.SALES, "Oportunidades nuevas", Metric.OPPORTUNITIES, null, Format.COUNT, true, "Oportunidades abiertas en el periodo."),
    WIN_RATE(Area.SALES, "Oportunidades ganadas", Metric.OPPORTUNITIES_WON, Metric.OPPORTUNITIES_CLOSED, Format.PERCENT, true, "De las que se cerraron en el periodo."),

    TASKS(Area.OPERATIONS, "Tareas nuevas", Metric.TASKS_CREATED, null, Format.COUNT, null, "Tareas creadas en el periodo."),
    TASKS_DONE(Area.OPERATIONS, "Tareas completadas", Metric.TASKS_DONE, null, Format.COUNT, true, "Tareas completadas en el periodo."),
    TASKS_IN_TIME(Area.OPERATIONS, "Tareas a tiempo", Metric.TASKS_IN_TIME, Metric.TASKS_DUE, Format.PERCENT, true, "De las completadas que tenían plazo."),
    TASK_TIME(Area.OPERATIONS, "Tiempo por tarea", Metric.TASK_SECONDS, Metric.TASKS_DONE, Format.DURATION, false, "Desde que se crea hasta que se completa."),
    OPERATIONS(Area.OPERATIONS, "Operaciones reportadas", Metric.OPERATIONS, null, Format.COUNT, null, "Operaciones nuevas que reportaron los bancos."),
    ACTIVATED(Area.OPERATIONS, "Activaciones", Metric.OPERATIONS_ACTIVATED, null, Format.COUNT, true, "Operaciones activadas en el periodo."),
    DELIVERED(Area.OPERATIONS, "Entregas confirmadas por el banco", Metric.OPERATIONS_DELIVERED, null, Format.COUNT, true, "Operaciones que el banco dio por entregadas."),
    FAILED_DELIVERIES(Area.OPERATIONS, "Visitas sin entrega", Metric.DELIVERIES_FAILED, Metric.DELIVERIES, Format.PERCENT, false, "De las visitas terminadas."),
    EXCEPTIONS(Area.OPERATIONS, "Excepciones", Metric.EXCEPTIONS, null, Format.COUNT, false, "Operaciones que necesitaron revisión."),
    CASES(Area.OPERATIONS, "Casos", Metric.CASES, null, Format.COUNT, false, "Casos de clientes abiertos en el periodo."),

    CHARGED(Area.REVENUE, "Cobrable", Metric.CHARGED, null, Format.MONEY, true, "Movimientos del libro de cobros, sin impuestos y con sus anulaciones."),
    INVOICED(Area.REVENUE, "Facturado", Metric.INVOICED, null, Format.MONEY, true, "Total de las facturas registradas, con impuestos."),
    COLLECTED(Area.REVENUE, "Pagado", Metric.COLLECTED, null, Format.MONEY, true, "Pagos y retenciones registrados."),

    IMPORTED(Area.DATA_QUALITY, "Registros recibidos", Metric.IMPORT_ROWS, null, Format.COUNT, null, "Filas de los archivos procesados."),
    REJECTED(Area.DATA_QUALITY, "Registros rechazados", Metric.IMPORT_REJECTED, Metric.IMPORT_ROWS, Format.PERCENT, false, "Los que no pasaron las validaciones de su plantilla.");

    /** Null = no hubo nada que medir; no es lo mismo que cero. */
    fun value(sums: Map<Metric, BigDecimal>): BigDecimal? {
        val top = sums[metric] ?: BigDecimal.ZERO
        if (over == null) return top.setScale(if (format == Format.MONEY) 2 else 0, RoundingMode.HALF_UP)
        val base = sums[over]?.takeIf { it.signum() > 0 } ?: return null
        val factor = if (format == Format.PERCENT) HUNDRED else BigDecimal.ONE
        return (top * factor).divide(base, if (format == Format.MONEY) 2 else 1, RoundingMode.HALF_UP)
    }

    companion object {
        fun of(code: String): Kpi = entries.find { it.name == code } ?: throw InvalidInputException("No existe ese indicador.")
    }
}

/** Lo que se ve primero, si la persona tiene acceso a su área. */
val EXECUTIVE = listOf(Kpi.SALES_AMOUNT, Kpi.SALES, Kpi.CHARGED, Kpi.COLLECTED, Kpi.LEADS, Kpi.CONVERSION, Kpi.CALLS, Kpi.SERVICE_LEVEL, Kpi.SUCCESS_RATE, Kpi.QUALITY, Kpi.ACTIVATED, Kpi.TASKS_IN_TIME)

/** Una tabla de un tablero: las mismas cuentas, separadas por [dimension]. La primera columna ordena. */
data class TablePlan(val dimension: Dimension, val columns: List<Kpi>)

val TABLES: Map<Area, List<TablePlan>> = mapOf(
    Area.CONTACT_CENTER to listOf(
        TablePlan(Dimension.CONTACT_CAMPAIGN, listOf(Kpi.CALLS, Kpi.CONTACT_RATE, Kpi.SUCCESS_RATE, Kpi.HANDLE_TIME, Kpi.ABANDONMENT)), TablePlan(Dimension.QUEUE, listOf(Kpi.CALLS, Kpi.SERVICE_LEVEL, Kpi.ABANDONMENT, Kpi.WAIT)),
        TablePlan(Dimension.AGENT, listOf(Kpi.CALLS, Kpi.SUCCESS_RATE, Kpi.HANDLE_TIME, Kpi.QUALITY, Kpi.CHATS)), TablePlan(Dimension.CHANNEL, listOf(Kpi.CHATS, Kpi.FIRST_REPLY, Kpi.REPLY_TIME, Kpi.ESCALATION)),
    ),
    Area.MARKETING to listOf(TablePlan(Dimension.CAMPAIGN, listOf(Kpi.LEADS, Kpi.QUALIFIED, Kpi.CONVERSION, Kpi.VISITS)), TablePlan(Dimension.INSTITUTION, listOf(Kpi.LEADS, Kpi.CONVERSION))),
    Area.SALES to listOf(
        TablePlan(Dimension.PRODUCT, listOf(Kpi.SALES_AMOUNT, Kpi.SALES, Kpi.AVERAGE_SALE, Kpi.CANCELLED_SALES)), TablePlan(Dimension.CAMPAIGN, listOf(Kpi.SALES_AMOUNT, Kpi.SALES)),
        TablePlan(Dimension.OWNER, listOf(Kpi.OPPORTUNITIES, Kpi.WIN_RATE)), TablePlan(Dimension.INSTITUTION, listOf(Kpi.SALES_AMOUNT, Kpi.SALES, Kpi.CANCELLED_SALES)),
    ),
    Area.OPERATIONS to listOf(
        TablePlan(Dimension.WORK_QUEUE, listOf(Kpi.TASKS, Kpi.TASKS_DONE, Kpi.TASKS_IN_TIME, Kpi.TASK_TIME)), TablePlan(Dimension.INSTITUTION, listOf(Kpi.OPERATIONS, Kpi.DELIVERED, Kpi.ACTIVATED, Kpi.EXCEPTIONS, Kpi.CASES)),
        TablePlan(Dimension.OWNER, listOf(Kpi.TASKS_DONE, Kpi.TASKS_IN_TIME, Kpi.TASK_TIME)),
    ),
    Area.REVENUE to listOf(TablePlan(Dimension.CONTRACT, listOf(Kpi.CHARGED, Kpi.INVOICED, Kpi.COLLECTED)), TablePlan(Dimension.INSTITUTION, listOf(Kpi.CHARGED, Kpi.INVOICED, Kpi.COLLECTED))),
    Area.DATA_QUALITY to listOf(TablePlan(Dimension.TEMPLATE, listOf(Kpi.IMPORTED, Kpi.REJECTED)), TablePlan(Dimension.INSTITUTION, listOf(Kpi.IMPORTED, Kpi.REJECTED))),
)

enum class Grain { DAY, WEEK, MONTH }

/** Días incluidos los dos extremos. */
data class Period(val from: LocalDate, val to: LocalDate) {
    val days get() = ChronoUnit.DAYS.between(from, to) + 1
    /** Los mismos días, justo antes. */
    fun before() = Period(from.minusDays(days), from.minusDays(1))
    /** Una línea con más de unas decenas de puntos no se lee mejor. */
    val grain get() = when { days <= 62 -> Grain.DAY; days <= 184 -> Grain.WEEK; else -> Grain.MONTH }

    fun checked(): Period {
        if (to < from) throw InvalidInputException("La fecha final es anterior a la inicial.")
        if (days > 366) throw InvalidInputException("El periodo va de 1 a 366 días.")
        return this
    }

    /** Dónde empieza cada punto de la serie. El primero puede quedar a medias, igual que el último. */
    fun starts(): List<LocalDate> = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }.map(::start).distinct().toList()
    fun start(day: LocalDate): LocalDate = when (grain) {
        Grain.DAY -> day
        Grain.WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        Grain.MONTH -> day.withDayOfMonth(1)
    }.coerceAtLeast(from)
}

private val HUNDRED = BigDecimal(100)
