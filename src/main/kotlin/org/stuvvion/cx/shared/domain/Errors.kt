package org.stuvvion.cx.shared.domain

/** Errores de negocio. El adaptador web los traduce a HTTP; el mensaje se muestra a la persona. */
sealed class CxException(message: String) : RuntimeException(message)

class NotFoundException(message: String) : CxException(message)
class ConflictException(message: String) : CxException(message)
class InvalidInputException(message: String) : CxException(message)
class ForbiddenOperationException(message: String) : CxException(message)
class TooManyRequestsException(message: String = "Demasiadas solicitudes. Espera un momento y vuelve a intentarlo.") : CxException(message)
/** Falta el segundo paso en esta sesión. [enrolled] false = antes hay que activarlo. */
class SecondStepRequiredException(val enrolled: Boolean) :
    CxException(if (enrolled) "Escribe el código de tu aplicación de verificación para continuar." else "Activa la verificación en dos pasos para continuar.")
/** La sesión ya no vale y hay que volver a entrar. */
class SessionEndedException : CxException("Tu sesión terminó. Vuelve a entrar.")
/** El espacio se está mudando de base de datos, o la suya no responde. */
class WorkspaceUnavailableException : CxException("Tu espacio está en mantenimiento. Inténtalo de nuevo en unos minutos.")
/** Management no respondió o respondió algo inutilizable. */
class IdentityUnavailableException : CxException("El servicio de identidad no está disponible. Inténtalo de nuevo en unos minutos.")

/** Texto obligatorio, sin espacios sobrantes ni caracteres de control. */
fun requiredText(value: String, field: String, max: Int = 120): String {
    val text = value.trim()
    if (text.isEmpty() || text.length > max || text.any { it.isISOControl() }) throw InvalidInputException("$field: escribe entre 1 y $max caracteres.")
    return text
}

/** La fila cambió desde que se leyó. */
fun staleVersion() = ConflictException("Otra persona modificó este registro. Vuelve a cargarlo antes de guardar.")
