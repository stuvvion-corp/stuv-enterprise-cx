package org.stuvvion.cx.shared.domain

import java.security.MessageDigest
import java.util.Base64

/** Huella con la que se guarda lo que solo hay que comparar. Para valores al azar o ya secretos: una contraseña necesitaría otra cosa. */
fun fingerprint(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))
