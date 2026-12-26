package org.stuvvion.cx

import java.net.URI
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.springframework.http.HttpMethod
import org.stuvvion.cx.contactcenter.domain.path
import org.stuvvion.cx.shared.domain.fingerprint
import org.stuvvion.cx.support.FakeCompanyProvider
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.SecureIT

/** Verificación en dos pasos, reglas de acceso e inicio de sesión con el proveedor de cada empresa. */
@Tag("integration")
class AccessSecurityIT : SecureIT() {
    // ---- verificación en dos pasos ----
    @Test fun `an enrolled person proves the second step once per session`() {
        val admin = workspace()
        assertEquals("NONE", admin.get("/api/v1/me").ok().text("secondStep"))
        val (secret, recovery) = admin.activateSecondStep()
        assertEquals(10, recovery.size)
        admin.get("/api/v1/members").ok()

        val phone = admin.copy(session = UUID.randomUUID())
        assertEquals("VERIFY", phone.get("/api/v1/me").ok().text("secondStep"))
        phone.get("/api/v1/members").let { assertEquals(403, it.status); assertEquals("mfa_required", code(it)) }
        assertEquals(400, phone.post("/api/v1/security/second-step/verification", mapOf("code" to totp(secret))).status, "un código usado no sirve dos veces")
        phone.post("/api/v1/security/second-step/verification", mapOf("code" to totp(secret, 1))).ok()
        phone.get("/api/v1/members").ok()

        val tablet = admin.copy(session = UUID.randomUUID())
        assertEquals(9, tablet.post("/api/v1/security/second-step/verification", mapOf("code" to recovery[0].lowercase())).ok()["recoveryCodes"].intValue())
        assertEquals(400, tablet.post("/api/v1/security/second-step/removal", mapOf("code" to recovery[0])).status)
        assertEquals("NONE", tablet.post("/api/v1/security/second-step/removal", mapOf("code" to recovery[1])).ok().text("need"))
        admin.copy(session = UUID.randomUUID()).get("/api/v1/members").ok()
        assertTrue(actions(admin).containsAll(listOf("second_step.activated", "second_step.recovery_used", "second_step.removed")))
        assertFalse("access.denied" in actions(admin), "pedir el segundo paso no es un intento prohibido")
    }

    @Test fun `guessing locks the second step even with the right code`() {
        val admin = workspace()
        val (secret, recovery) = admin.activateSecondStep()
        val thief = admin.copy(session = UUID.randomUUID())
        assertEquals("mfa_required", code(thief.post("/api/v1/security/second-step/enrollment")), "con el token robado no se cambia de teléfono")
        repeat(4) { assertEquals(400, thief.post("/api/v1/security/second-step/verification", mapOf("code" to "00000$it-0")).status) }
        assertEquals(429, thief.post("/api/v1/security/second-step/verification", mapOf("code" to "x")).status)
        assertEquals(429, thief.post("/api/v1/security/second-step/verification", mapOf("code" to totp(secret, 1))).status)
        assertEquals(429, thief.post("/api/v1/security/second-step/verification", mapOf("code" to recovery[0])).status)
        admin.get("/api/v1/members").ok()
        assertTrue("second_step.locked" in actions(admin))
    }

    @Test fun `the space decides who must have it and nobody locks themselves out`() {
        val admin = workspace()
        val (agent, agentId) = join(admin, role(admin, "Agente", "customers.read"))
        val (lead, leadId) = join(admin, role(admin, "Jefe", "members.read", "members.manage", "customers.read"))
        assertEquals(409, admin.set("security.secondStep", "privileged").status)
        admin.activateSecondStep()
        admin.set("security.secondStep", "privileged").ok()
        agent.get("/api/v1/customers").ok()
        assertEquals("mfa_enrollment_required", code(lead.get("/api/v1/customers")))
        assertEquals("ENROLL", lead.get("/api/v1/me").ok().text("secondStep"))
        lead.activateSecondStep()
        lead.get("/api/v1/customers").ok()

        assertEquals(403, lead.post("/api/v1/members/${admin.get("/api/v1/me").ok().text("memberId")}/second-step-reset").status)
        admin.post("/api/v1/members/$leadId/second-step-reset").ok(204)
        assertEquals("mfa_enrollment_required", code(lead.get("/api/v1/customers")))
        assertEquals(409, admin.post("/api/v1/members/$agentId/second-step-reset").status)
        admin.set("security.secondStep", "all").ok()
        assertEquals("mfa_enrollment_required", code(agent.get("/api/v1/customers")))
    }

