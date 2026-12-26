package org.stuvvion.cx.support

import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/**
 * PostgreSQL con los mismos dos roles que producción: el migrador es propietario del esquema y la aplicación no lo es.
 * Sin eso las pruebas de aislamiento no probarían nada (un superusuario ignora RLS).
 * Donde no hay Docker, `CX_TEST_POSTGRES=servidor:puerto/base` usa una base vacía ya preparada con esos dos roles.
 */
object TestDatabase {
    const val APP = "stuvcx_app"
    const val MIGRATOR = "stuvcx_migrator"
    const val PASSWORD = "solo-pruebas"

    private val external = System.getenv("CX_TEST_POSTGRES")?.let { Regex("(.+):(\\d+)/(.+)").matchEntire(it)!!.destructured }
    private val container by lazy { PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine")).apply {
        start()
        DriverManager.getConnection(jdbcUrl, username, password).use { c ->
            c.createStatement().use {
                it.execute("CREATE ROLE $MIGRATOR LOGIN PASSWORD '$PASSWORD'")
                it.execute("CREATE ROLE $APP LOGIN PASSWORD '$PASSWORD'")
                it.execute("ALTER SCHEMA public OWNER TO $MIGRATOR")
            }
        }
    } }

    val host: String get() = external?.component1() ?: container.host
    val port: Int get() = external?.component2()?.toInt() ?: container.firstMappedPort
    val database: String get() = external?.component3() ?: container.databaseName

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

    fun connect(user: String, database: String = this.database): Connection = DriverManager.getConnection("jdbc:postgresql://$host:$port/$database", user, PASSWORD)

    /** Ejecuta db/tenant.sh dentro del contenedor, con las órdenes de psql para el origen y el destino. */
    fun tenantScript(vararg arguments: String, from: String = database, to: String = database): String {
        fun psql(name: String) = "psql -U ${container.username} -d $name"
        container.copyFileToContainer(MountableFile.forHostPath("db/tenant.sh", 0b111_101_101), "/tmp/tenant.sh")
        val result = container.execInContainer("env", "FROM=${psql(from)}", "TO=${psql(to)}", "DB_PASSWORD=$PASSWORD", "DB_MIGRATOR_PASSWORD=$PASSWORD", "/tmp/tenant.sh", *arguments)
        check(result.exitCode == 0) { result.stderr }
        return result.stdout
    }
    fun superuser(): Connection = check(external == null) { "Esta prueba necesita un superusuario: solo funciona con Docker." }.let { DriverManager.getConnection(container.jdbcUrl, container.username, container.password) }
}
