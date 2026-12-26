package org.stuvvion.cx.shared.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitSingle
import org.springframework.stereotype.Component
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.WorkspaceUnavailableException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Component
class R2dbcTenantTransaction(private val db: DatabaseClient, private val operator: TransactionalOperator, private val databases: Databases) : TenantTransaction {
    override suspend fun <T> inTenant(tenantId: UUID, block: suspend () -> T): T = databases.of(tenantId) {
        operator.executeAndAwait {
            // true = solo dura esta transacción; la conexión vuelve limpia al pool.
            val open = db.sql("SELECT set_config('app.tenant_id', :tenant, true), tenant_open(:tenant::uuid) AS open").bind("tenant", tenantId.toString()).map { r -> r.bool("open") }.awaitSingle()
            if (!open) throw WorkspaceUnavailableException()
            block()
        }
    }
}

fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
fun Readable.instantOrNull(name: String): Instant? = get(name, OffsetDateTime::class.java)?.toInstant()
fun Readable.instant(name: String): Instant = instantOrNull(name)!!
fun Readable.uuidOrNull(name: String): UUID? = get(name, UUID::class.java)
fun Readable.uuid(name: String): UUID = uuidOrNull(name)!!
fun Readable.text(name: String): String = get(name, String::class.java)!!
fun Readable.textOrNull(name: String): String? = get(name, String::class.java)
fun Readable.dateOrNull(name: String): LocalDate? = get(name, LocalDate::class.java)
fun Readable.decimal(name: String): BigDecimal = get(name, BigDecimal::class.java)!!
fun Readable.long(name: String): Long = get(name, Long::class.javaObjectType)!!
fun Readable.int(name: String): Int = intOrNull(name)!!
fun Readable.intOrNull(name: String): Int? = get(name, Int::class.javaObjectType)
fun Readable.bool(name: String): Boolean = get(name, Boolean::class.javaObjectType)!!
fun Readable.bytes(name: String): ByteArray? = get(name, ByteBuffer::class.java)?.let { b -> ByteArray(b.remaining()).also(b::get) }
fun Readable.texts(name: String): List<String> = get(name, Array<String>::class.java)!!.toList()
fun Readable.uuids(name: String): List<UUID> = get(name, Array<UUID>::class.java)!!.toList()
fun Readable.jsonOrNull(name: String, mapper: JsonMapper): Any? = get(name, Json::class.java)?.let { mapper.readValue(it.asString(), Any::class.java) }

fun JsonMapper.toJson(value: Any): Json = Json.of(writeValueAsString(value))

/** R2DBC exige el tipo al enlazar NULL. */
inline fun <reified T : Any> DatabaseClient.GenericExecuteSpec.bindOrNull(name: String, value: T?): DatabaseClient.GenericExecuteSpec =
    if (value == null) bindNull(name, T::class.javaObjectType) else bind(name, value)

/** Condición SQL que limita [column] a las instituciones de quien consulta. Se completa con [bindScope]. */
fun inScope(column: String) = "($column IS NULL OR :scope_all OR $column = ANY(:scope_ids))"
fun DatabaseClient.GenericExecuteSpec.bindScope(scope: InstitutionScope) = bind("scope_all", scope.all).bind("scope_ids", scope.ids.toTypedArray())
