package org.stuvvion.cx.shared.application

import java.util.UUID

/** Cifra lo que hay que poder leer después: las contraseñas de los carriers y de los teléfonos, las claves de los canales y las de verificación en dos pasos. */
interface SecretBox {
    /** false = falta la clave en el servidor. */
    val ready: Boolean
    fun seal(text: String, owner: UUID): ByteArray
    fun open(sealed: ByteArray, owner: UUID): String
    /** Contraseña que solo este servidor puede calcular a partir de [text]. */
    fun sign(text: String): String
}
