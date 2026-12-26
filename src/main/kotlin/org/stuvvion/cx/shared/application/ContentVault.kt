package org.stuvvion.cx.shared.application

import java.io.InputStream
import java.nio.file.Path
import java.util.UUID

/** Un archivo guardado, que se lee igual esté cifrado o no. */
interface StoredContent {
    val size: Long
    /** `skip` no lee lo que salta. */
    fun open(): InputStream
}

/** Cifra los archivos con datos personales. [owner] es de qué archivo se trata: uno copiado en el lugar de otro no se abre. */
interface ContentVault {
    /** false = el servidor no tiene clave y se guardan tal cual. */
    val ready: Boolean
    suspend fun seal(tenantId: UUID, owner: String, content: ByteArray): ByteArray
    /** Devuelve tal cual lo que se guardó sin cifrar. */
    suspend fun open(tenantId: UUID, owner: String, stored: ByteArray): ByteArray
    /** Escribe en [target] el contenido cifrado de [source]. false = ya lo estaba y no se escribió nada. */
    suspend fun sealFile(tenantId: UUID, owner: String, source: Path, target: Path): Boolean
    suspend fun content(tenantId: UUID, owner: String, file: Path): StoredContent
}
