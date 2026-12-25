package org.stuvvion.cx.shared.adapter

import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.crypto.AEADBadTagException
import org.stuvvion.cx.shared.application.SecretBox

/** AES-256-GCM. [key] son 32 bytes en Base64; vacía = no se puede guardar ni leer nada. [previous]: claves anteriores, que solo sirven para leer. */
class AesSecretBox(key: String, previous: List<String> = emptyList()) : SecretBox {
    private val bytes = key.takeIf { it.isNotBlank() }?.let { decoded(it, "CX_TELEPHONY_KEY") }
    private val older = previous.filter { it.isNotBlank() }.map { SecretKeySpec(mac(decoded(it, "CX_PREVIOUS_KEYS"), "seal"), "AES") }
    override val rotating get() = ready && older.isNotEmpty()
    override val ready = bytes != null
    private val random = SecureRandom()
    /** Una clave para cifrar y otra para firmar, las dos derivadas de la del servidor. */
    private val sealing by lazy { SecretKeySpec(mac(bytes!!, "seal"), "AES") }
    private val signing by lazy { mac(bytes!!, "sign") }

    override fun seal(text: String, owner: UUID): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, sealing, nonce, owner).doFinal(text.encodeToByteArray())
    }

    override fun open(sealed: ByteArray, owner: UUID): String = opened(sealed, owner).first

    override fun renew(sealed: ByteArray, owner: UUID): ByteArray? = opened(sealed, owner).let { (text, key) -> if (key === sealing) null else seal(text, owner) }

    /** GCM distingue la clave equivocada: se prueba primero la actual. */
    private fun opened(sealed: ByteArray, owner: UUID): Pair<String, SecretKeySpec> {
        for (key in listOf(sealing) + older) try {
            return cipher(Cipher.DECRYPT_MODE, key, sealed.copyOf(12), owner).doFinal(sealed, 12, sealed.size - 12).decodeToString() to key
        } catch (_: AEADBadTagException) { }
        throw AEADBadTagException("ninguna clave lo abre")
    }

    override fun sign(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(mac(signing, text))

    /** [owner] va autenticado: una contraseña copiada a otra fila no se abre. */
    private fun cipher(mode: Int, key: SecretKeySpec, nonce: ByteArray, owner: UUID) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD(owner.toString().encodeToByteArray())
    }
    private fun decoded(key: String, name: String) = Base64.getDecoder().decode(key.trim()).also { require(it.size == 32) { "$name debe tener 32 bytes en Base64" } }
    private fun mac(key: ByteArray, text: String) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.encodeToByteArray())
}
