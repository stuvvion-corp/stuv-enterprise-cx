package org.stuvvion.cx.configuration.api

/** Se consulta dentro de la transacción del tenant. */
fun interface ModulePolicy {
    /** Módulos que el espacio apagó. */
    suspend fun disabledModules(): Set<String>
}

/** Partes de CX que un espacio puede apagar, con los permisos que dejan de valer. La administración y la auditoría no se apagan. */
enum class Module(val code: String, val permissions: List<String>) {
    GROWTH("growth", listOf("growth.", "campaigns.", "leads.", "sales.")),
    CONTACT_CENTER("contact-center", listOf("contact.", "calls.", "recordings.")),
    TELEPHONY("telephony", listOf("telephony.")),
    CHANNELS("channels", listOf("channels.")),
    BROADCASTS("broadcasts", listOf("broadcasts.")),
    INGESTION("ingestion", listOf("ingestion.")),
    BANK_PORTAL("bank-portal", listOf("bank.")),
    BACKOFFICE("backoffice", listOf("backoffice.", "cases.")),
    REVENUE("revenue", listOf("revenue.")),
    TASKS("tasks", listOf("tasks.")),
    WORKFLOWS("workflows", listOf("workflows.", "approvals.")),
    INTEGRATIONS("integrations", listOf("integrations.")),
    KNOWLEDGE("knowledge", listOf("knowledge."));

    fun covers(permission: String) = permissions.any(permission::startsWith)

    companion object { fun of(code: String) = entries.find { it.code == code } }
}
