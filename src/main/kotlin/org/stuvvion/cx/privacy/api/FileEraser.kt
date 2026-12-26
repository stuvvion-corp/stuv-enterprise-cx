package org.stuvvion.cx.privacy.api

enum class FileStore { RECORDING, ATTACHMENT }

/** Lo implementa quien guarda archivos en disco: así protección de datos los borra sin saber dónde están. */
interface FileEraser {
    val fileStore: FileStore
    /** false = ahora no se pudo y hay que volver a intentarlo. Uno que ya no existe cuenta como borrado. */
    suspend fun eraseFile(file: String): Boolean
}
