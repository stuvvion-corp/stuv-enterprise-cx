package org.stuvvion.cx.security.api

import java.util.UUID

enum class AlertSeverity { INFO, WARNING, CRITICAL }

/** Avisa a quien cuida la seguridad del espacio. */
interface Alerts {
    /** Dentro de la transacción del tenant. Mientras la misma [kind] sobre el mismo [subject] siga abierta, repetirla solo suma. [detail] sin secretos ni datos personales de clientes. */
    suspend fun raise(tenantId: UUID, kind: String, subject: String, severity: AlertSeverity, title: String, detail: String?)
}
