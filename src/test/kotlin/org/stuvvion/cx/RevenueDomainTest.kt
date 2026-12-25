package org.stuvvion.cx

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.stuvvion.cx.backoffice.api.Milestone
import org.stuvvion.cx.backoffice.api.OperationFact
import org.stuvvion.cx.backoffice.api.OperationHistory
import org.stuvvion.cx.backoffice.api.SaleLink
import org.stuvvion.cx.revenue.domain.BillingRule
import org.stuvvion.cx.revenue.domain.ContractPlan
import org.stuvvion.cx.revenue.domain.ContractTerms
import org.stuvvion.cx.revenue.domain.ContractVersion
import org.stuvvion.cx.revenue.domain.LineKind
import org.stuvvion.cx.revenue.domain.NetCharge
import org.stuvvion.cx.revenue.domain.Obstacle
import org.stuvvion.cx.revenue.domain.PriceLevel
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.revenue.domain.RuleKind
import org.stuvvion.cx.revenue.domain.VersionStatus
import org.stuvvion.cx.revenue.domain.bonuses
import org.stuvvion.cx.revenue.domain.postings
import org.stuvvion.cx.revenue.domain.rate
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.csvLine

class RevenueDomainTest {
    private val day = LocalDate.of(2026, 3, 2)
    private val now = Instant.parse("2026-06-01T12:00:00Z")
    private fun d(text: String) = BigDecimal(text)
    private fun fixed(value: String, from: String = "0") = PriceLevel(d(from), fixed = d(value))
    private fun percent(value: String, from: String = "0") = PriceLevel(d(from), percent = d(value))
    private fun charge(key: String, milestone: Milestone, vararg levels: PriceLevel, reversedBy: Set<Milestone> = emptySet(), days: Int? = null, products: List<String> = emptyList()) =
        BillingRule(key, "Cobro $key", milestone = milestone, levels = levels.toList(), reversedBy = reversedBy, reversalDays = days, products = products)
    private val activation = charge("act", Milestone.ACTIVATED, fixed("20"), reversedBy = setOf(Milestone.RETURNED, Milestone.CANCELLED), days = 90)
    private fun version(number: Int, from: LocalDate, plan: ContractPlan) = ContractVersion(number, from, plan.checked(emptySet()), VersionStatus.PUBLISHED, UUID.randomUUID(), "a@b.ec", now)
    private fun terms(vararg versions: ContractVersion) = ContractTerms(UUID.randomUUID(), null, versions.toList())
    private fun terms(vararg rules: BillingRule) = terms(version(1, day.minusYears(1), ContractPlan(rules.toList())))
    private fun fact(milestone: Milestone, on: LocalDate = day) = OperationFact(milestone, null, on, now)
    private fun operation(vararg facts: OperationFact, amount: String? = "1000.00", product: String? = "Tarjeta Oro", sale: SaleLink = SaleLink.VALID) =
        OperationHistory(UUID.randomUUID(), null, "OP-1", product, amount?.let(::d), null, sale, facts.toList())
    /** Lo que queda en el libro después de evaluar cada situación, una tras otra. */
    private fun ledger(contracts: List<ContractTerms>, vararg moments: OperationHistory): List<RevenueLine> =
        moments.fold(emptyList()) { posted, op -> posted + postings(op.id, rate(op, contracts), posted, day, now, "sistema") }
    private fun List<RevenueLine>.balance() = sumOf { it.amount }

    @Test fun `an approved sale is not income until it reaches what the contract charges`() {
        val contract = terms(activation)
        assertEquals(Obstacle.WAITING, rate(operation(fact(Milestone.APPROVED)), listOf(contract)).obstacle)
        val done = rate(operation(fact(Milestone.APPROVED), fact(Milestone.ACTIVATED)), listOf(contract))
        assertNull(done.obstacle)
        assertEquals(d("20.00"), done.targets.single().amount)
    }

    @Test fun `it says why an operation is not charged`() {
        val activated = fact(Milestone.ACTIVATED)
        val contract = terms(version(1, day.minusDays(10), ContractPlan(listOf(charge("p", Milestone.ACTIVATED, percent("2"))), products = listOf("tarjeta  ORO"), endsOn = day.plusDays(10))))
        fun obstacle(op: OperationHistory) = rate(op, listOf(contract)).obstacle
        assertNull(obstacle(operation(activated)))
        assertEquals(Obstacle.NO_CONTRACT, obstacle(operation(activated, product = "Seguro")))
        assertEquals(Obstacle.NO_PRODUCT, obstacle(operation(activated, product = null)))
        assertEquals(Obstacle.NO_SALE, obstacle(operation(activated, sale = SaleLink.NONE)))
        assertEquals(Obstacle.NO_AMOUNT, obstacle(operation(activated, amount = null)))
        assertEquals(Obstacle.OUT_OF_TERM, obstacle(operation(fact(Milestone.ACTIVATED, day.minusDays(11)))))
        assertEquals(Obstacle.OUT_OF_TERM, obstacle(operation(fact(Milestone.ACTIVATED, day.plusDays(11)))))
        assertEquals(Obstacle.NO_CONTRACT, rate(operation(activated).copy(institutionId = UUID.randomUUID()), listOf(contract)).obstacle)
    }

