package org.stuvvion.cx.ingestion.adapter

import jakarta.mail.Authenticator
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeUtility
import jakarta.mail.search.FlagTerm
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Duration
import java.util.Properties
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.DirectoryHandle
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.Handle
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.slf4j.LoggerFactory
import org.stuvvion.cx.ingestion.application.ChannelSecrets
import org.stuvvion.cx.ingestion.application.ChannelService
import org.stuvvion.cx.ingestion.application.IngestionDirectory
import org.stuvvion.cx.ingestion.application.IngestionWork
import org.stuvvion.cx.ingestion.application.IntakeChannelRepository
import org.stuvvion.cx.ingestion.application.MalwareScanner
import org.stuvvion.cx.ingestion.application.PublicKeyCheck
import org.stuvvion.cx.ingestion.application.Scan
import org.stuvvion.cx.ingestion.application.Spool
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ChannelPlan
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.shared.adapter.internal
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.CxException

internal fun pieces(input: InputStream): Flow<ByteArray> = flow { while (true) { val bytes = input.readNBytes(65_536); if (bytes.isEmpty()) break; emit(bytes) } }

// ---- antivirus ----
/** ClamAV por red (clamd). Sin dirección, los archivos siguen y quedan marcados como «sin analizar». */
class ClamAvScanner(address: String, private val spool: Spool) : MalwareScanner {
    private val target = address.trim().takeIf { it.isNotEmpty() }?.let { it.substringBeforeLast(':') to it.substringAfterLast(':').toInt() }

    override suspend fun scan(file: Path): Scan {
        val (host, port) = target ?: return Scan.NotScanned
        return withContext(spool.files) {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 5_000)
                socket.soTimeout = 120_000
                val out = DataOutputStream(socket.getOutputStream().buffered())
                out.write("zINSTREAM\u0000".encodeToByteArray())
                Files.newInputStream(file).use { input -> while (true) { val bytes = input.readNBytes(65_536); if (bytes.isEmpty()) break; out.writeInt(bytes.size); out.write(bytes) } }
                out.writeInt(0)
                out.flush()
                val reply = DataInputStream(socket.getInputStream()).readNBytes(1_000).decodeToString().trim('\u0000', '\n', ' ')
                when {
                    reply.endsWith(" OK") -> Scan.Clean
                    reply.endsWith(" FOUND") -> Scan.Infected(reply.substringAfter(": ").removeSuffix(" FOUND").take(100))
                    else -> throw IOException("clamd: respuesta inesperada")
                }
            }
        }
    }
}

// ---- SFTP ----
private fun publicKey(text: String): PublicKey? = runCatching { AuthorizedKeyEntry.parseAuthorizedKeyEntry(text).resolvePublicKey(null, null, null) }.getOrNull()

/** Las claves de un texto PEM u OpenSSH sin contraseña; vacío si no se puede leer. */
internal fun privateKeys(text: String): List<KeyPair> = runCatching { SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("clave"), text.byteInputStream(), null)?.toList() }.getOrNull().orEmpty()

class SshKeyCheck : PublicKeyCheck {
    override fun validPrivate(key: String) = privateKeys(key).isNotEmpty()
    override fun valid(key: String): Boolean { val parsed = publicKey(key) ?: return false; return parsed !is RSAPublicKey || parsed.modulus.bitLength() >= 2048 }
}

/**
 * Servidor SFTP de solo entrega: cada usuario entra con su clave pública y ve únicamente su carpeta. Un archivo pasa a CX cuando el cliente
 * lo cierra (o le quita la extensión .part, .tmp o .filepart); si la conexión se corta a medias, no se procesa.
 */
