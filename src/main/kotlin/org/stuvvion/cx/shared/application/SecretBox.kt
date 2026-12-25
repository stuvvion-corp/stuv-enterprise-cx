package org.stuvvion.cx.shared.application

import java.util.UUID

/** Cifra lo que hay que poder leer después: las contraseñas de los carriers y de los teléfonos, las claves de los canales y las de verificación en dos pasos. */
interface SecretBox {
    /** false = falta la clave en el servidor. */
    val ready: Boolean
    fun seal(text: String, owner: UUID): ByteArray
    fun open(sealed: ByteArray, owner: UUID): String
    /** true = el servidor conserva una clave anterior mientras se pasa todo a la actual. */
    val rotating: Boolean
    /** Lo mismo, cifrado con la clave actual; null si ya lo estaba. Falla si no lo abre ninguna. */
    fun renew(sealed: ByteArray, owner: UUID): ByteArray?
    /** Contraseña que solo este servidor puede calcular a partir de [text]. */
    fun sign(text: String): String
}