    @Test fun `prices can be fixed, a percentage with limits, or by levels`() {
        val rule = BillingRule("v", "Variable", milestone = Milestone.ACTIVATED, levels = listOf(percent("1.5", "5000"), percent("2")), minimum = d("10"), maximum = d("100")).let { ContractPlan(listOf(it)).checked(emptySet()).rules.single() }
        assertEquals(listOf("10.00", "20.00", "75.00", "100.00"), listOf("100", "1000", "5000", "90000").map { rule.price(d(it)).toPlainString() })
        assertEquals("0.34", charge("r", Milestone.ACTIVATED, percent("1")).price(d("33.50")).toPlainString()) // se redondea al centavo, la mitad hacia arriba
    }

    @Test fun `repeating the evaluation posts nothing new`() {
        val op = operation(fact(Milestone.ACTIVATED))
        assertEquals(1, ledger(listOf(terms(activation)), op, op, op).size)
    }

    @Test fun `a return cancels the charge within its term, and activating again restores it`() {
        val contract = listOf(terms(activation))
        val start = operation(fact(Milestone.ACTIVATED))
        fun then(vararg more: OperationFact) = start.copy(facts = start.facts + more)
        val back = fact(Milestone.RETURNED, day.plusDays(90))
        val reversed = ledger(contract, start, then(back))
        assertEquals(listOf(LineKind.CHARGE, LineKind.REVERSAL), reversed.map { it.kind })
        assertEquals(0, reversed.balance().signum())
        assertEquals(back.on, reversed.last().on)
        assertEquals(1, ledger(contract, start, then(fact(Milestone.RETURNED, day.plusDays(91)))).size)
        assertEquals(d("20.00"), ledger(contract, start, then(back), then(back, fact(Milestone.ACTIVATED, day.plusDays(95)))).balance())
        assertEquals(0, ledger(contract, then(back)).size) // cuando CX lo supo, ya se había devuelto
    }

    @Test fun `a changed amount is corrected by the difference, and credits are respected`() {
        val contract = terms(charge("p", Milestone.APPROVED, percent("10"), reversedBy = setOf(Milestone.CANCELLED)))
        val op = operation(fact(Milestone.APPROVED))
        val lines = ledger(listOf(contract), op, op.copy(amount = d("1200.00")))
        assertEquals(listOf("100.00", "20.00"), lines.map { it.amount.toPlainString() })
        val credit = lines.first().copy(id = UUID.randomUUID(), kind = LineKind.CREDIT, amount = d("-30.00"), parentId = lines.first().id)
        fun next(change: OperationHistory) = postings(op.id, rate(change, listOf(contract)), lines + credit, day, now, "sistema")
        assertEquals(emptyList(), next(op.copy(amount = d("1200.00"))))
        assertEquals(d("-90.00"), next(op.copy(amount = d("1200.00"), facts = op.facts + fact(Milestone.CANCELLED))).single().amount) // lo ya reconocido no se devuelve dos veces
    }

    @Test fun `cancelling the sale takes the charge back but keeps the penalty`() {
        val penalty = BillingRule("pen", "Rechazo", RuleKind.PENALTY, Milestone.CANCELLED, levels = listOf(fixed("5")))
        val contract = listOf(terms(activation, penalty))
        val sold = operation(fact(Milestone.ACTIVATED))
        val lines = ledger(contract, sold, sold.copy(facts = sold.facts + fact(Milestone.CANCELLED), sale = SaleLink.CANCELLED))
        assertEquals(mapOf(LineKind.CHARGE to "20.00", LineKind.REVERSAL to "-20.00", LineKind.PENALTY to "-5.00"), lines.associate { it.kind to it.amount.toPlainString() })
        assertEquals(emptyList(), rate(operation(fact(Milestone.CANCELLED), sale = SaleLink.NONE), contract).targets)
    }

