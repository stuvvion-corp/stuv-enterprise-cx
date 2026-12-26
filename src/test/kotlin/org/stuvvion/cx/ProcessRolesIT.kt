package org.stuvvion.cx

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource
import org.stuvvion.cx.events.adapter.EventSchedule
import org.stuvvion.cx.ingestion.adapter.IngestionRuntime
import org.stuvvion.cx.omnichannel.adapter.ChannelRuntime
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.telecom.adapter.VoiceSchedule

private val PERIODIC = mapOf(
    ProcessRole.JOBS to listOf(EventSchedule::class.java, ChannelRuntime::class.java), ProcessRole.VOICE to listOf(VoiceSchedule::class.java), ProcessRole.INGESTION to listOf(IngestionRuntime::class.java),
)

/** El proceso que atiende a las personas no hace trabajo de segundo plano. */
@Tag("integration")
@TestPropertySource(properties = ["cx.roles=web"])
class WebProcessIT : HttpIT() {
    @Test fun `a web process serves people and runs nothing in the background`() {
        assertEquals(200, workspace().get("/api/v1/me").status)
        for (type in PERIODIC.values.flatten()) assertEquals(0, context.getBeanNamesForType(type).size, type.simpleName)
    }
}

@Tag("integration")
@TestPropertySource(properties = ["cx.roles=jobs, Ingestion"])
class WorkerProcessIT : HttpIT() {
    @Test fun `a worker runs its own tasks and serves nobody`() {
        for ((role, types) in PERIODIC) for (type in types) assertEquals(if (role == ProcessRole.VOICE) 0 else 1, context.getBeanNamesForType(type).size, type.simpleName)
        assertEquals(404, owner().get("/api/v1/me").status)
        for (path in listOf("/p/algo", "/intake/v1/files/x", "/internal/telephony/gateways")) http.get().uri(path).exchange().expectStatus().isNotFound
        http.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk
    }

    @Test fun `a role that does not exist stops the start`() {
        assertFailsWith<IllegalArgumentException> { ProcessRole.parse("web,telefonia") }
        assertFailsWith<IllegalArgumentException> { ProcessRole.parse(" , ") }
    }
}
