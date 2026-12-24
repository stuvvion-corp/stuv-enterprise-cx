package org.stuvvion.cx.shared.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitSingle
import org.springframework.stereotype.Component
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.stuvvion.cx.shared.application.TenantTransaction
import tools.jackson.databind.json.JsonMapper

@Component
class R2dbcTenantTransaction(private val db: DatabaseClient, private val operator: TransactionalOperator) : TenantTransaction {
    override suspend fun <T> inTenant(tenantId: UUID, block: suspend () -> T): T = operator.executeAndAwait {
        // true = solo dura esta transacción; la conexión vuelve limpia al pool.
        db.sql("SELECT set_config('app.tenant_id', :tenant, true)").bind("tenant", tenantId.toString()).fetch().awaitSingle()
        block()
    }
}

fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
fun Readable.instantOrNull(name: String): Instant? = get(name, OffsetDateTime::class.java)?.toInstant()
fun Readable.instant(name: String): Instant = instantOrNull(name)!!
fun Readable.uuidOrNull(name: String): UUID? = get(name, UUID::class.java)
fun Readable.uuid(name: String): UUID = uuidOrNull(name)!!
fun Readable.text(name: String): String = get(name, String::class.java)!!
fun Readable.long(name: String): Long = get(name, Long::class.javaObjectType)!!
fun Readable.int(name: String): Int = intOrNull(name)!!
fun Readable.intOrNull(name: String): Int? = get(name, Int::class.javaObjectType)
fun Readable.bool(name: String): Boolean = get(name, Boolean::class.javaObjectType)!!
fun Readable.texts(name: String): List<String> = get(name, Array<String>::class.java)!!.toList()
fun Readable.uuids(name: String): List<UUID> = get(name, Array<UUID>::class.java)!!.toList()
fun Readable.jsonOrNull(name: String, mapper: JsonMapper): Any? = get(name, Json::class.java)?.let { mapper.readValue(it.asString(), Any::class.java) }

fun JsonMapper.toJson(value: Any): Json = Json.of(writeValueAsString(value))

/** R2DBC exige el tipo al enlazar NULL. */
inline fun <reified T : Any> DatabaseClient.GenericExecuteSpec.bindOrNull(name: String, value: T?): DatabaseClient.GenericExecuteSpec =
    if (value == null) bindNull(name, T::class.javaObjectType) else bind(name, value)
