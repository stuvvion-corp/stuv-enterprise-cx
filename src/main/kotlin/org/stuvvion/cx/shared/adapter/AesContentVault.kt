package org.stuvvion.cx.shared.adapter

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.transaction.ReactiveTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.stuvvion.cx.shared.application.ContentVault
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.StoredContent

fun interface ContentKeys { suspend fun of(tenantId: UUID): ByteArray }

/**
 * AES-256-GCM por trozos, para poder leer desde la mitad sin descifrar todo: `CXV1`, 16 bytes al azar y los trozos. Cada archivo usa su propia clave, derivada de la del espacio
 * y de esos 16 bytes. El número de trozo y si es el último van autenticados: no se pueden reordenar, quitar ni cortar.
 */
class AesContentVault(override val ready: Boolean, private val keys: ContentKeys) : ContentVault {
    private val random = SecureRandom()

    override suspend fun seal(tenantId: UUID, owner: String, content: ByteArray): ByteArray {
        if (!ready) return content
        val key = keys.of(tenantId)
        return withContext(Dispatchers.Default) { ByteArrayOutputStream(content.size + 64).also { write(key, "$tenantId/$owner", ByteArrayInputStream(content), it) }.toByteArray() }
    }

    override suspend fun open(tenantId: UUID, owner: String, stored: ByteArray): ByteArray {
        if (!sealed(stored)) return stored
        val key = keys.of(tenantId)
        return withContext(Dispatchers.Default) { SealedStream(BytesChannel(stored), key, "$tenantId/$owner").use { it.readAllBytes() } }
    }

    override suspend fun sealFile(tenantId: UUID, owner: String, source: Path, target: Path): Boolean {
        if (!ready) return false
        val key = keys.of(tenantId)
        return withContext(Dispatchers.IO) {
            // La comprobación y la lectura son del mismo archivo abierto: si otra réplica lo reemplaza por el cifrado, esta sigue leyendo el original.
            Files.newInputStream(source).buffered().use { input ->
                input.mark(MAGIC.size)
                if (input.readNBytes(MAGIC.size).contentEquals(MAGIC)) return@use false
                input.reset()
                Files.newOutputStream(target).buffered().use { write(key, "$tenantId/$owner", input, it) }
                true
            }
        }
    }

    override suspend fun content(tenantId: UUID, owner: String, file: Path): StoredContent {
        val stored = withContext(Dispatchers.IO) { Files.size(file) }
        if (!withContext(Dispatchers.IO) { Files.newInputStream(file).use { sealed(it.readNBytes(MAGIC.size)) } }) return object : StoredContent {
            override val size = stored
            override fun open(): InputStream = Files.newInputStream(file)
        }
        val key = keys.of(tenantId)
        return object : StoredContent {
            override val size = plainSize(stored)
            override fun open(): InputStream = SealedStream(Files.newByteChannel(file), key, "$tenantId/$owner")
        }
    }

    private fun sealed(start: ByteArray) = start.size >= MAGIC.size && MAGIC.indices.all { start[it] == MAGIC[it] }

    private fun write(key: ByteArray, owner: String, input: InputStream, output: OutputStream) {
        val salt = ByteArray(SALT).also(random::nextBytes)
        output.write(MAGIC); output.write(salt)
        val own = derived(key, salt)
        var chunk = input.readNBytes(CHUNK)
        var index = 0
        do {
            val next = if (chunk.size < CHUNK) ByteArray(0) else input.readNBytes(CHUNK)
            output.write(cipher(Cipher.ENCRYPT_MODE, own, index++, next.isEmpty(), owner).doFinal(chunk))
            chunk = next
        } while (chunk.isNotEmpty())
    }

