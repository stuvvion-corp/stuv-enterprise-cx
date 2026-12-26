package org.stuvvion.cx.mail.api

import java.util.UUID

/** Una cuenta de correo que conectó el espacio. [reads] = también se lee lo que llega. */
data class MailIdentity(val address: String, val name: String?, val reads: Boolean)

/** [reason] se muestra a las personas. [retry] = puede funcionar más tarde. */
sealed interface MailOutcome {
    data object Sent : MailOutcome
    data class Refused(val reason: String, val retry: Boolean) : MailOutcome
}

/** Mensajes completos, en formato MIME, del más antiguo al más reciente. [cursor] = hasta dónde se leyó. */
class MailInbox(val messages: List<ByteArray>, val cursor: String)

/** El correo propio de cada espacio, para los contextos que escriben o leen por él. Cada llamada abre lo que necesita de la base; enviar y leer van a un servidor externo. */
interface ConnectedMail {
    /** null = esa dirección no está conectada, o es de otra institución. */
    suspend fun identity(tenantId: UUID, institutionId: UUID?, address: String): MailIdentity?
    /** Por la que salen las invitaciones y los avisos al equipo. null = el espacio no eligió ninguna. */
    suspend fun main(tenantId: UUID): MailIdentity?
    suspend fun send(tenantId: UUID, address: String, to: String, mime: ByteArray): MailOutcome
    /** [cursor] null = la primera vez: se empieza desde ahora. Un fallo que la persona puede arreglar es una InvalidInputException. */
    suspend fun read(tenantId: UUID, address: String, cursor: String?): MailInbox
}
