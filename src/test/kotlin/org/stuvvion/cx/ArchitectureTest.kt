package org.stuvvion.cx

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.shared.adapter.RunsIn
import kotlin.test.Test

/** Red de seguridad de la arquitectura hexagonal y de la independencia de contextos (cada uno podría pasar a su propio servicio). */
class ArchitectureTest {
    private val base = "org.stuvvion.cx"
    private val imported = ClassFileImporter().withImportOption(ImportOption.DoNotIncludeTests()).importPackages(base)
    private val contexts = listOf("tenancy", "identity", "organization", "configuration", "audit", "events", "customer", "growth", "contactcenter", "telecom", "omnichannel", "operations", "workflow", "backoffice", "revenue", "ingestion", "banking", "intelligence", "notifications", "documents", "knowledge", "outreach", "integrations", "reports", "realtime", "locks", "security", "privacy", "mail")

    @Test fun `domain does not depend on adapters, application or Spring`() {
        noClasses().that().resideInAPackage("..domain..").should().dependOnClassesThat()
            .resideInAnyPackage("..adapter..", "..application..", "org.springframework..", "io.r2dbc..").check(imported)
    }

    @Test fun `application does not depend on adapters or infrastructure`() {
        noClasses().that().resideInAPackage("..application..").should().dependOnClassesThat()
            .resideInAnyPackage("..adapter..", "org.springframework..", "io.r2dbc..").check(imported)
    }

    @Test fun `contexts talk to each other only through api packages`() {
        for (context in contexts) for (other in contexts - context) {
            noClasses().that().resideInAPackage("$base.$context..").should().dependOnClassesThat()
                .resideInAnyPackage("$base.$other.domain..", "$base.$other.application..", "$base.$other.adapter..").check(imported)
        }
    }

    /** Sin papel, una tarea periódica correría en todos los procesos, también en los que atienden llamadas. */
    @Test fun `periodic tasks say which process runs them`() {
        methods().that().areAnnotatedWith(Scheduled::class.java).should().beDeclaredInClassesThat().areAnnotatedWith(RunsIn::class.java).check(imported)
    }

    @Test fun `controllers live only in adapters`() {
        classes().that().areAnnotatedWith(RestController::class.java).should().resideInAPackage("..adapter..").check(imported)
    }
}