    private companion object {
        val MAGIC = "CXV1".toByteArray()
        const val SALT = 16
        const val HEADER = 20
        const val CHUNK = 65_536
        const val TAG = 16

        fun chunks(stored: Long) = (stored - HEADER + CHUNK + TAG - 1) / (CHUNK + TAG)
        fun plainSize(stored: Long) = stored - HEADER - chunks(stored) * TAG
        fun derived(key: ByteArray, salt: ByteArray) = SecretKeySpec(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(salt), "AES")
        fun cipher(mode: Int, key: SecretKeySpec, index: Int, last: Boolean, owner: String): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG * 8, ByteBuffer.allocate(12).putInt(7, index).put(11, if (last) 1 else 0).array()))
            updateAAD(owner.encodeToByteArray())
        }
    }

    private class SealedStream(private val file: SeekableByteChannel, key: ByteArray, private val owner: String) : InputStream() {
        private val count = chunks(file.size())
        private val length = plainSize(file.size())
        private val own: SecretKeySpec
        private var position = 0L
        private var loaded = -1L
        private var chunk = ByteArray(0)

        init {
            if (count < 1 || length < 0) throw java.io.IOException("archivo cifrado incompleto")
            own = derived(key, ByteBuffer.allocate(HEADER).also { fill(it, 0) }.array().copyOfRange(HEADER - SALT, HEADER))
        }

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

        override fun read(target: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            val index = position / CHUNK
            // Un archivo vacío también se comprueba.
            if (position >= length) { if (loaded != count - 1) load(count - 1); return -1 }
            if (index != loaded) load(index)
            val from = (position % CHUNK).toInt()
            val n = minOf(size, chunk.size - from)
            chunk.copyInto(target, offset, from, from + n)
            position += n
            return n
        }

        override fun skip(n: Long): Long = n.coerceIn(0, length - position).also { position += it }
        override fun available(): Int = if (loaded == position / CHUNK) (chunk.size - position % CHUNK).toInt() else 0
        override fun close() = file.close()

        private fun load(index: Long) {
            val start = HEADER + index * (CHUNK + TAG)
            val buffer = ByteBuffer.allocate(minOf((CHUNK + TAG).toLong(), file.size() - start).toInt())
            fill(buffer, start)
            chunk = cipher(Cipher.DECRYPT_MODE, own, index.toInt(), index == count - 1, owner).doFinal(buffer.array())
            loaded = index
        }

        private fun fill(buffer: ByteBuffer, start: Long) {
            file.position(start)
            while (buffer.hasRemaining()) if (file.read(buffer) < 0) throw java.io.IOException("archivo cifrado incompleto")
        }
    }

    private class BytesChannel(private val bytes: ByteArray) : SeekableByteChannel {
        private var at = 0
        override fun read(target: ByteBuffer): Int {
            if (at >= bytes.size) return -1
            val n = minOf(target.remaining(), bytes.size - at)
            target.put(bytes, at, n); at += n
            return n
        }
        override fun position() = at.toLong()
        override fun position(newPosition: Long) = apply { at = newPosition.toInt() }
        override fun size() = bytes.size.toLong()
        override fun isOpen() = true
        override fun close() = Unit
        override fun write(source: ByteBuffer) = throw UnsupportedOperationException()
        override fun truncate(size: Long) = throw UnsupportedOperationException()
    }
}

/** La clave de cada espacio. Se crea la primera vez que hace falta. */
class R2dbcContentKeys(private val db: DatabaseClient, databases: Databases, manager: ReactiveTransactionManager, private val box: SecretBox) : ContentKeys {
    /** En su propia transacción: si la de quien cifra se deshace, el archivo ya escrito no puede quedar con una clave que no existe. */
    private val alone = R2dbcTenantTransaction(db, TransactionalOperator.create(manager, DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW)), databases)
    private val random = SecureRandom()
    private val known = ConcurrentHashMap<UUID, ByteArray>()

    override suspend fun of(tenantId: UUID): ByteArray = known[tenantId] ?: alone.inTenant(tenantId) {
        db.sql("INSERT INTO content_key (tenant_id, secret) VALUES (:tenant, :secret) ON CONFLICT DO NOTHING").bind("tenant", tenantId)
            .bind("secret", box.seal(Base64.getEncoder().encodeToString(ByteArray(32).also(random::nextBytes)), tenantId)).await()
        db.sql("SELECT secret FROM content_key WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> r.get("secret", ByteArray::class.java)!! }.awaitOne()
    }.let { Base64.getDecoder().decode(box.open(it, tenantId)) }.also { known[tenantId] = it }
}