    @Test fun `each fact follows the terms of its day, and a concept is charged once across versions`() {
        val old = ContractPlan(listOf(charge("x", Milestone.APPROVED, fixed("10"))))
        val new = ContractPlan(listOf(charge("x", Milestone.ACTIVATED, fixed("30"))))
        val contract = listOf(terms(version(1, day.minusDays(30), old), version(2, day, new)))
        fun amounts(vararg facts: OperationFact) = rate(operation(*facts), contract).targets.map { it.version to it.amount.toPlainString() }
        assertEquals(listOf(1 to "10.00"), amounts(fact(Milestone.APPROVED, day.minusDays(1)), fact(Milestone.ACTIVATED)))
        assertEquals(listOf(2 to "30.00"), amounts(fact(Milestone.APPROVED), fact(Milestone.ACTIVATED)))
    }

    @Test fun `terms published for past dates are posted as a difference`() {
        val id = UUID.randomUUID()
        val first = version(1, day.minusDays(30), ContractPlan(listOf(activation)))
        val second = version(2, day.minusDays(5), ContractPlan(listOf(activation.copy(levels = listOf(fixed("25"))))))
        val op = operation(fact(Milestone.ACTIVATED))
        val before = ledger(listOf(ContractTerms(id, null, listOf(first))), op)
        val change = postings(op.id, rate(op, listOf(ContractTerms(id, null, listOf(first, second)))), before, day, now, "sistema").single()
        assertEquals(LineKind.CORRECTION to "5.00", change.kind to change.amount.toPlainString())
        // Si las nuevas condiciones ya no cubren el producto, se deshace.
        val none = version(2, day.minusDays(5), ContractPlan(listOf(activation), products = listOf("Seguro")))
        assertEquals("-20.00", postings(op.id, rate(op, listOf(ContractTerms(id, null, listOf(first, none)))), before, day, now, "sistema").single().amount.toPlainString())
    }

    @Test fun `two contracts cannot charge the same product on the same days`() {
        fun contract(from: LocalDate, to: LocalDate?, vararg products: String) = terms(version(1, from, ContractPlan(listOf(activation), products.toList(), to)))
        val gold = contract(day, day.plusDays(30), "Oro")
        assertTrue(gold.overlaps(contract(day.plusDays(30), null)))
        assertTrue(gold.overlaps(contract(day, null, "ORO", "Negra")))
        assertFalse(gold.overlaps(contract(day.plusDays(31), null)))
        assertFalse(gold.overlaps(contract(day, null, "Negra")))
        // Un contrato que terminó con otra versión deja libres los días siguientes.
        val ended = terms(version(1, day, ContractPlan(listOf(activation))), version(2, day.plusDays(10), ContractPlan(listOf(activation), endsOn = day.plusDays(20))))
        assertFalse(ended.overlaps(contract(day.plusDays(21), null)))
        assertTrue(ended.overlaps(contract(day.plusDays(20), null)))
    }

    @Test fun `volume bonuses count operations that still have something to charge`() {
        val bonus = BillingRule("b", "Meta", RuleKind.BONUS, levels = listOf(fixed("50", "2"), percent("10", "3")), counts = setOf("act"))
        val plan = ContractPlan(listOf(activation, charge("apr", Milestone.APPROVED, fixed("1")), bonus)).checked(emptySet())
        fun net(amount: String, key: String = "act") = NetCharge(UUID.randomUUID(), key, d(amount))
        assertEquals(emptyList(), bonuses(plan, listOf(net("20"), net("0"), net("1", "apr"))))
        assertEquals(d("50.00"), bonuses(plan, listOf(net("20"), net("20"))).single().amount)
        assertEquals(3 to d("6.00"), bonuses(plan, listOf(net("20"), net("20"), net("20"), net("1", "apr"))).single().let { it.operations to it.amount })
    }

    @Test fun `a contract that makes no sense is refused`() {
        fun refused(vararg rules: BillingRule) = assertFailsWith<InvalidInputException> { ContractPlan(rules.toList()).checked(emptySet()) }
        refused()
        refused(activation, activation)
        refused(activation.copy(milestone = null))
        refused(activation.copy(milestone = null, statusId = UUID.randomUUID())) // ese estado no existe
        refused(activation.copy(reversedBy = setOf(Milestone.ACTIVATED)))
        refused(activation.copy(levels = listOf(fixed("5", "100"))))
        refused(activation.copy(levels = listOf(percent("101"))))
        refused(activation.copy(levels = listOf(fixed("1.005"))))
        refused(BillingRule("b", "Solo meta", RuleKind.BONUS, levels = listOf(fixed("1"))))
        refused(activation, BillingRule("b", "Meta", RuleKind.BONUS, levels = listOf(fixed("1")), counts = setOf("otro")))
    }

    @Test fun `a negative amount stays a number in a spreadsheet`() {
        assertEquals("\"-20.00\";\"'-x\"\r\n", csvLine(listOf(d("-20.00"), "-x")))
    }
}
