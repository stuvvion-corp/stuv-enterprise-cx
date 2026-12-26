package org.stuvvion.cx.shared.adapter

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.slf4j.LoggerFactory
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.flow
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction

/** Una columna cifrada con la clave del servidor. [owner]: la columna cuyo valor va autenticado. */
private data class SecretColumn(val table: String, val column: String, val owner: String)

/**
 * Pasa lo guardado con una clave anterior del servidor a la actual. Mientras quede algo, la anterior tiene que seguir en `cx.keys.previous`.
 * Una columna cifrada nueva se agrega a [COLUMNS]; una prueba comprueba que no falte ninguna.
 */
@Component
@RunsIn(ProcessRole.JOBS)
class KeyRotation(private val db: DatabaseClient, private val search: TenantSearch, private val tx: TenantTransaction, private val box: SecretBox) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Cuántas pasó y cuántas no se pudieron abrir con ninguna clave. */
    data class Outcome(val renewed: Int, val unreadable: Int)

    @Scheduled(fixedDelay = 60, initialDelay = 1, timeUnit = TimeUnit.MINUTES)
    suspend fun run() {
        if (!box.rotating) return
        try {
            val (renewed, unreadable) = rotate()
            if (unreadable > 0) log.error("key rotation: {} secrets open with no known key", unreadable)
            log.info("key rotation: {} secrets renewed{}", renewed, if (renewed == 0 && unreadable == 0) "; the previous key can be retired" else "")
        } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("key rotation failed: {}", e.javaClass.name) }
    }

    suspend fun rotate(): Outcome {
        var renewed = 0; var unreadable = 0
        for (tenantId in search.withWork("tenants_with_secrets()")) for (c in COLUMNS) tx.inTenant(tenantId) {
            val rows = db.sql("SELECT ${c.owner} AS owner, ${c.column} AS secret FROM ${c.table} WHERE tenant_id = :tenant AND ${c.column} IS NOT NULL").bind("tenant", tenantId)
                .map { r -> r.uuid("owner") to r.get("secret", ByteArray::class.java)!! }.flow().toList()
            for ((owner, old) in rows) {
                val new = try { box.renew(old, owner) } catch (_: Exception) { unreadable++; null } ?: continue
                // Si alguien la cambió mientras tanto, ya quedó con la clave actual.
                renewed += db.sql("UPDATE ${c.table} SET ${c.column} = :new WHERE tenant_id = :tenant AND ${c.owner} = :owner AND ${c.column} = :old").bind("new", new).bind("tenant", tenantId).bind("owner", owner).bind("old", old)
                    .fetch().awaitRowsUpdated().toInt()
            }
        }
        return Outcome(renewed, unreadable)
    }

    companion object {
        private val COLUMNS = listOf(
            SecretColumn("content_key", "secret", "tenant_id"), SecretColumn("telecom_trunk", "secret", "id"), SecretColumn("telecom_device", "secret", "member_id"), SecretColumn("channel_account", "secret", "id"),
            SecretColumn("intake_channel", "secret", "id"), SecretColumn("member_second_step", "secret", "member_id"), SecretColumn("member_second_step", "pending", "member_id"), SecretColumn("sso_provider", "secret", "tenant_id"),
            SecretColumn("invoicing_account", "secret", "id"), SecretColumn("integration", "secret", "id"), SecretColumn("mail_account", "secret", "id"), SecretColumn("mail_link", "secret", "id"),
        )
        val covered: Set<Pair<String, String>> = COLUMNS.map { it.table to it.column }.toSet()
    }
}
