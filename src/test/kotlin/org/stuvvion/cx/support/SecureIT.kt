package org.stuvvion.cx.support

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.identity.domain.Totp

/** La misma en todas las pruebas: comparten base, y el cambio de clave recorre todos los espacios. */
const val SERVER_KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="

/** [HttpIT] con la clave del servidor, la dirección pública y las carpetas de archivos. Las clases que la usan comparten un solo servicio. */
abstract class SecureIT : HttpIT() {
    /** El código de la aplicación de verificación. [ahead] adelanta periodos: uno ya usado no sirve dos veces. */
    protected fun totp(secret: String, ahead: Long = 0) = Totp.code(secret, Totp.period(Instant.now()) + ahead)

    /** Activa el segundo paso en esta sesión. Devuelve la clave y los códigos de recuperación. */
    protected fun Person.activateSecondStep(): Pair<String, List<String>> {
        val secret = post("/api/v1/security/second-step/enrollment").ok().text("secret")
        return secret to post("/api/v1/security/second-step/confirmation", mapOf("code" to totp(secret))).ok().texts("codes")
    }

    protected fun Person.set(key: String, value: Any) = put("/api/v1/settings/$key", mapOf("value" to value, "expectedVersion" to get("/api/v1/settings").ok().toList().first { it.text("key") == key }["version"].intValue()))

    protected fun code(reply: Reply) = reply.body.text("code")

    companion object {
        val attachments: Path = Files.createTempDirectory("adjuntos")
        val recordings: Path = Files.createTempDirectory("grabaciones")

        @JvmStatic @DynamicPropertySource
        fun secure(registry: DynamicPropertyRegistry) {
            registry.add("cx.telephony.key") { SERVER_KEY }
            registry.add("cx.public.url") { "https://api.cx.andino.ec" }
            registry.add("cx.sso.insecure") { true }
            registry.add("cx.omnichannel.simulator") { "true" }
            registry.add("cx.omnichannel.attachments-dir") { attachments.toString() }
            registry.add("cx.telephony.recordings-dir") { recordings.toString() }
            registry.add("cx.cors.allowed-origins") { "https://cx.andino.ec" }
        }
        fun path(address: String) = URI(address).let { "${it.rawPath}?${it.rawQuery}" }
    }
}
