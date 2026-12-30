package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.Random
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The money of line and document discounts (PRD DC1 to DC5) over many amounts, rates, discounts and conversion rates. */
class DiscountTest {
    private val rates = listOf("0", "10", "12", "15", "21").map(::BigDecimal)
    private val conversionRates = listOf("1", "24.335", "25", "0.043217", "3.999999").map(::BigDecimal)
    private val zero = BigDecimal("0.00")

    private fun cents(value: Int) = BigDecimal.valueOf(value.toLong(), 2)

    private fun percent(random: Random): BigDecimal =
        when (random.nextInt(6)) {
            0 -> BigDecimal.ZERO
            1 -> BigDecimal("100")
            2 -> BigDecimal("50")
            3 -> BigDecimal("33.33")
            else -> cents(random.nextInt(10001))
        }

    private fun newLine() = InvoiceLine(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH)

    private fun row(r: VatSummaryRow) =
        InvoiceVatRow(UUID.randomUUID(), UUID.randomUUID()).also {
            it.ratePercent = r.ratePercent
            it.base = r.base
            it.vat = r.vat
            it.total = r.total
            it.baseAccounting = r.baseAccounting
            it.vatAccounting = r.vatAccounting
            it.totalAccounting = r.totalAccounting
            it.discount = r.discount
        }

    // A confirmed invoice with random lines; some with a line discount, some with a typed total.
    private fun issued(
        random: Random,
        document: BigDecimal,
        negative: Boolean,
    ): Invoice {
        val invoice = Invoice(UUID.randomUUID(), Instant.EPOCH)
        invoice.status = InvoiceStatuses.CONFIRMED
        invoice.conversionRate = conversionRates[random.nextInt(conversionRates.size)]
        invoice.discountPercent = document
        repeat(1 + random.nextInt(5)) { i ->
            val quantity = BigDecimal.valueOf(1L + random.nextInt(199_999), 4)
            val price = cents(1 + random.nextInt(499_999))
            val discount = if (random.nextBoolean()) BigDecimal.ZERO else percent(random)
            val typed = random.nextInt(6) == 0
            val sign = if (negative && i > 0 && random.nextInt(4) == 0) BigDecimal.ONE.negate() else BigDecimal.ONE
            val line = InvoiceLine(UUID.randomUUID(), invoice.id, Instant.EPOCH)
            line.position = i + 1
            line.narration = "Line ${i + 1}"
            line.quantity = quantity * sign
            line.unitPrice = price.takeUnless { typed }
            line.discountPercent = if (typed) BigDecimal.ZERO else discount
            line.taxRatePercent = rates[random.nextInt(rates.size)]
            line.taxRateId = UUID.randomUUID()
            line.lineTotal = if (typed) sign * price else InvoiceCalculator.lineTotal(quantity * sign, price, discount)
            invoice.lines += line
        }
        val totals = invoice.calculate()
        invoice.vatRows += totals.rows.map(::row)
        invoice.totalLines = totals.totalLines
        invoice.grandTotal = totals.grandTotal
        return invoice
    }

    private fun note(
        calculation: CreditCalculation,
        lines: List<InvoiceLine>,
    ): Invoice {
        val note = Invoice(UUID.randomUUID(), Instant.EPOCH)
        note.documentType = DocumentTypes.CREDIT_NOTE
        lines.forEachIndexed { i, line ->
            line.lineTotal = calculation.lineTotals[i]
            note.lines += line
        }
        note.vatRows += calculation.totals.rows.map(::row)
        return note
    }

    private fun assertNothingLeft(
        invoice: Invoice,
        notes: List<Invoice>,
        seed: Int,
    ) {
        val rows = (invoice.vatRows + notes.flatMap { it.vatRows }).groupBy { it.ratePercent.stripTrailingZeros() }
        for ((rate, of) in rows) {
            val left =
                listOf<(InvoiceVatRow) -> BigDecimal>(
                    { it.base },
                    { it.vat },
                    { it.total },
                    { it.baseAccounting },
                    { it.vatAccounting },
                    { it.totalAccounting },
                ).map { amount -> of.sumOf(amount) }
            assertTrue(left.all { it.signum() == 0 }, "seed $seed, rate $rate: $left is left")
        }
    }

    private fun positive(invoice: Invoice) = checkNotNull(invoice.grandTotal).signum() > 0

    @Test
    @Trait("requirement", "DC1")
    fun `a line discount is rounded once`() {
        val random = Random(1)
        repeat(50_000) {
            val quantity = BigDecimal.valueOf(random.nextInt(200_001) - 100_000L, 4)
            val price = cents(random.nextInt(10_000_000))
            val percent = percent(random)
            val total = InvoiceCalculator.lineTotal(quantity, price, percent)
            val exact = quantity * price * (BigDecimal.ONE - percent.movePointLeft(2))
            assertEquals(exact.setScale(2, RoundingMode.HALF_UP), total)
            assertEquals((quantity * price).setScale(2, RoundingMode.HALF_UP), InvoiceCalculator.lineTotal(quantity, price))
            if (percent.compareTo(BigDecimal("100")) == 0) assertEquals(zero, total)
        }
    }