    // ---- reglas ----
    @Test fun `a rule limits a permission by network without granting anything`() {
        val admin = workspace()
        val agentRole = role(admin, "Agente", "customers.read", "growth.read")
        val (agent, _) = join(admin, agentRole)
        val plan = mapOf("permissions" to listOf("customers.read"), "roles" to listOf(agentRole), "networks" to listOf("203.0.113.0/24"))
        val rule = admin.post("/api/v1/security/access-rules", mapOf("name" to "Solo oficina", "plan" to plan)).ok(201)
        agent.get("/api/v1/customers").let { assertEquals(403, it.status); assertTrue("redes autorizadas" in it.body.text("message")) }
        assertFalse("customers.read" in agent.get("/api/v1/me").ok().texts("permissions"))
        assertEquals(200, from("203.0.113.9", agent, "/api/v1/customers"))
        assertEquals(403, from("203.0.114.9", agent, "/api/v1/customers"))
        agent.get("/api/v1/campaigns").ok()
        admin.get("/api/v1/customers").ok()

        assertEquals(409, admin.put("/api/v1/security/access-rules/${rule.text("id")}", mapOf("name" to "Solo oficina", "plan" to plan, "active" to false, "version" to 9)).status)
        admin.put("/api/v1/security/access-rules/${rule.text("id")}", mapOf("name" to "Solo oficina", "plan" to plan, "active" to false, "version" to 1)).ok()
        agent.get("/api/v1/customers").ok()
        assertEquals(listOf(2, 1), admin.get("/api/v1/security/access-rules/${rule.text("id")}/versions").ok().toList().map { it["version"].intValue() })
        assertEquals(403, agent.get("/api/v1/security/access-rules").status)
    }

    @Test fun `a rule can ask for a recent second step and cannot lock out its author`() {
        val owner = workspace()
        val (admin, _) = join(owner, adminRole(owner), "admin")
        val risky = mapOf("permissions" to listOf("security.manage"), "networks" to listOf("203.0.113.0/24"))
        assertEquals(409, admin.post("/api/v1/security/access-rules", mapOf("name" to "Error", "plan" to risky)).status)
        // La propietaria de la organización conserva siempre la salida.
        val bad = owner.post("/api/v1/security/access-rules", mapOf("name" to "Error", "plan" to risky)).ok(201)
        assertEquals(403, admin.post("/api/v1/security/access-rules", mapOf("name" to "Otra", "plan" to risky)).status)
        owner.put("/api/v1/security/access-rules/${bad.text("id")}", mapOf("name" to "Error", "plan" to risky, "active" to false, "version" to 1)).ok()

        owner.post("/api/v1/security/access-rules", mapOf("name" to "Auditoría", "plan" to mapOf("permissions" to listOf("audit.read"), "secondStepMinutes" to 5))).ok(201)
        assertEquals("mfa_enrollment_required", code(admin.get("/api/v1/audit-events")))
        admin.get("/api/v1/members").ok()
        admin.activateSecondStep()
        admin.get("/api/v1/audit-events").ok()
    }

