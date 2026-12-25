package org.stuvvion.cx.ingestion.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** SFTP: la institución entra y deja sus archivos. SFTP_PULL: CX entra al servidor de la institución y se los lleva. */
enum class Channel(val polled: Boolean = false) { WEB, API, SFTP, EMAIL(true), SFTP_PULL(true) }

/** RECEIVED, VALIDATING y APPLYING son trabajo del sistema; en los demás decide una persona o el lote terminó. */
enum class BatchStatus(val working: Boolean = false) {
    RECEIVED(true), QUARANTINED, NEEDS_TEMPLATE, EXTRACTED, VALIDATING(true), REVIEW, APPLYING(true), COMPLETED, DISCARDED, FAILED;

    val discardable get() = this == QUARANTINED || this == NEEDS_TEMPLATE || this == REVIEW || this == FAILED
}

/** Un archivo infectado no se puede liberar. */
enum class Quarantine(val releasable: Boolean = true) { INFECTED(false), DUPLICATE, SUSPICIOUS, UNTRUSTED_SENDER }
enum class ScanResult { PENDING, CLEAN, INFECTED, NOT_SCANNED }
enum class RowStatus { VALID, REJECTED, APPLIED, EXISTING, FAILED }

data class StoredFile(val id: UUID, val institutionId: UUID?, val name: String, val size: Long, val sha256: String, val receivedAt: Instant)

data class RowCounts(val total: Int = 0, val valid: Int = 0, val rejected: Int = 0, val applied: Int = 0, val existing: Int = 0, val failed: Int = 0)

/** Un archivo en proceso. [sender] es quién lo envió, tal como se identificó en su canal; [actorId], la persona de CX que responde por él. */
data class Batch(
    val id: UUID, val institutionId: UUID?, val fileId: UUID, val parentId: UUID?, val channel: Channel, val channelId: UUID?, val sender: String, val actorId: UUID, val actorEmail: String,
    val createdAt: Instant, val status: BatchStatus, val templateId: UUID? = null, val templateVersion: Int? = null, val released: Boolean = false, val quarantine: Quarantine? = null, val detail: String? = null,
    val scan: ScanResult = ScanResult.PENDING, val counts: RowCounts = RowCounts(), val decidedId: UUID? = null, val decidedEmail: String? = null, val finishedAt: Instant? = null,
)

data class ImportedRow(val number: Int, val raw: Map<String, String?>, val fixes: Map<String, String?>, val data: Map<String, String?>, val key: String?, val status: RowStatus, val issues: List<Issue>, val customerId: UUID?, val version: Long)

data class LogEntry(val seq: Long, val note: Boolean, val text: String, val occurredAt: Instant, val actorEmail: String)

/**
 * Por dónde entrega archivos una institución. [templateId] null = se detecta. Según el tipo:
 * SFTP usa [publicKeys]; EMAIL, el buzón ([host], [port], [username], [folder]), los remitentes admitidos ([senders]) y [authServer],
 * el nombre con el que el servidor de correo firma sus comprobaciones de SPF, DKIM y DMARC. SFTP_PULL, el servidor del banco ([host], [port], [username], [folder]),
 * la huella de su clave ([hostKey]) y qué archivos se llevan ([pattern], con * y ?).
 */
data class ChannelPlan(
    val name: String, val templateId: UUID? = null, val publicKeys: List<String> = emptyList(), val host: String? = null, val port: Int = 993, val username: String? = null,
    val folder: String = "INBOX", val senders: List<String> = emptyList(), val authServer: String? = null, val hostKey: String? = null, val pattern: String? = null,
) {
    fun checked(kind: Channel): ChannelPlan {
        val base = ChannelPlan(requiredText(name, "Nombre", 80), templateId)
        return when (kind) {
            Channel.WEB -> throw InvalidInputException("El portal web no necesita configuración.")
            Channel.API -> base
            Channel.SFTP -> {
                val keys = publicKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (keys.isEmpty() || keys.size > 10) throw InvalidInputException("Añade entre 1 y 10 claves públicas SSH.")
                base.copy(publicKeys = keys.map { requiredText(it, "Clave pública", 4000) })
            }
            Channel.SFTP_PULL -> {
                val server = host?.trim()?.lowercase().orEmpty()
                if (!HOST.matches(server)) throw InvalidInputException("Escribe el servidor SFTP, por ejemplo sftp.banco.com.")
                if (port !in 1..65535) throw InvalidInputException("El puerto va de 1 a 65535.")
                val print = optionalText(hostKey, "Huella del servidor", 100)
                if (print != null && !FINGERPRINT.matches(print)) throw InvalidInputException("La huella del servidor empieza por SHA256: y tiene 43 caracteres más.")
                base.copy(host = server, port = port, username = requiredText(username.orEmpty(), "Usuario", 254), folder = optionalText(folder, "Carpeta", 300)?.takeIf { it != "INBOX" } ?: ".", hostKey = print, pattern = optionalText(pattern, "Archivos", 100) ?: "*")
            }
            Channel.EMAIL -> {
                val server = host?.trim()?.lowercase().orEmpty()
                if (!HOST.matches(server)) throw InvalidInputException("Escribe el servidor IMAP, por ejemplo imap.empresa.com.")
                if (port !in 1..65535) throw InvalidInputException("El puerto va de 1 a 65535.")
                val allowed = senders.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
                if (allowed.isEmpty() || allowed.size > 50 || allowed.any { !SENDER.matches(it) }) throw InvalidInputException("Indica de 1 a 50 remitentes, como archivos@banco.com o @banco.com.")
                val authority = authServer?.trim()?.lowercase().orEmpty()
                if (!HOST.matches(authority)) throw InvalidInputException("Escribe el nombre con el que tu servidor de correo firma sus comprobaciones (Authentication-Results), por ejemplo mx.google.com.")
                base.copy(host = server, port = port, username = requiredText(username.orEmpty(), "Usuario", 254), folder = optionalText(folder, "Carpeta", 120) ?: "INBOX", senders = allowed, authServer = authority)
            }
        }
    }

    /** ¿Interesa este archivo del servidor del banco? Sin distinguir mayúsculas. Los que terminan en .part, .tmp o .filepart todavía se están escribiendo. */
    fun wants(name: String): Boolean = !name.startsWith(".") && name.substringAfterLast('.', "").lowercase() !in UNFINISHED &&
        Regex((pattern ?: "*").map { when (it) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(it.toString()) } }.joinToString(""), RegexOption.IGNORE_CASE).matches(name)

    fun allows(sender: String) = sender.lowercase().let { s -> senders.any { if (it.startsWith("@")) s.endsWith(it) else s == it } }

    private companion object {
        val UNFINISHED = setOf("part", "tmp", "filepart")
        val FINGERPRINT = Regex("SHA256:[A-Za-z0-9+/]{43}")
        val HOST = Regex("(?=.{1,253}$)[a-z0-9]([a-z0-9.-]*[a-z0-9])?")
        val SENDER = Regex("[^\\s@]*@([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}")
    }
}

/** [handle] es público en SFTP (el usuario) y una huella en API: la clave solo se muestra al crearla. */
data class IntakeChannel(
    val id: UUID, val institutionId: UUID, val kind: Channel, val plan: ChannelPlan, val active: Boolean, val handle: String?, val hasSecret: Boolean, val ownerId: UUID, val ownerEmail: String,
    val lastUsedAt: Instant?, val lastError: String?, val version: Long,
)
