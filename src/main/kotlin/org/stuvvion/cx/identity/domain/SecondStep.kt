package org.stuvvion.cx.identity.domain

import java.net.URLEncoder
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.fold

/** Códigos de 6 cifras que cambian cada 30 segundos (RFC 6238 con SHA-1): lo que entienden todas las aplicaciones de verificación. */
object Totp {
    private const val PERIOD = 30L
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val random = SecureRandom()

    fun newSecret(): String = base32(ByteArray(20).also(random::nextBytes))

    fun code(secret: String, period: Long): String {
        val hash = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(bytes(secret), "HmacSHA1")) }.doFinal(ByteArray(8) { (period shr (56 - 8 * it)).toByte() })
        val at = hash.last().toInt() and 0xf
        val number = (0..3).fold(0) { n, i -> (n shl 8) or (hash[at + i].toInt() and 0xff) } and Int.MAX_VALUE
        return (number % 1_000_000).toString().padStart(6, '0')
    }

    fun period(at: Instant) = at.epochSecond / PERIOD

    /** El periodo del código, o null si no vale. Admite un periodo de diferencia de reloj; [after] es el último usado, y ni ese ni los anteriores sirven otra vez. */
    fun accept(secret: String, code: String, at: Instant, after: Long): Long? {
        val now = period(at)
        return (now - 1..now + 1).firstOrNull { it > after && code(secret, it) == code }
    }

    /** Lo que se muestra como código QR. */
    fun uri(secret: String, account: String): String {
        fun String.encoded() = URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")
        return "otpauth://totp/${"STUV Enterprise CX".encoded()}:${account.encoded()}?secret=$secret&issuer=${"STUV Enterprise CX".encoded()}&algorithm=SHA1&digits=6&period=$PERIOD"
    }

    fun recoveryCodes(): List<String> = List(10) { List(10) { ALPHABET[random.nextInt(32)] }.joinToString("").let { "${it.take(5)}-${it.drop(5)}" } }

    private fun base32(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xff).toString(2).padStart(8, '0') }.chunked(5).joinToString("") { ALPHABET[it.padEnd(5, '0').toInt(2)].toString() }
    private fun bytes(text: String) = text.map { ALPHABET.indexOf(it).toString(2).padStart(5, '0') }.joinToString("").chunked(8).filter { it.length == 8 }.map { it.toInt(2).toByte() }.toByteArray()
}

/** [secret] y [pending] van cifrados. [pending]: lo que se está activando y todavía no se demostró. */
class SecondStep(
    val memberId: UUID, val secret: ByteArray? = null, val pending: ByteArray? = null, val confirmedAt: Instant? = null,
    val lastPeriod: Long = 0, val failures: Int = 0, val lockedUntil: Instant? = null,
) {
    val active get() = secret != null

    fun locked(now: Instant) = lockedUntil?.isAfter(now) == true

    fun failed(now: Instant) = if (failures + 1 >= MAX_FAILURES) with(failures = 0, lockedUntil = now + LOCK) else with(failures = failures + 1)
    fun passed(period: Long) = with(lastPeriod = maxOf(period, lastPeriod), failures = 0, lockedUntil = null)
    fun starting(sealed: ByteArray) = with(pending = sealed)
    fun confirmed(period: Long, now: Instant) = SecondStep(memberId, pending, null, now, period)

    private fun with(pending: ByteArray? = this.pending, lastPeriod: Long = this.lastPeriod, failures: Int = this.failures, lockedUntil: Instant? = this.lockedUntil) =
        SecondStep(memberId, secret, pending, confirmedAt, lastPeriod, failures, lockedUntil)

    companion object {
        const val MAX_FAILURES = 5
        val LOCK: Duration = Duration.ofMinutes(15)
    }
}