class SftpIntake(private val channels: ChannelService, private val folder: Path, private val hostKey: Path, private val port: Int, private val maxBytes: Long) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var server: SshServer? = null
    val enabled get() = port > 0
    val listeningPort get() = server?.port
    /** Para que la institución compruebe que se conecta a este servidor y no a otro. */
    var fingerprint: String? = null
        private set

    fun start() {
        if (!enabled) return
        Files.createDirectories(folder)
        hostKey.toAbsolutePath().parent?.let(Files::createDirectories)
        val keys = SimpleGeneratorHostKeyProvider(hostKey).apply { algorithm = KeyUtils.RSA_ALGORITHM; keySize = 3072 }
        fingerprint = KeyUtils.getFingerPrint(keys.loadKeys(null).first().public)
        server = SshServer.setUpDefaultServer().apply {
            port = this@SftpIntake.port
            keyPairProvider = keys
            userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
            setPublickeyAuthenticator { user, key, session -> authenticate(user, key, session) }
            fileSystemFactory = object : VirtualFileSystemFactory() { override fun getUserHomeDir(session: SessionContext): Path = home(session.getAttribute(OWNER) ?: throw IOException("sin canal")) }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build().apply { addSftpEventListener(Deliveries()) })
            shellFactory = null
            commandFactory = null
            CoreModuleProperties.IDLE_TIMEOUT.set(this, Duration.ofMinutes(5))
            CoreModuleProperties.AUTH_TIMEOUT.set(this, Duration.ofSeconds(30))
            CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(this, 5)
            CoreModuleProperties.MAX_AUTH_REQUESTS.set(this, 6)
            start()
        }
    }

    fun stop() { server?.stop(true); server = null }

    /** Lo que quedó de entregas a medias. */
    fun clean(before: java.time.Instant) {
        if (!enabled || !Files.isDirectory(folder)) return
        Files.walk(folder).use { all -> all.filter { Files.isRegularFile(it) && Files.getLastModifiedTime(it).toInstant() < before }.forEach { Files.deleteIfExists(it) } }
    }

    private fun home(owner: Pair<UUID, UUID>): Path = Files.createDirectories(folder.resolve(owner.second.toString()))

    private fun authenticate(user: String, key: PublicKey, session: ServerSession): Boolean {
        val (tenantId, channel) = runBlocking { channels.identify(Channel.SFTP, user) } ?: return false
        if (channel.plan.publicKeys.none { KeyUtils.compareKeys(publicKey(it), key) }) return false
        session.setAttribute(OWNER, tenantId to channel.id)
        return true
    }

    private inner class Deliveries : SftpEventListener {
        override fun opening(session: ServerSession, remoteHandle: String, localHandle: Handle) {
            if (localHandle is DirectoryHandle) return
            Files.list(home(session.getAttribute(OWNER))).use { if (it.count() > MAX_FILES) throw IOException("Hay demasiados archivos sin terminar en la carpeta.") }
        }
        override fun writing(session: ServerSession, remoteHandle: String, localHandle: FileHandle, offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int) {
            if (offset + dataLen > maxBytes) throw IOException("El archivo supera el máximo de ${maxBytes / 1_048_576} MB.")
        }
        override fun closed(session: ServerSession, remoteHandle: String, localHandle: Handle, thrown: Throwable?) {
            if (thrown == null && localHandle is FileHandle && java.nio.file.StandardOpenOption.WRITE in localHandle.openOptions && !partial(localHandle.file)) deliver(session, localHandle.file)
        }
        override fun moved(session: ServerSession, srcPath: Path, dstPath: Path, opts: Collection<java.nio.file.CopyOption>, thrown: Throwable?) {
            if (thrown == null && partial(srcPath) && !partial(dstPath) && Files.isRegularFile(dstPath)) deliver(session, dstPath)
        }
        override fun linking(session: ServerSession, source: Path, target: Path, symLink: Boolean) = throw IOException("No se admiten enlaces.")
        override fun creating(session: ServerSession, path: Path, attrs: Map<String, *>) = throw IOException("No se admiten carpetas.")

        private fun partial(path: Path) = path.fileName.toString().substringAfterLast('.', "").lowercase() in setOf("part", "tmp", "filepart")

        /** Si CX no lo acepta, el cliente ve el error y el archivo se borra: tiene que enviarlo de nuevo. */
        private fun deliver(session: ServerSession, file: Path) {
            val (tenantId, channelId) = session.getAttribute(OWNER)
            try {
                runBlocking { Files.newInputStream(file).use { channels.deliver(tenantId, channelId, file.fileName.toString(), session.username, pieces(it)) } }
            } catch (e: CxException) {
                throw IOException(e.message)
            } catch (e: Exception) {
                log.error("sftp delivery failed: {}", e.javaClass.name)
                throw IOException("No se pudo recibir el archivo. Inténtalo de nuevo.")
            } finally {
                Files.deleteIfExists(file)
            }
        }
    }

    private companion object {
        val OWNER = AttributeRepository.AttributeKey<Pair<UUID, UUID>>()
        const val MAX_FILES = 50
    }
}

// ---- correo ----
/** Por qué no se confía en un mensaje, o null. Un remitente se escribe en segundos: solo vale lo que comprobó el servidor de correo propio. */
internal fun distrust(plan: ChannelPlan, from: List<String>, authentication: List<String>): String? {
    val sender = from.singleOrNull()?.lowercase() ?: return "El mensaje no tiene un único remitente"
    if (!plan.allows(sender)) return "El remitente $sender no está autorizado"
    // El servidor propio añade su comprobación arriba del todo; las de más abajo pudo escribirlas quien envía.
    val result = authentication.firstOrNull()?.replace(Regex("\\s+"), " ")?.trim()?.lowercase()
    if (result == null || result.substringBefore(';').trim().substringBefore(' ') != plan.authServer) return "Tu servidor de correo no comprobó quién lo envía"
    val domain = sender.substringAfterLast('@')
    val checks = result.substringAfter(';').replace(Regex("\\([^)]*\\)"), "").split(';').map { it.trim() }
    val dmarc = checks.any { c -> c.startsWith("dmarc=pass") && Regex("header\\.from=([^ ]+)").find(c)?.groupValues?.get(1)?.trim('"') == domain }
    val dkim = checks.any { c -> c.startsWith("dkim=pass") && Regex("header\\.(?:d|i)=@?([^ ]+)").find(c)?.groupValues?.get(1)?.trim('"')?.substringAfterLast('@') == domain }
    return if (dmarc || dkim) null else "El mensaje no demuestra que venga de $domain (DMARC o DKIM)"
}

