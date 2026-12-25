package org.stuvvion.cx.support

import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * PostgreSQL con los mismos dos roles que producción: el migrador es propietario del esquema y la aplicación no lo es.
 * Sin eso las pruebas de aislamiento no probarían nada (un superusuario ignora RLS).
 */
object TestDatabase {
    const val APP = "stuvcx_app"
    const val MIGRATOR = "stuvcx_migrator"
    const val PASSWORD = "solo-pruebas"

    private val container = PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine")).apply {
        start()
        DriverManager.getConnection(jdbcUrl, username, password).use { c ->
            c.createStatement().use {
                it.execute("CREATE ROLE $MIGRATOR LOGIN PASSWORD '$PASSWORD'")
                it.execute("CREATE ROLE $APP LOGIN PASSWORD '$PASSWORD'")
                it.execute("ALTER SCHEMA public OWNER TO $MIGRATOR")
            }
        }
    }

    val host: String get() = container.host
    val port: Int get() = container.firstMappedPort
    val database: String get() = container.databaseName

    /** Las tablas del espacio donde aparece alguno de [needles]. Mira como superusuario: ni RLS ni un permiso que falte pueden esconder un resto. */
    fun findText(tenant: UUID, needles: List<String>): Map<String, List<String>> = superuser().use { c ->
        val tables = c.createStatement().executeQuery("SELECT table_name FROM information_schema.columns WHERE table_schema = 'public' AND column_name = 'tenant_id' ORDER BY 1").let { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() }
        tables.associateWith { table ->
            c.prepareStatement("SELECT t::text FROM $table t WHERE tenant_id = ? AND lower(t::text) LIKE ANY(?)").use { q ->
                q.setObject(1, tenant); q.setArray(2, c.createArrayOf("text", needles.map { "%${it.lowercase()}%" }.toTypedArray()))
                q.executeQuery().let { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() }
            }
        }.filterValues { it.isNotEmpty() }
    }

    fun superuser(): Connection = DriverManager.getConnection(container.jdbcUrl, container.username, container.password)
    fun connect(user: String): Connection = DriverManager.getConnection(container.jdbcUrl, user, PASSWORD)
}
