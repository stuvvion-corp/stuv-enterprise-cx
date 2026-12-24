package org.stuvvion.cx.omnichannel.application

import java.util.UUID
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Dato que un proveedor necesita y que no es secreto, como el identificador del remitente. */
data class SettingField(val key: String, val label: String, val required: Boolean)

/** Cómo habla CX con un proveedor. Cada versión de su contrato es otro adaptador: los canales siguen con la suya hasta que alguien los cambia. */
interface ChannelAdapter {
    val provider: String
    val version: Int
    val label: String
    val kinds: Set<ChannelKind>
    val fields: List<SettingField>
    /** true = nada sale de CX. */
    val simulated: Boolean get() = false
    /** true = recibe avisos en /webhooks/channels y necesita una clave para comprobarlos. */
    val webhook: Boolean get() = false

    fun check(settings: Map<String, String>) {
        fields.find { it.required && settings[it.key].isNullOrBlank() }?.let { throw InvalidInputException("Falta «${it.label}».") }
        if (settings.keys.any { key -> fields.none { it.key == key } }) throw InvalidInputException("Hay datos que este proveedor no usa.")
    }
}

data class OutgoingFile(val name: String, val contentType: String, val bytes: ByteArray)
data class OutgoingTemplate(val externalName: String, val language: String, val values: List<String>)

/** [reference] identifica el mensaje también si se envía otra vez: el proveedor que lo admita evitará duplicarlo. */
class Outgoing(
    val reference: UUID, val kind: ChannelKind, val settings: Map<String, String>, val secret: String?, val to: String, val subject: String?, val text: String, val template: OutgoingTemplate?, val files: List<OutgoingFile>,
)

sealed interface Delivery {
    data class Accepted(val externalId: String?, val status: MessageStatus = MessageStatus.SENT) : Delivery
    /** [retry] = puede funcionar más tarde. [reason] se muestra a quien atiende. */
    data class Rejected(val reason: String, val retry: Boolean) : Delivery
}

/** Petición que llega de un proveedor, sin interpretar. Los nombres de [headers] van en minúsculas. */
class Webhook(val headers: Map<String, String>, val body: ByteArray)

class IncomingFile(val name: String, val contentType: String, val bytes: ByteArray)

sealed interface Signal {
    class Incoming(val from: String, val name: String?, val text: String, val subject: String? = null, val externalId: String? = null, val files: List<IncomingFile> = emptyList()) : Signal
    /** [reference] = el identificador del proveedor o el que se le dio en [Outgoing.reference]. */
    data class StatusChanged(val reference: String, val status: MessageStatus, val error: String?) : Signal
}

interface MessagingAdapter : ChannelAdapter {
    suspend fun send(message: Outgoing): Delivery
    /** Falla si [request] no viene firmada con [secret]. */
    fun receive(request: Webhook, secret: String): List<Signal> = emptyList()
}

interface VideoAdapter : ChannelAdapter {
    /** Dirección de una sala nueva. */
    fun room(settings: Map<String, String>): String
}

class ChannelAdapters(val all: List<ChannelAdapter>) {
    init { require(all.map { it.provider to it.version }.toSet().size == all.size) { "Hay dos adaptadores con el mismo proveedor y versión" } }

    fun find(provider: String, version: Int): ChannelAdapter? = all.find { it.provider == provider && it.version == version }

    fun require(kind: ChannelKind, provider: String, version: Int): ChannelAdapter =
        find(provider, version)?.takeIf { kind in it.kinds } ?: throw InvalidInputException("Ese proveedor no está disponible para este canal.")
}
