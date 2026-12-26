package org.stuvvion.cx

import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.stuvvion.cx.shared.adapter.AesContentVault
import org.stuvvion.cx.shared.adapter.AesSecretBox
import org.stuvvion.cx.shared.adapter.served

class ContentVaultTest {
    private val tenant = UUID.randomUUID()
    private val vault = AesContentVault(true) { t -> ByteArray(32) { (it + t.hashCode()).toByte() } }
    private val sizes = listOf(0, 1, 65_535, 65_536, 65_537, 131_072, 200_000)

    @Test fun `what is sealed comes back whole, whatever its size`() = runTest {
        for (size in sizes) {
            val content = Random(size).nextBytes(size)
            val sealed = vault.seal(tenant, "a", content)
            assertContentEquals(content, vault.open(tenant, "a", sealed), "$size")
            assertFalse(vault.seal(tenant, "a", content).contentEquals(sealed))
            val source = Files.createTempFile("claro", ".wav").also { Files.write(it, content) }
            val target = Files.createTempFile("cifrado", ".wav")
            assertTrue(vault.sealFile(tenant, "b", source, target))
            assertFalse(vault.sealFile(tenant, "b", target, source), "no se cifra dos veces")
            val stored = vault.content(tenant, "b", target)
            assertEquals(size.toLong(), stored.size)
            assertContentEquals(content, stored.open().use { it.readAllBytes() })
            for (from in listOf(0, 1, 65_530, 65_536, 150_000).filter { it < size }) assertContentEquals(content.copyOfRange(from, size), stored.open().use { it.skipNBytes(from.toLong()); it.readAllBytes() })
        }
    }

    @Test fun `a changed, cut, reordered or borrowed file does not open`() = runTest {
        val sealed = vault.seal(tenant, "a", ByteArray(200_000) { 1 })
        val step = 65_536 + 16
        assertFails { vault.open(tenant, "b", sealed) }
        assertFails { vault.open(UUID.randomUUID(), "a", sealed) }
        for (at in listOf(4, 25, sealed.size - 1)) assertFails { vault.open(tenant, "a", sealed.copyOf().also { it[at] = (it[at] + 1).toByte() }) }
        for (length in listOf(10, 20, 100, 20 + step, 20 + 2 * step)) assertFails("$length") { vault.open(tenant, "a", sealed.copyOf(length)) }
        val head = sealed.copyOf(20); val first = sealed.copyOfRange(20, 20 + step); val second = sealed.copyOfRange(20 + step, 20 + 2 * step)
        assertFails { vault.open(tenant, "a", head + second + first + sealed.copyOfRange(20 + 2 * step, sealed.size)) }
    }

    @Test fun `without a key files are kept as they are and what was stored before still opens`() = runTest {
        val plain = AesContentVault(false) { error("no hay clave") }
        assertContentEquals(byteArrayOf(1, 2, 3), plain.seal(tenant, "a", byteArrayOf(1, 2, 3)))
        assertContentEquals(byteArrayOf(1, 2, 3), vault.open(tenant, "a", byteArrayOf(1, 2, 3)))
    }

    @Test fun `a player can ask for a part of a recording`() = runTest {
        val content = Random(1).nextBytes(200_000)
        val file = Files.createTempFile("cifrado", ".wav").also { Files.write(it, vault.seal(tenant, "a", content)) }
        suspend fun ask(range: String?) = vault.content(tenant, "a", file).served(MediaType("audio", "wav"), HttpHeaders().apply { range?.let { set(HttpHeaders.RANGE, it) } }).let { answer ->
            answer to answer.body?.collectList()?.block()?.flatMap { b -> ByteArray(b.readableByteCount()).also(b::read).toList() }?.toByteArray()
        }
        ask(null).let { (answer, body) -> assertEquals(200, answer.statusCode.value()); assertContentEquals(content, body) }
        ask("bytes=100000-100099").let { (answer, body) ->
            assertEquals(206, answer.statusCode.value()); assertEquals("bytes 100000-100099/200000", answer.headers.getFirst("Content-Range")); assertContentEquals(content.copyOfRange(100_000, 100_100), body)
        }
        assertContentEquals(content.copyOfRange(150_000, 200_000), ask("bytes=150000-").second)
        assertContentEquals(content.copyOfRange(199_990, 200_000), ask("bytes=-10").second)
        assertEquals(416, ask("bytes=300000-").first.statusCode.value())
    }

    @Test fun `changing the server key keeps everything readable until it is renewed`() {
        fun key(n: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { n.toByte() })
        val owner = UUID.randomUUID()
        val old = AesSecretBox(key(1)).seal("clave", owner)
        val box = AesSecretBox(key(2), listOf(key(1)))
        assertTrue(box.rotating); assertEquals("clave", box.open(old, owner))
        val renewed = assertNotNull(box.renew(old, owner))
        assertNull(box.renew(renewed, owner))
        assertEquals("clave", AesSecretBox(key(2)).open(renewed, owner))
        assertFails { AesSecretBox(key(3), listOf(key(4))).renew(old, owner) }
    }
}
