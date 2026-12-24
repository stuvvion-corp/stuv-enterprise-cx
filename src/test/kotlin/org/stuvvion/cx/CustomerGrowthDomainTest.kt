package org.stuvvion.cx

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.stuvvion.cx.customer.domain.Document
import org.stuvvion.cx.customer.domain.DocumentType
import org.stuvvion.cx.customer.domain.masked
import org.stuvvion.cx.growth.domain.CampaignStatus
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.LeadSource
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.growth.domain.money
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone

class CustomerGrowthDomainTest {
    @Test fun `documents are checked and keep their leading zeros`() {
        assertEquals("1710034065", Document.of(DocumentType.CEDULA, " 1710034065 ").number)
        assertEquals("0102030400", Document.of(DocumentType.CEDULA, "0102030400").number)
        for (bad in listOf("1710034064", "9910034065", "171003406", "17100340651", "17100E4065")) assertFailsWith<InvalidInputException>(bad) { Document.of(DocumentType.CEDULA, bad) }
        assertEquals("1710034065001", Document.of(DocumentType.RUC, "1710034065001").number)
        assertFailsWith<InvalidInputException> { Document.of(DocumentType.RUC, "1710034065000") }
        assertEquals("••••••4065", masked("1710034065"))
        assertEquals("•••", masked("123"))
    }

    @Test fun `phones and e-mails have a single form`() {
        assertEquals("+593991234567", normalizedPhone("099 123-4567"))
        assertEquals("+593991234567", normalizedPhone("00593991234567"))
        assertEquals("+59322345678", normalizedPhone("(02) 234 5678"))
        for (bad in listOf("991234567", "123", "+0123456789", "09912345678", "teléfono")) assertFailsWith<InvalidInputException>(bad) { normalizedPhone(bad) }
        assertEquals("ana@andino.ec", normalizedEmail(" Ana@Andino.EC "))
        assertFailsWith<InvalidInputException> { normalizedEmail("ana@andino") }
    }

    @Test fun `money has two decimals and is never negative`() {
        assertEquals("10.50", money(BigDecimal("10.5"), "Monto").toPlainString())
        assertEquals("100.00", money(BigDecimal("1E+2"), "Monto").toPlainString())
        for (bad in listOf("-1", "1.005", "1000000000000")) assertFailsWith<InvalidInputException>(bad) { money(BigDecimal(bad), "Monto") }
    }

    @Test fun `closed states do not come back`() {
        assertTrue(LeadStatus.NEW.canBecome(LeadStatus.QUALIFIED))
        assertTrue(LeadStatus.DISCARDED.canBecome(LeadStatus.NEW))
        assertTrue(LeadStatus.entries.none { it.canBecome(LeadStatus.CONVERTED) || LeadStatus.CONVERTED.canBecome(it) })
        assertTrue(CampaignStatus.PAUSED.canBecome(CampaignStatus.ACTIVE))
        assertFalse(CampaignStatus.FINISHED.canBecome(CampaignStatus.ACTIVE))
    }

    @Test fun `the score adds the configured points up to 100`() {
        val lead = Lead(
            UUID.randomUUID(), null, "Ana", "a@b.ec", "+593991234567", null, null, LeadSource.REFERRAL, null, emptySet(), LeadStatus.QUALIFIED, null, 0, emptyList(), null, null, Instant.EPOCH, 1,
        )
        val scored = lead.scored(mapOf("correo" to 15, "telefono" to 0, "empresa" to 50, "referido" to 20))
        assertEquals(35, scored.score)
        assertEquals(listOf("correo=15", "referido=20"), scored.scoreFactors)
        assertEquals(100, lead.scored(mapOf("correo" to 90, "calificado" to 90)).score)
    }
}
