package org.stuvvion.cx.shared.adapter

import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.stuvvion.cx.shared.application.SecretBox

/** AES-256-GCM. [key] son 32 bytes en Base64; vacía = no se puede guardar ni leer nada. */
class AesSecretBox(key: String) : SecretBox {
    private val bytes = key.takeIf { it.isNotBlank() }?.let { Base64.getDecoder().decode(it.trim()) }?.also { require(it.size == 32) { "CX_TELEPHONY_KEY debe tener 32 bytes en Base64" } }
    override val ready = bytes != null
    private val random = SecureRandom()
    /** Una clave para cifrar y otra para firmar, las dos derivadas de la del servidor. */
    private val sealing by lazy { SecretKeySpec(mac(bytes!!, "seal"), "AES") }
    private val signing by lazy { mac(bytes!!, "sign") }

    override fun seal(text: String, owner: UUID): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, owner).doFinal(text.encodeToByteArray())
    }

    override fun open(sealed: ByteArray, owner: UUID): String = cipher(Cipher.DECRYPT_MODE, sealed.copyOf(12), owner).doFinal(sealed, 12, sealed.size - 12).decodeToString()

    override fun sign(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(mac(signing, text))

    /** [owner] va autenticado: una contraseña copiada a otra fila no se abre. */
    private fun cipher(mode: Int, nonce: ByteArray, owner: UUID) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, sealing, GCMParameterSpec(128, nonce))
        updateAAD(owner.toString().encodeToByteArray())
    }
    private fun mac(key: ByteArray, text: String) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.encodeToByteArray())
}
