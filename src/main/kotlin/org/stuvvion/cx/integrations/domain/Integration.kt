package org.stuvvion.cx.integrations.domain

import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** [events] vacío = solo recibe lo que le mandan los flujos. [institutionId] null = de todas las instituciones. */
data class IntegrationPlan(val name: String, val url: String, val events: Set<String> = emptySet(), val institutionId: UUID? = null, val active: Boolean = true) {
    fun checked(known: Set<String>, insecure: Boolean): IntegrationPlan {
        val address = try { URI(url.trim()) } catch (e: URISyntaxException) { throw InvalidInputException("La dirección no es válida.") }
        if (address.host == null || address.userInfo != null || (address.scheme != "https" && !(insecure && address.scheme == "http"))) throw InvalidInputException("La dirección debe empezar por https:// y no llevar usuario ni clave.")
        if (url.length > 1000) throw InvalidInputException("La dirección es demasiado larga.")
        (events - known).firstOrNull()?.let { throw InvalidInputException("No existe el evento «${it.take(60)}».") }
        return copy(name = requiredText(name, "Nombre", 80), url = address.toString())
    }
}

/** [failingSince] = desde cuándo no responde. */
data class Integration(val id: UUID, val plan: IntegrationPlan, val failingSince: Instant?, val lastOkAt: Instant?, val createdBy: String, val version: Long)

enum class DeliveryStatus { PENDING, SENT, FAILED }

data class Delivery(
    val id: UUID, val integrationId: UUID, val type: String, val body: String, val status: DeliveryStatus, val attempts: Int, val nextAttemptAt: Instant?, val response: Int?, val error: String?,
    val createdAt: Instant, val finishedAt: Instant?,
)
