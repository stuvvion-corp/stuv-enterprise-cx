package org.stuvvion.cx.shared.domain

/** Lo único que se guarda como adjunto o documento. Se mira el contenido, no el nombre ni lo que diga quien lo envía. */
enum class FileType(val contentType: String, private val matches: (ByteArray) -> Boolean) {
    JPEG("image/jpeg", { it.at(0, 0xFF, 0xD8, 0xFF) }),
    PNG("image/png", { it.at(0, 0x89, 0x50, 0x4E, 0x47) }),
    GIF("image/gif", { it.at(0, "GIF8") }),
    WEBP("image/webp", { it.at(0, "RIFF") && it.at(8, "WEBP") }),
    PDF("application/pdf", { it.at(0, "%PDF") }),
    OGG("audio/ogg", { it.at(0, "OggS") }),
    MP3("audio/mpeg", { it.at(0, "ID3") || it.at(0, 0xFF, 0xFB) }),
    MP4("video/mp4", { it.at(4, "ftyp") }),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", { it.at(0, "PK") }),
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", { it.at(0, "PK") }),
    TEXT("text/plain", { bytes -> bytes.none { it == 0.toByte() } });

    companion object {
        const val MAX_BYTES = 10 * 1024 * 1024

        fun of(declared: String, bytes: ByteArray): FileType {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) throw InvalidInputException("Un adjunto pesa como máximo 10 MB y no puede estar vacío.")
            val type = declared.substringBefore(';').trim().lowercase()
            return entries.find { it.contentType == type && it.matches(bytes) } ?: throw InvalidInputException("Ese tipo de archivo no se admite o su contenido no corresponde.")
        }

        fun name(raw: String) = requiredText(raw.substringAfterLast('/').substringAfterLast('\\').replace("\"", "'"), "Nombre del archivo", 150)
    }
}

private fun ByteArray.at(from: Int, vararg expected: Int) = size >= from + expected.size && expected.indices.all { this[from + it] == expected[it].toByte() }
private fun ByteArray.at(from: Int, expected: String) = at(from, *expected.map { it.code }.toIntArray())