    // ---- proveedor de la empresa ----
    @Test fun `people enter with their company and only if they were invited`() {
        val admin = workspace()
        val space = configure(admin)
        val email = "ana-${UUID.randomUUID().toString().take(6)}@empresa.ec"
        assertTrue(signIn(space, email).second!!.contains("error=not_invited"))
        val role = role(admin, "Agente", "customers.read")
        invite(admin, email, role)
        assertTrue(signIn(space, email, verified = false).second!!.contains("error=not_company_email"))
        assertTrue(signIn(space, "ana@otra.ec").second!!.contains("error=not_company_email"))
        assertTrue(signIn(space, email, nonce = "otro").second!!.contains("error=provider"))
        assertTrue(signIn(space, email, audience = "otro-cliente").second!!.contains("error=provider"))
        assertTrue(signIn(space, email, forged = true).second!!.contains("error=provider"))

        val subject = UUID.randomUUID().toString()
        val session = signIn(space, email, subject = subject).first!!
        val me = call(null, HttpMethod.GET, "/api/v1/me", token = session.text("accessToken")).ok()
        assertEquals("ACTIVE", me.text("state")); assertEquals(email, me.text("email"))
        call(null, HttpMethod.GET, "/api/v1/customers", token = session.text("accessToken")).ok()
        assertEquals(403, call(null, HttpMethod.GET, "/api/v1/members", token = session.text("accessToken")).status)
        assertTrue(signIn(space, email).second!!.contains("error=not_invited"), "el mismo correo en otra cuenta puede ser otra persona")
        // Aunque su correo cambie, sigue siendo ella.
        assertEquals(me.text("memberId"), call(null, HttpMethod.GET, "/api/v1/me", token = signIn(space, "nuevo@empresa.ec", subject = subject).first!!.text("accessToken")).ok().text("memberId"))

        // La primera vez que entra con su cuenta STUVVION conserva su lugar.
        val account = Person(admin.organization, email)
        assertEquals("INVITED", account.get("/api/v1/me").ok().text("state"))
        assertEquals(me.text("memberId"), account.post("/api/v1/members/activation").ok().text("id"))
        account.get("/api/v1/customers").ok()
        assertEquals("session_ended", code(call(null, HttpMethod.GET, "/api/v1/customers", token = session.text("accessToken"))))
        val renewed = call(null, HttpMethod.POST, "/public/sso/refresh", mapOf("refreshToken" to session.text("refreshToken"))).ok()
        call(null, HttpMethod.GET, "/api/v1/customers", token = renewed.text("accessToken")).ok()
    }

    @Test fun `a stolen code or refresh token is useless`() {
        val admin = workspace()
        val space = configure(admin)
        val email = "luis-${UUID.randomUUID().toString().take(6)}@empresa.ec"
        val id = invite(admin, email, role(admin, "Agente", "customers.read")).text("id")
        val verifier = "v".repeat(50)
        val returned = browser(space, email, verifier)
        val code = FakeCompanyProvider.query(URI(returned).rawQuery)["code"]!!
        assertEquals(401, call(null, HttpMethod.POST, "/public/sso/token", mapOf("code" to code, "verifier" to "otro")).status)
        assertEquals(401, call(null, HttpMethod.POST, "/public/sso/token", mapOf("code" to code, "verifier" to verifier)).status, "un intento fallido lo gasta")

        val first = signIn(space, email, subject = "luis").first!!
        val second = call(null, HttpMethod.POST, "/public/sso/refresh", mapOf("refreshToken" to first.text("refreshToken"))).ok()
        assertNotEquals(first.text("refreshToken"), second.text("refreshToken"))
        assertEquals(401, call(null, HttpMethod.POST, "/public/sso/refresh", mapOf("refreshToken" to first.text("refreshToken"))).status)
        assertEquals(401, call(null, HttpMethod.POST, "/public/sso/refresh", mapOf("refreshToken" to second.text("refreshToken"))).status, "reutilizar una clave cierra la sesión")
        assertEquals(401, call(null, HttpMethod.GET, "/api/v1/me", token = second.text("accessToken")).status)

        val third = signIn(space, email, subject = "luis").first!!
        admin.post("/api/v1/members/$id/suspension", mapOf("version" to member(admin, id)["version"].longValue())).ok()
        assertEquals("SUSPENDED", call(null, HttpMethod.GET, "/api/v1/me", token = third.text("accessToken")).ok().text("state"))
        assertEquals(401, call(null, HttpMethod.POST, "/public/sso/refresh", mapOf("refreshToken" to third.text("refreshToken"))).status)
        assertEquals(401, call(null, HttpMethod.GET, "/api/v1/me", token = third.text("accessToken").dropLast(3) + "abc").status)
        http.get().uri("/public/sso/callback?state=x&code=y").exchange().expectStatus().isBadRequest
        assertEquals(400, call(null, HttpMethod.POST, "/public/sso/start", mapOf("space" to space, "returnTo" to "https://malo.com/", "challenge" to fingerprint("x"))).status)
    }

