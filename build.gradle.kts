plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.dependency.management)
}

group = "org.stuvvion"
version = "0.0.1-SNAPSHOT"
description = "STUV Enterprise CX"

kotlin {
    jvmToolchain((findProperty("javaVersion") as String? ?: System.getenv("JAVA_VERSION") ?: "25").toInt())
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

repositories {
    mavenCentral()
}

// Pruebas de carga (docs/capacidad.md). Aparte de las demás: no se ejecutan con `test` ni con `build`.
val load = sourceSets.create("load") {
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}
configurations[load.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[load.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get(), configurations.runtimeOnly.get())

dependencies {
    // Web reactivo (WebFlux es obligatorio: no añadir spring-boot-starter-web)
    implementation(libs.boot.webflux)
    implementation(libs.boot.webclient)
    implementation(libs.boot.validation)
    implementation(libs.boot.security)
    implementation(libs.boot.oauth2.resource.server)
    implementation(libs.boot.actuator)
    implementation(libs.boot.mail)
    implementation(libs.springdoc.webflux.ui)

    // Persistencia reactiva: R2DBC. JDBC existe SOLO para que Flyway migre.
    implementation(libs.boot.data.r2dbc)
    implementation(libs.r2dbc.postgresql)
    implementation(libs.boot.flyway)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql.jdbc)

    // Recepción de archivos: Excel, servidor SFTP (BouncyCastle lee las claves Ed25519) y buzones IMAP.
    implementation(libs.poi.ooxml)
    implementation(libs.sshd.sftp)
    runtimeOnly(libs.bouncycastle.provider)
    runtimeOnly(libs.bouncycastle.pkix)
    implementation(libs.angus.mail)

    // Inteligencia: SDK oficial de Claude.
    implementation(libs.anthropic)

    implementation(libs.micrometer.prometheus)
    implementation(libs.jackson.kotlin)
    implementation(libs.kotlin.reflect)
    implementation(libs.reactor.kotlin)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.reactor)

    testImplementation(libs.boot.test)
    testImplementation(libs.reactor.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.security.test)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.greenmail)
    testImplementation(libs.archunit.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test> { useJUnitPlatform() }

tasks.test { useJUnitPlatform { excludeTags("integration") } }

// Requiere Docker (Testcontainers). Ejecutar: ./gradlew integrationTest
tasks.register<Test>("integrationTest") {
    // Cada proceso levanta su propia base: las clases no se estorban.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 3)
    // Cada clase deja su aplicación abierta hasta el final del proceso: con los 512 MB de Gradle ya no caben.
    maxHeapSize = "1536m"
    description = "Pruebas de integración con PostgreSQL real (Testcontainers)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    shouldRunAfter(tasks.test)
}

// El recorrido del MVP contra un CX desplegado para ensayo, con Management simulado (stuvvion-infra, ensayo/cx). Nunca contra producción: crea datos.
// Ejecutar: ./gradlew mvpFlow -Purl=https://cx.ejemplo -Porganization=UUID [-PmanagementPort=8099]
tasks.register<JavaExec>("mvpFlow") {
    description = "Recorre el MVP de principio a fin contra un servidor de ensayo."
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "org.stuvvion.cx.support.MvpFlowKt"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
    systemProperty("management.host", "0.0.0.0")
    systemProperty("management.port", findProperty("managementPort") ?: "8099")
    args(findProperty("url") ?: "", findProperty("organization") ?: "")
}

// Requiere Docker. Ejecutar: ./gradlew loadTest -Pscenario=desk|dialer|media [-Psteps=100,200,400]
tasks.register<JavaExec>("loadTest") {
    description = "Prueba de carga en local contra el jar real. No toca servidores ni carriers."
    group = "verification"
    classpath = load.runtimeClasspath
    mainClass = "org.stuvvion.cx.load.LoadTestKt"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    dependsOn(tasks.bootJar)
    jvmArgs("-Dstdout.encoding=UTF-8")
    listOf("scenario", "steps", "hold", "cores", "pool", "phone", "image", "customers", "processes").forEach { name -> findProperty(name)?.let { systemProperty(name, it) } }
    systemProperty("jar", tasks.bootJar.get().archiveFile.get().asFile.path)
    systemProperty("report", layout.buildDirectory.dir("reports/load").get().asFile.path)
}

tasks.bootJar { archiveFileName.set("stuv-enterprise-cx.jar") }
