package org.stuvvion.cx

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import org.stuvvion.cx.backoffice.domain.BankSide
import org.stuvvion.cx.backoffice.domain.Commercial
import org.stuvvion.cx.backoffice.domain.MatchResult
import org.stuvvion.cx.backoffice.domain.OperationStatus
import org.stuvvion.cx.backoffice.domain.SoldSide
import org.stuvvion.cx.backoffice.domain.StatusPlan
import org.stuvvion.cx.backoffice.domain.Verdict
import org.stuvvion.cx.backoffice.domain.bankAmount
import org.stuvvion.cx.backoffice.domain.judge
import org.stuvvion.cx.backoffice.domain.reconcile
import org.stuvvion.cx.backoffice.domain.statusCode
import org.stuvvion.cx.shared.domain.InvalidInputException

class BackofficeDomainTest {
    private val monday = LocalDate.of(2026, 3, 2)
    private fun status(name: String, closes: Boolean = false, next: Set<UUID> = emptySet()) = OperationStatus(UUID.randomUUID(), StatusPlan(name, closes = closes, next = next), 1)

    @Test fun `a bank status is compared without accents or case, and nothing else is guessed`() {
        assertEquals("EN ANALISIS", statusCode("  En\u00a0 análisis "))
        assertNotEquals(statusCode("Entregada"), statusCode("Entregado"))
    }

    @Test fun `only what the rules allow changes the status`() {
        val delivered = status("Entregada")
        val approved = status("Aprobada", next = setOf(delivered.id))
        val rejected = status("Rechazada", closes = true)
        assertEquals(Verdict.ACCEPTED, judge(null, null, approved, monday))
        assertEquals(Verdict.ACCEPTED, judge(approved, monday, delivered, monday))
        assertEquals(Verdict.NOT_ALLOWED, judge(approved, monday, rejected, monday))
        assertEquals(Verdict.NOT_ALLOWED, judge(rejected, monday, approved, monday.plusDays(1)))
        assertEquals(Verdict.SAME, judge(rejected, monday, rejected, monday.plusDays(1)))
        assertEquals(Verdict.LATE, judge(approved, monday, delivered, monday.minusDays(1)))
    }

    @Test fun `a final status has no next ones and unknown ones are refused`() {
        val other = UUID.randomUUID()
        assertEquals(emptySet(), StatusPlan("Fin", closes = true, next = setOf(other)).checked(setOf(other)).next)
        assertFailsWith<InvalidInputException> { StatusPlan("Uno", next = setOf(other)).checked(emptySet()) }
        assertFailsWith<InvalidInputException> { StatusPlan(" ").checked(emptySet()) }
    }

    @Test fun `amounts have two decimals at most`() {
        assertEquals(BigDecimal("1200.50"), bankAmount(BigDecimal("1200.5")))
        for (bad in listOf("-1", "1.005", "1000000000000")) assertFailsWith<InvalidInputException>(bad) { bankAmount(BigDecimal(bad)) }
    }

    @Test fun `each sale is compared with its operation`() {
        fun sale(reference: String?, amount: String = "100.00", cancelled: Boolean = false) = SoldSide(UUID.randomUUID(), reference, BigDecimal(amount), cancelled)
        fun bank(reference: String, commercial: Commercial?, amount: String? = "100.00", sale: SoldSide? = null) = BankSide(UUID.randomUUID(), sale?.id, reference, amount?.let(::BigDecimal), commercial?.name, commercial)
        fun result(sale: SoldSide, vararg bank: BankSide) = reconcile(listOf(sale), bank.toList()).singleOrNull()?.result
        assertEquals(MatchResult.MATCHED, result(sale("A"), bank("A", Commercial.WON, "100.0")))
        assertEquals(MatchResult.MATCHED, result(sale("A"), bank("A", Commercial.WON, null)))
        assertEquals(MatchResult.PENDING, result(sale("A"), bank("A", Commercial.PENDING)))
        assertEquals(MatchResult.PENDING, result(sale("A"), bank("A", null)))
        assertEquals(MatchResult.AMOUNT_DIFFERS, result(sale("A"), bank("A", Commercial.PENDING, "90.00")))
        assertEquals(MatchResult.STATUS_DIFFERS, result(sale("A"), bank("A", Commercial.LOST, "90.00")))
        assertEquals(MatchResult.STATUS_DIFFERS, result(sale("A", cancelled = true), bank("A", Commercial.WON)))
        assertEquals(MatchResult.MATCHED, result(sale("A", cancelled = true), bank("A", Commercial.LOST)))
        assertEquals(MatchResult.NOT_REPORTED, result(sale("A")))
        assertEquals(MatchResult.NOT_REPORTED, result(sale(null)))
        assertNull(result(sale("A", cancelled = true)))
        // Unida a mano: manda la unión, no el número.
        val linked = sale(null)
        assertEquals(listOf(MatchResult.MATCHED, MatchResult.NOT_SOLD), reconcile(listOf(linked), listOf(bank("X", Commercial.WON, sale = linked), bank("Y", Commercial.WON))).map { it.result })
    }
}
