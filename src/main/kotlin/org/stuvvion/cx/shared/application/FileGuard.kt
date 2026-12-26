package org.stuvvion.cx.shared.application

import org.stuvvion.cx.shared.domain.InvalidInputException

enum class FileScan { CLEAN, UNSCANNED }

/** Antivirus para lo que llega entero en memoria: adjuntos y documentos. Si está configurado y no responde, falla: nada pasa sin analizar. */
fun interface FileGuard {
    /** Falla si el archivo trae un virus. */
    suspend fun check(bytes: ByteArray): FileScan
}

fun infected() = InvalidInputException("El antivirus rechazó el archivo.")