    @Test fun `the company can demand its own sign in and its second step`() {
        val owner = workspace()
        val (admin, _) = join(owner, adminRole(owner), "admin")
        val email = "eva-${UUID.randomUUID().toString().take(6)}@empresa.ec"
        invite(owner, email, role(owner, "Agente", "customers.read"))
        val eva = Person(owner.organization, email)
        eva.post("/api/v1/members/activation").ok()
        val (limited, _) = join(owner, role(owner, "Seguridad", "security.read", "security.manage"))
        assertEquals(403, limited.put("/api/v1/security/sso", body("ajena-1", 0)).status, "quien elige el proveedor decide quién entra como quién")
        val space = configure(owner, required = true, trust = true)
        assertEquals(409, workspace().put("/api/v1/security/sso", body(space, 0)).status, "el código es único")
        assertEquals(403, eva.get("/api/v1/customers").status)
        assertEquals(space, eva.get("/api/v1/me").ok().text("companyCode"))
        admin.get("/api/v1/customers").ok()

        owner.activateSecondStep()
        owner.set("security.secondStep", "all").ok()
        val weak = signIn(space, email, subject = "eva").first!!
        assertEquals("mfa_enrollment_required", code(call(null, HttpMethod.GET, "/api/v1/customers", token = weak.text("accessToken"))))
        val strong = signIn(space, email, subject = "eva", methods = listOf("pwd", "mfa")).first!!
        call(null, HttpMethod.GET, "/api/v1/customers", token = strong.text("accessToken")).ok()

        assertFalse("clave-del-cliente" in owner.get("/api/v1/security/sso").ok().toString())
        owner.put("/api/v1/security/sso", body(space, 1, active = false)).ok()
        assertEquals("session_ended", code(call(null, HttpMethod.GET, "/api/v1/customers", token = strong.text("accessToken"))))
        assertEquals(404, call(null, HttpMethod.POST, "/public/sso/start", mapOf("space" to space, "returnTo" to RETURN, "challenge" to fingerprint("x"))).status)
    }

    private fun from(address: String, who: Person, path: String) = http.get().uri(path).header("Authorization", "Bearer ${org.stuvvion.cx.support.FakeManagement.token(who)}").header("X-Real-IP", address)
        .exchange().expectBody(String::class.java).returnResult().status.value()

    private fun body(space: String, version: Int, required: Boolean = false, trust: Boolean = false, active: Boolean = true) = mapOf(
        "code" to space, "plan" to mapOf("issuer" to FakeCompanyProvider.url, "clientId" to FakeCompanyProvider.CLIENT, "domains" to listOf("empresa.ec"), "required" to required, "trustSecondStep" to trust),
        "secret" to FakeCompanyProvider.SECRET, "active" to active, "version" to version,
    )

    private fun configure(admin: Person, required: Boolean = false, trust: Boolean = false): String {
        val space = "empresa-${UUID.randomUUID().toString().take(8)}"
        assertEquals("https://api.cx.andino.ec/public/sso/callback", admin.put("/api/v1/security/sso", body(space, 0, required, trust)).ok().text("redirectUri"))
        return space
    }

    /** El recorrido del navegador. Devuelve la dirección de vuelta a la aplicación. */
    private fun browser(space: String, email: String, verifier: String, approve: (String) -> String = { FakeCompanyProvider.approve(it, email, "luis") }): String {
        val url = call(null, HttpMethod.POST, "/public/sso/start", mapOf("space" to space, "returnTo" to RETURN, "challenge" to fingerprint(verifier))).ok().text("url")
        return http.get().uri(URI(path(approve(url)))).exchange().expectStatus().isFound.expectBody().returnResult().responseHeaders.location.toString()
    }

    private fun signIn(
        space: String, email: String, subject: String = UUID.randomUUID().toString(), verified: Boolean? = true, methods: List<String> = emptyList(), nonce: String? = null, audience: String = FakeCompanyProvider.CLIENT, forged: Boolean = false,
    ): Pair<tools.jackson.databind.JsonNode?, String?> {
        val verifier = UUID.randomUUID().toString().repeat(2)
        val returned = browser(space, email, verifier) { FakeCompanyProvider.approve(it, email, subject, verified, methods, nonce, audience, forged) }
        val answer = FakeCompanyProvider.query(URI(returned).rawQuery)
        val code = answer["code"] ?: return null to returned
        return call(null, HttpMethod.POST, "/public/sso/token", mapOf("code" to code, "verifier" to verifier)).ok() to null
    }

    private companion object { const val RETURN = "org.stuvvion.cx://sso" }
}
