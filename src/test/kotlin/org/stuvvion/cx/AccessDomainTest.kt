package org.stuvvion.cx

import java.time.Instant
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.identity.application.SsoSettings
import org.stuvvion.cx.identity.domain.AccessRule
import org.stuvvion.cx.identity.domain.AccessRulePlan
import org.stuvvion.cx.identity.domain.CompanyIdentity
import org.stuvvion.cx.identity.domain.Network
import org.stuvvion.cx.identity.domain.SecondStep
import org.stuvvion.cx.identity.domain.SsoPlan
import org.stuvvion.cx.identity.domain.Totp
import org.stuvvion.cx.shared.domain.InvalidInputException

class AccessDomainTest {
    @Test fun `codes match the published RFC 6238 vectors`() {
        // La clave del RFC, «12345678901234567890», en Base32. El RFC da 8 cifras; las 6 últimas son las que usan las aplicaciones.
        val secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        for ((second, code) in listOf(59L to "287082", 1111111109L to "081804", 1234567890L to "005924", 20000000000L to "353130")) assertEquals(code, Totp.code(secret, second / 30))
    }

    @Test fun `a code tolerates one period of clock drift and never works twice`() {
        val secret = Totp.newSecret()
        val now = Instant.ofEpochSecond(1_800_000_000)
        val period = Totp.period(now)
        assertEquals(period - 1, Totp.accept(secret, Totp.code(secret, period - 1), now, 0))
        assertEquals(period, Totp.accept(secret, Totp.code(secret, period), now, period - 1))
        assertNull(Totp.accept(secret, Totp.code(secret, period), now, period))
        assertNull(Totp.accept(secret, Totp.code(secret, period - 3), now, 0))
        assertEquals(10, Totp.recoveryCodes().toSet().size)
    }

    @Test fun `five wrong codes lock the second step for a while`() {
        val now = Instant.now()
        val four = (1..4).fold(SecondStep(UUID.randomUUID(), ByteArray(1))) { step, _ -> step.failed(now) }
        assertFalse(four.locked(now))
        assertTrue(four.failed(now).locked(now))
        assertFalse(four.failed(now).locked(now + SecondStep.LOCK))
        assertEquals(0, four.passed(9).failures)
    }

    @Test fun `networks compare addresses, never names`() {
        val office = Network.parse("203.0.113.0/24")
        assertTrue(office.contains("203.0.113.77"))
        assertFalse(office.contains("203.0.114.1"))
        assertFalse(office.contains(null))
        assertFalse(office.contains("localhost"))
        assertTrue(Network.parse("2001:db8::/32").contains("2001:db8:1::5"))
        assertFalse(Network.parse("2001:db8::/32").contains("203.0.113.1"))
        for (bad in listOf("oficina", "203.0.113.0/0", "203.0.113.0/33", "203.0.113.0/24/1", "1.2.3", "")) assertFailsWith<InvalidInputException>(bad) { Network.parse(bad) }
    }

    @Test fun `a night shift belongs to the day it started`() {
        val rule = rule(AccessRulePlan(setOf("customers.read"), days = setOf(5), from = "22:00", to = "06:00"))
        fun at(text: String) = rule.obstacle(null, false, ZonedDateTime.parse("$text-05:00[America/Guayaquil]"))
        assertNull(at("2026-12-25T23:00:00")) // viernes
        assertNull(at("2026-12-26T05:59:00")) // madrugada del sábado
        assertNotNull(at("2026-12-26T06:00:00"))
        assertNotNull(at("2026-12-25T05:00:00")) // madrugada del viernes: turno del jueves
        assertNotNull(at("2026-12-26T23:00:00"))
    }

    @Test fun `a rule needs known permissions and at least one condition`() {
        for (bad in listOf(
            AccessRulePlan(setOf("customers.read")), AccessRulePlan(emptySet(), companyOnly = true), AccessRulePlan(setOf("no.existe"), companyOnly = true), AccessRulePlan(setOf("customers.read"), from = "08:00"),
            AccessRulePlan(setOf("customers.read"), from = "08:00", to = "08:00"), AccessRulePlan(setOf("customers.read"), days = setOf(8)), AccessRulePlan(setOf("customers.read"), secondStepMinutes = 0),
        )) assertFailsWith<InvalidInputException>(bad.toString()) { rule(bad).checked() }
        assertEquals(listOf("203.0.113.7/32"), rule(AccessRulePlan(setOf("customers.read"), networks = listOf(" 203.0.113.7 "))).checked().plan.networks)
    }

    @Test fun `a provider only speaks for its own email domains`() {
        val plan = SsoPlan("https://id.andino.ec", "cx", setOf("andino.ec"))
        fun identity(email: String?, verified: Boolean? = true, issuer: String = "https://id.andino.ec", hosted: String? = null) = CompanyIdentity(issuer, "1", email, verified, null, hosted, emptySet()).belongsTo(plan)
        assertTrue(identity("ana@andino.ec"))
        assertTrue(identity("ana@andino.ec", verified = null))
        assertFalse(identity("ana@andino.ec", verified = false))
        assertFalse(identity("ana@otra.ec"))
        assertFalse(identity("ana@andino.ec.malo.com"))
        assertFalse(identity(null))
        // Con Google cualquiera puede registrar una cuenta con un correo de la empresa.
        assertFalse(identity("ana@andino.ec", issuer = "https://accounts.google.com"))
        assertTrue(identity("ana@andino.ec", issuer = "https://accounts.google.com", hosted = "andino.ec"))
        for (bad in listOf("http://id.andino.ec", "https://u:p@id.andino.ec", "https://id.andino.ec?a=1", "id.andino.ec")) assertFailsWith<InvalidInputException>(bad) { plan.copy(issuer = bad).checked(false) }
    }

    @Test fun `people only return to addresses of ours`() {
        val settings = SsoSettings("https://api.cx.ec/", setOf("https://cx.ec"), false)
        assertEquals("https://api.cx.ec/public/sso/callback", settings.redirectUri)
        for (good in listOf("https://cx.ec/entrar", "org.stuvvion.cx://sso", "http://127.0.0.1:53123/vuelta")) assertTrue(settings.accepts(good), good)
        for (bad in listOf("https://cx.ec.malo.com/", "https://cx.ec@malo.com/", "http://cx.ec/", "http://localhost:53123/", "http://127.0.0.1:80/", "org.stuvvion.cx://otro", "javascript:alert(1)", "https://cx.ec/?code=1", "//cx.ec/")) assertFalse(settings.accepts(bad), bad)
    }

    private fun rule(plan: AccessRulePlan) = AccessRule(UUID.randomUUID(), "Regla", plan, true, 1)
}
