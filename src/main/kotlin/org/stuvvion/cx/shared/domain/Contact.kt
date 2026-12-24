package org.stuvvion.cx.shared.domain

private val EMAIL = Regex("[^\\s@]+@([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}")

fun normalizedEmail(value: String): String =
    value.trim().lowercase().takeIf { it.length <= 254 && EMAIL.matches(it) } ?: throw InvalidInputException("El correo no es válido.")

/** Formato internacional (+593991234567). Un número nacional de Ecuador se completa con su prefijo; el resto debe traer el suyo. */
fun normalizedPhone(value: String): String {
    val text = value.filterNot { it in " -().\t" }
    val phone = when {
        text.startsWith("+") -> text
        text.startsWith("00") -> "+" + text.drop(2)
        text.length in 9..10 && text.startsWith("0") -> "+593" + text.drop(1)
        else -> ""
    }
    if (!PHONE.matches(phone)) throw InvalidInputException("El teléfono no es válido. Usa 0991234567 o el formato internacional +593991234567.")
    return phone
}

private val PHONE = Regex("\\+[1-9][0-9]{7,14}")

/** Texto opcional: en blanco equivale a no tenerlo. */
fun optionalText(value: String?, field: String, max: Int = 120): String? = value?.takeIf { it.isNotBlank() }?.let { requiredText(it, field, max) }