/** Revisa los buzones y entrega los adjuntos. [insecure] permite IMAP sin cifrar y direcciones internas: solo para desarrollo y pruebas. */
class MailIntake(
    private val channels: ChannelService, private val repository: IntakeChannelRepository, private val directory: IngestionDirectory, private val secrets: ChannelSecrets, private val spool: Spool, private val tx: TenantTransaction,
    private val clock: Clock, private val interval: Duration, private val insecure: Boolean,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    suspend fun round() {
        for (tenantId in directory.tenantsWith(IngestionWork.MAIL)) for (channel in tx.inTenant(tenantId) { repository.takeDue(tenantId, Channel.EMAIL, clock.instant(), clock.instant() + interval) }) {
            val error = try { check(tenantId, channel); null } catch (e: CancellationException) { throw e } catch (e: Exception) {
                log.warn("mailbox failed: {}", e.javaClass.simpleName)
                when (e) { is jakarta.mail.AuthenticationFailedException -> "El buzón rechazó el usuario o la contraseña."; is CxException -> e.message!!; is jakarta.mail.FolderNotFoundException -> "El buzón no tiene la carpeta indicada."; else -> "No se pudo leer el buzón." }
            }
            if (error != null) tx.inTenant(tenantId) { repository.used(tenantId, channel.id, clock.instant(), error) } else if (channel.lastError != null) tx.inTenant(tenantId) { repository.used(tenantId, channel.id, clock.instant(), null) }
        }
    }

    private suspend fun check(tenantId: UUID, channel: IntakeChannel) = withContext(spool.files) {
        val plan = channel.plan
        val host = plan.host!!
        if (!insecure && InetAddress.getAllByName(host).any { it.internal() }) throw org.stuvvion.cx.shared.domain.InvalidInputException("El buzón no puede estar en una dirección interna.")
        val password = secrets.open(tx.inTenant(tenantId) { repository.secret(tenantId, channel.id) }!!, channel.id)
        val protocol = if (insecure) "imap" else "imaps"
        val settings = Properties().apply {
            put("mail.$protocol.ssl.checkserveridentity", "true")
            for (limit in listOf("connectiontimeout", "timeout", "writetimeout")) put("mail.$protocol.$limit", "20000")
            put("mail.$protocol.partialfetch", "true")
        }
        Session.getInstance(settings, object : Authenticator() { override fun getPasswordAuthentication() = PasswordAuthentication(plan.username, password) }).getStore(protocol).use { store ->
            store.connect(host, plan.port, plan.username, password)
            store.getFolder(plan.folder).use { folder ->
                folder.open(Folder.READ_WRITE)
                for (message in folder.search(FlagTerm(Flags(Flags.Flag.SEEN), false)).take(MESSAGES)) {
                    deliver(tenantId, channel, message)
                    // Después de entregar: si algo falla antes, el mensaje se vuelve a leer y lo repetido se aparta como duplicado.
                    message.setFlag(Flags.Flag.SEEN, true)
                }
            }
        }
    }

    private suspend fun deliver(tenantId: UUID, channel: IntakeChannel, message: Message) {
        val from = message.from.orEmpty().map { (it as? InternetAddress)?.address.orEmpty() }
        val reason = distrust(channel.plan, from, message.getHeader("Authentication-Results")?.toList().orEmpty())
        val attachments = ArrayList<Pair<String, Part>>()
        collect(message, attachments, 0)
        for ((name, part) in attachments.take(ATTACHMENTS)) {
            try {
                part.inputStream.use { channels.deliver(tenantId, channel.id, name, from.firstOrNull()?.take(254)?.ifEmpty { null } ?: "remitente desconocido", pieces(it), reason) }
            } catch (e: CxException) {
                // Un adjunto vacío o demasiado grande no detiene a los demás.
                log.warn("mail attachment rejected: {}", e.javaClass.simpleName)
            }
        }
    }

    private fun collect(part: Part, into: MutableList<Pair<String, Part>>, depth: Int) {
        if (depth > 5) return
        val content = if (part.isMimeType("multipart/*")) part.content as? Multipart else null
        if (content != null) return repeat(content.count) { collect(content.getBodyPart(it), into, depth + 1) }
        val name = part.fileName?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) } ?: return
        // Las imágenes de la firma no son archivos entregados.
        if (part.isMimeType("image/*") && !Part.ATTACHMENT.equals(part.disposition, ignoreCase = true)) return
        into += name to part
    }

    private companion object {
        const val MESSAGES = 50
        const val ATTACHMENTS = 20
    }
}
