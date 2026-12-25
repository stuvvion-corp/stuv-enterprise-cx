package org.stuvvion.cx

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.MvpFlow

/** El MVP completo. El mismo recorrido se ejecuta contra las imágenes desplegadas con `./gradlew mvpFlow`. */
@Tag("integration")
class MvpFlowIT : HttpIT() {
    @Test fun `the whole business flow works from the company to the reports`() = MvpFlow(http, owner()).run()

    companion object {
        @JvmStatic @DynamicPropertySource
        fun ingestion(registry: DynamicPropertyRegistry) {
            registry.add("cx.ingestion.workers") { "1" }
            registry.add("cx.ingestion.poll-interval") { "100ms" }
        }
    }
}
