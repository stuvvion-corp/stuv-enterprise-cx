package org.stuvvion.cx

import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.stuvvion.cx.support.FakeSmtp
import org.stuvvion.cx.support.HttpIT

@Tag("integration")
class InvitationMailIT : HttpIT() {
    private fun mails(to: String, expected: Int): List<FakeSmtp.Mail> {
        repeat(100) {
            FakeSmtp.received.filter { it.to == to }.takeIf { it.size >= expected }?.let { return it }
            Thread.sleep(100)
        }
        error("No llegó el correo a $to")
    }

    @Test fun `an invitation is mailed, can be resent, and only while pending`() {
        val admin = workspace()
        val roleId = role(admin, "Agente", "members.read")
        val email = "nueva-${UUID.randomUUID().toString().take(8)}@andino.ec"
        val id = invite(admin, email, roleId).text("id")
        assertContains(mails(email, 1).single().data, "https://cx.andino.ec")

        admin.post("/api/v1/members/$id/invitation").ok()
        assertEquals(2, mails(email, 2).size)
        assertContains(actions(admin), "member.invitation_resent")

        val (agent, agentId) = join(admin, roleId)
        admin.post("/api/v1/members/$agentId/invitation").ok(409)
        agent.post("/api/v1/members/$id/invitation").ok(403)
    }
}
