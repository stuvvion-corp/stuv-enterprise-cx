package org.stuvvion.cx.support

import java.sql.Connection
import java.sql.DriverManager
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

    fun connect(user: String): Connection = DriverManager.getConnection(container.jdbcUrl, user, PASSWORD)
}