    @Test
    @Trait("requirement", "DC2,DC3")
    fun `per rate the base is the sum less the rounded discount and the totals are the sums of the rows`() {
        fun round(value: BigDecimal) = value.setScale(2, RoundingMode.HALF_UP)
        for (seed in 0 until 5000) {
            val random = Random(seed.toLong())
            val invoice = issued(random, percent(random), true)
            val totals = invoice.calculate()
            for (row in totals.rows) {
                val sum = invoice.lines.filter { it.taxRatePercent.compareTo(row.ratePercent) == 0 }.sumOf { it.lineTotal }
                assertEquals(round((sum * invoice.discountPercent).movePointLeft(2)), row.discount, "seed $seed")
                assertEquals(0, sum.compareTo(row.base + row.discount))
                assertEquals(round((row.base * row.ratePercent).movePointLeft(2)), row.vat)
                assertEquals(row.base + row.vat, row.total)
                assertEquals(round(row.base * invoice.conversionRate), row.baseAccounting)
                assertEquals(row.baseAccounting + row.vatAccounting, row.totalAccounting)
                assertTrue(sum.signum() < 0 || row.base.signum() >= 0, "a discount took a rate below zero, seed $seed")
            }
            assertEquals(0, totals.rows.sumOf { it.base }.compareTo(totals.totalLines))
            assertEquals(0, totals.rows.sumOf { it.total }.compareTo(totals.grandTotal))
            assertEquals(0, totals.rows.sumOf { it.totalAccounting }.compareTo(totals.grandTotalAccounting))
        }
    }

    @Test
    @Trait("requirement", "DC5,CN6")
    fun `a full credit of a discounted invoice nets to exactly zero`() {
        for (seed in 0 until 5000) {
            val random = Random(seed.toLong())
            val invoice = issued(random, percent(random), false)
            if (!positive(invoice)) continue

            val lines = CreditNoteCalculator.everything(invoice, emptyList(), ::newLine)
            val calculation = CreditNoteCalculator.calculate(invoice, emptyList(), lines)
            assertEquals(CreditProblem.None, calculation.problem, "seed $seed")
            assertEquals(checkNotNull(invoice.grandTotal).negate(), calculation.totals.grandTotal)
            for (row in calculation.totals.rows) {
                val original = invoice.vatRows.single { it.ratePercent.compareTo(row.ratePercent) == 0 }
                assertEquals(0, original.discount.negate().compareTo(row.discount), "seed $seed")
            }
            assertNothingLeft(invoice, listOf(note(calculation, lines)), seed)
        }
    }

    private fun creditInParts(
        invoice: Invoice,
        line: InvoiceLine,
        confirmed: MutableList<Invoice>,
        random: Random,
        seed: Int,
    ) {
        for (part in 0 until 3) {
            val left = CreditNoteCalculator.leftOfLines(invoice, confirmed).getValue(line.id).quantity
            val quantity =
                if (part == 2 || line.unitPrice == null || random.nextInt(3) == 0) {
                    left
                } else {
                    (left * cents(1 + random.nextInt(99))).setScale(4, RoundingMode.DOWN)
                }
            if (quantity.signum() != 0) {
                val lines = listOf(CreditNoteCalculator.byLine(newLine(), line, quantity, 1))
                val calculation = CreditNoteCalculator.calculate(invoice, confirmed, lines)
                assertEquals(CreditProblem.None, calculation.problem, "seed $seed")
                confirmed += note(calculation, lines)
            }
        }
    }

    private fun assertWithinFigures(
        invoice: Invoice,
        confirmed: List<Invoice>,
        seed: Int,
    ) {
        val credits = confirmed.flatMap { it.vatRows }
        for (row in invoice.vatRows) {
            val left = row.base + credits.filter { it.ratePercent.compareTo(row.ratePercent) == 0 }.sumOf { it.base }
            assertTrue(left.signum() >= 0 && left <= row.base, "seed $seed: base $left of ${row.base}")
        }
    }

    @Test
    @Trait("requirement", "DC5,CN5")
    fun `a discounted invoice credited in parts stays within its figures and ends at exactly zero`() {
        for (seed in 0 until 5000) {
            val random = Random(seed.toLong())
            val invoice = issued(random, percent(random), false)
            if (!positive(invoice)) continue

            val confirmed = mutableListOf<Invoice>()
            // Every line by line, in up to three parts, one part per credit note.
            for (line in invoice.lines.shuffled(random)) {
                creditInParts(invoice, line, confirmed, random, seed)
                assertWithinFigures(invoice, confirmed, seed)
            }
            assertNothingLeft(invoice, confirmed, seed)
        }
    }

    @Test
    @Trait("requirement", "DC5")
    fun `amounts credited by rate get no document discount and the rest still nets to zero`() {
        for (seed in 0 until 3000) {
            val random = Random(seed.toLong())
            val invoice = issued(random, percent(random), false)
            val row = invoice.vatRows.firstOrNull { it.base > BigDecimal("0.01") } ?: continue

            val amount = cents(1 + random.nextInt(row.base.movePointRight(2).intValueExact() - 1))
            val lines = listOf(CreditNoteCalculator.byRate(newLine(), invoice, row.ratePercent, "Allowance", amount, 1))
            val calculation = CreditNoteCalculator.calculate(invoice, emptyList(), lines)
            assertEquals(CreditProblem.None, calculation.problem, "seed $seed")
            val credited = calculation.totals.rows.single()
            assertEquals(0, credited.base.compareTo(amount.negate()))
            assertEquals(0, credited.discount.signum())
            val confirmed = mutableListOf(note(calculation, lines))

            val rest = CreditNoteCalculator.everything(invoice, confirmed, ::newLine)
            if (rest.isNotEmpty()) {
                val remaining = CreditNoteCalculator.calculate(invoice, confirmed, rest)
                assertEquals(CreditProblem.None, remaining.problem, "seed $seed")
                confirmed += note(remaining, rest)
            }
            assertNothingLeft(invoice, confirmed, seed)
        }
    }
}
