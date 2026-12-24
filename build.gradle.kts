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
    description = "Pruebas de integración con PostgreSQL real (Testcontainers)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    shouldRunAfter(tasks.test)
}

tasks.bootJar { archiveFileName.set("stuv-enterprise-cx.jar") }
