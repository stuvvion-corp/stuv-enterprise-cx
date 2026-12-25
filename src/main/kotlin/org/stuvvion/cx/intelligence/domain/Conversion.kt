package org.stuvvion.cx.intelligence.domain

import java.util.UUID
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** Lo que se sabía de un lead al entrar. Lo que pasó después (que lo contactaran, que lo calificaran) no cuenta: haría trampa. */
data class LeadFacts(val id: UUID, val version: Long, val source: String, val campaignId: UUID?, val email: Boolean, val phone: Boolean, val company: Boolean, val interest: Boolean, val page: Boolean, val consent: Boolean, val converted: Boolean = false) {
    /** El nombre es lo que ve la persona como motivo. */
    fun features(): List<String> = buildList {
        add("origen:$source")
        campaignId?.let { add("campana:$it") }
        if (email) add("correo")
        if (phone) add("telefono")
        if (company) add("empresa")
        if (interest) add("interes")
        if (page) add("pagina")
        if (consent) add("consentimiento")
    }
}

/** Regresión logística. [weights] son su única memoria: cualquiera puede rehacer la cuenta. */
data class ConversionModel(val intercept: Double, val weights: Map<String, Double>) {
    fun probability(lead: LeadFacts): Double = sigmoid(intercept + lead.features().sumOf { weights[it] ?: 0.0 })
    /** Lo que más pesó, a favor (+) o en contra (-). */
    fun reasons(lead: LeadFacts): List<String> =
        lead.features().mapNotNull { f -> weights[f]?.takeIf { kotlin.math.abs(it) >= 0.1 }?.let { f to it } }.sortedByDescending { kotlin.math.abs(it.second) }.take(4).map { (f, w) -> (if (w > 0) "+" else "-") + f }
}

/** De «+campana:…» a «A favor: vino de la campaña X». */
fun readableReason(reason: String, campaigns: Map<UUID, String>): String {
    val name = reason.drop(1)
    val text = when {
        name.startsWith("campana:") -> "vino de la campaña «${campaigns[UUID.fromString(name.substringAfter(':'))] ?: "sin nombre"}»"
        name.startsWith("origen:") -> "su origen es ${ORIGINS[name.substringAfter(':')] ?: name.substringAfter(':')}"
        else -> FACTS[name] ?: name
    }
    return (if (reason.startsWith("+")) "A favor: " else "En contra: ") + text
}
private val ORIGINS = mapOf("CAMPAIGN" to "una campaña", "WEB" to "la web", "REFERRAL" to "un referido", "CALL" to "una llamada", "EVENT" to "un evento", "OTHER" to "otro")
private val FACTS = mapOf("correo" to "dejó su correo", "telefono" to "dejó su teléfono", "empresa" to "dijo su empresa", "interes" to "dijo qué le interesa", "pagina" to "llenó un formulario web", "consentimiento" to "aceptó que le contacten")

/** [model] null = no se usa, y [verdict] dice por qué. [auc]: 0,5 = azar; 1 = acierta siempre. Se mide con los leads más recientes, que el modelo no vio. */
data class Training(val samples: Int, val conversions: Int, val auc: Double?, val model: ConversionModel?, val verdict: String)

const val MIN_LEADS = 200
const val MIN_EACH = 30
private const val MIN_AUC = 0.6
private const val STEP = 0.5

/** [leads] terminados (convertidos o descartados), del más antiguo al más reciente. */
fun train(leads: List<LeadFacts>): Training {
    val conversions = leads.count { it.converted }
    fun refuse(why: String, auc: Double? = null) = Training(leads.size, conversions, auc, null, why)
    if (leads.size < MIN_LEADS || conversions < MIN_EACH || leads.size - conversions < MIN_EACH)
        return refuse("Hacen falta al menos $MIN_LEADS leads terminados, con $MIN_EACH convertidos y $MIN_EACH descartados.")
    val cut = leads.size * 3 / 4
    val test = leads.drop(cut)
    if (test.none { it.converted } || test.all { it.converted }) return refuse("Los leads recientes terminaron todos igual: no se puede comprobar si acierta.")
    val trial = fit(leads.take(cut))
    val auc = auc(test.map { trial.probability(it) to it.converted })
    if (auc < MIN_AUC) return refuse("Lo que se sabe de un lead al entrar no permite anticipar si se convertirá.", auc)
    return Training(leads.size, conversions, auc, fit(leads), "En uso.")
}

/** Descenso de gradiente con penalización: un dato visto pocas veces casi no pesa. */
private fun fit(leads: List<LeadFacts>): ConversionModel {
    val names = leads.flatMap { it.features() }.groupingBy { it }.eachCount().filterValues { it >= 10 }.keys.toList()
    val index = names.withIndex().associate { it.value to it.index }
    val rows = leads.map { lead -> lead.features().mapNotNull { index[it] }.toIntArray() }
    val rate = leads.count { it.converted }.toDouble() / leads.size
    var intercept = ln(rate.coerceIn(0.001, 0.999) / (1 - rate.coerceIn(0.001, 0.999)))
    val weights = DoubleArray(names.size)
    repeat(800) {
        val gradient = DoubleArray(names.size)
        var bias = 0.0
        rows.forEachIndexed { i, row ->
            val error = sigmoid(intercept + row.sumOf { weights[it] }) - if (leads[i].converted) 1.0 else 0.0
            bias += error
            for (f in row) gradient[f] += error
        }
        intercept -= STEP * bias / rows.size
        for (f in weights.indices) weights[f] -= STEP * (gradient[f] + weights[f]) / rows.size
    }
    return ConversionModel(intercept, names.withIndex().associate { (i, name) -> name to (weights[i] * 1000).roundToInt() / 1000.0 })
}

/** Probabilidad de que un convertido puntúe más que un descartado; los empates valen medio. */
internal fun auc(scored: List<Pair<Double, Boolean>>): Double {
    val sorted = scored.sortedBy { it.first }
    var ranks = 0.0
    var i = 0
    while (i < sorted.size) {
        var j = i
        while (j < sorted.size && sorted[j].first == sorted[i].first) j++
        val rank = (i + 1 + j) / 2.0
        for (k in i until j) if (sorted[k].second) ranks += rank
        i = j
    }
    val yes = sorted.count { it.second }.toDouble()
    val no = sorted.size - yes
    return (ranks - yes * (yes + 1) / 2) / (yes * no)
}

private fun sigmoid(x: Double) = 1 / (1 + exp(-x))
