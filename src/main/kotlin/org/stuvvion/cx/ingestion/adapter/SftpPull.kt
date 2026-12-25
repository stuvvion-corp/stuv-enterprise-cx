package org.stuvvion.cx.ingestion.adapter

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import org.apache.sshd.sftp.common.SftpException
import org.slf4j.LoggerFactory
import org.stuvvion.cx.ingestion.application.ChannelSecrets
import org.stuvvion.cx.ingestion.application.ChannelService
import org.stuvvion.cx.ingestion.application.IngestionDirectory
import org.stuvvion.cx.ingestion.application.IngestionWork
import org.stuvvion.cx.ingestion.application.IntakeChannelRepository
import org.stuvvion.cx.ingestion.application.RemoteFile
import org.stuvvion.cx.ingestion.application.Spool
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.shared.adapter.internal
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.CxException

/**
 * Entra a los servidores SFTP de los bancos y se lleva lo nuevo. No borra ni mueve nada allí: recuerda lo que ya se llevó.
 * Nunca acepta un servidor cuya huella nadie comprobó. [internal] permite direcciones de la red interna.
 */
class SftpPull(
    private val channels: ChannelService, private val repository: IntakeChannelRepository, private val directory: IngestionDirectory, private val secrets: ChannelSecrets, private val spool: Spool, private val tx: TenantTransaction,
    private val clock: Clock, private val interval: Duration, private val internal: Boolean,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    suspend fun round() {
        for (tenantId in directory.tenantsWith(IngestionWork.PULL)) for (channel in tx.inTenant(tenantId) { repository.takeDue(tenantId, Channel.SFTP_PULL, clock.instant(), clock.instant() + interval) }) {
            val error = try { check(tenantId, channel) } catch (e: CancellationException) { throw e } catch (e: CxException) { e.message } catch (e: Exception) {
                log.warn("sftp pull failed: {}", e.javaClass.simpleName)
                "No se pudieron leer los archivos del servidor SFTP."
            }
            if (error != null || channel.lastError != null) tx.inTenant(tenantId) { repository.used(tenantId, channel.id, clock.instant(), error) }
        }
    }

    /** Devuelve lo que salió mal, o null. */
    private suspend fun check(tenantId: UUID, channel: IntakeChannel): String? = withContext(spool.files) {
        val plan = channel.plan
        val address = runCatching { InetAddress.getAllByName(plan.host!!).toList() }.getOrNull() ?: return@withContext "No existe el servidor ${plan.host}."
        if (!internal && address.any { it.internal() }) return@withContext "El servidor SFTP no puede estar en una dirección interna."
        val secret = secrets.open(tx.inTenant(tenantId) { repository.secret(tenantId, channel.id) }!!, channel.id)
        var presented: String? = null
        SshClient.setUpDefaultClient().use { client ->
            client.serverKeyVerifier = ServerKeyVerifier { _, _, key -> KeyUtils.getFingerPrint(BuiltinDigests.sha256, key).also { presented = it } == plan.hostKey }
            client.hostConfigEntryResolver = HostConfigEntryResolver.EMPTY
            client.keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
            client.start()
            val session = try {
                client.connect(plan.username, InetSocketAddress(address.first(), plan.port)).verify(CONNECT).session
            } catch (_: IOException) { return@withContext "No se pudo conectar con ${plan.host}." }
            session.use {
                val keys = privateKeys(secret)
                if (keys.isEmpty()) session.addPasswordIdentity(secret) else keys.forEach(session::addPublicKeyIdentity)
                try { session.auth().verify(CONNECT) } catch (_: IOException) {
                    return@withContext when {
                        presented == null || presented == plan.hostKey -> "El servidor SFTP rechazó el usuario, la contraseña o la clave."
                        plan.hostKey == null -> "Confirma con el banco que la huella de su servidor es $presented y guárdala en el canal."
                        else -> "La huella del servidor cambió a $presented. No se entró: confirma el cambio con el banco."
                    }
                }
                SftpClientFactory.instance().createSftpClient(session).use { sftp -> fetch(tenantId, channel, sftp) }
            }
        }
    }

    private suspend fun fetch(tenantId: UUID, channel: IntakeChannel, sftp: SftpClient): String? {
        val folder = channel.plan.folder.trimEnd('/').ifEmpty { "/" }
        // Lo tocado hace menos de un minuto puede estar escribiéndose todavía.
        val settled = clock.instant() - Duration.ofMinutes(1)
        val files = try { sftp.readDir(folder).filter { it.attributes.isRegularFile && channel.plan.wants(it.filename) } } catch (_: SftpException) { return "El servidor SFTP no tiene la carpeta «$folder» o no deja leerla." }
            .map { RemoteFile(it.filename, it.attributes.size, it.attributes.modifyTime?.toInstant() ?: Instant.EPOCH) }.filter { it.modifiedAt <= settled }.sortedWith(compareBy({ it.modifiedAt }, { it.name }))
        val refused = ArrayList<String>()
        for (file in tx.inTenant(tenantId) { repository.unseen(tenantId, channel.id, files) }.take(FILES)) {
            try {
                sftp.read(if (folder == "/") "/${file.name}" else "$folder/${file.name}").use { channels.deliver(tenantId, channel.id, file.name, channel.plan.host, pieces(it)) }
            } catch (e: CxException) {
                // Vacío o demasiado grande: se anota y no se vuelve a intentar mientras no cambie.
                refused += "«${file.name}»: ${e.message}"
            }
            // Si algo falla entre recibirlo y anotarlo, se vuelve a traer y se aparta como duplicado.
            tx.inTenant(tenantId) { repository.fetched(tenantId, channel.id, file, clock.instant()) }
        }
        return refused.takeIf { it.isNotEmpty() }?.joinToString(" ")?.take(500)
    }

    private companion object {
        val CONNECT: Duration = Duration.ofSeconds(20)
        const val FILES = 50
    }
}
