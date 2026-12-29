package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.Random
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The arithmetic of a credit note (PRD CN3, CN5, CN6, CN8): the limits, the rounding remainder and the sign. */
class CreditNoteCalculatorTest {
    private val percents = listOf("0", "0.5", "10", "12", "15", "21").map(::BigDecimal)

    /** One line of a test invoice: with a price, or with a typed total. */
    private data class Spec(
        val quantity: BigDecimal,
        val price: BigDecimal?,
        val total: BigDecimal,
        val percent: BigDecimal,
    )

    private fun dec(text: String) = BigDecimal(text)

    private fun priced(
        quantity: String,
        price: String,
        percent: String,
    ) = Spec(dec(quantity), dec(price), BigDecimal.ZERO, dec(percent))

    private fun typed(
        quantity: String,
        total: String,
        percent: String,
    ) = Spec(dec(quantity), null, dec(total), dec(percent))

    private fun newLine() = InvoiceLine(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH)

    private fun issued(
        conversionRate: String,
        vararg specs: Spec,
    ) = issued(dec(conversionRate), specs.toList())

    private fun issued(
        conversionRate: BigDecimal,
        specs: List<Spec>,
    ): Invoice {
        val invoice = Invoice(UUID.randomUUID(), Instant.EPOCH)
        invoice.conversionRate = conversionRate
        invoice.documentNumber = "20260001"
        invoice.status = InvoiceStatuses.CONFIRMED
        specs.forEachIndexed { index, spec ->
            val line = InvoiceLine(UUID.randomUUID(), invoice.id, Instant.EPOCH)
            line.position = index + 1
            line.narration = "Line ${index + 1}"
            line.quantity = spec.quantity
            line.unitPrice = spec.price
            line.lineTotal = spec.price?.let { InvoiceCalculator.lineTotal(spec.quantity, it) } ?: Rounding.money(spec.total)
            line.taxRatePercent = spec.percent
            line.taxRateId = UUID.randomUUID()
            invoice.lines += line
        }
        val totals = invoice.calculate()
        invoice.vatRows += totals.rows.map(::vatRow)
        invoice.totalLines = totals.totalLines
        invoice.grandTotal = totals.grandTotal
        invoice.totalLinesAccounting = totals.totalLinesAccounting
        invoice.grandTotalAccounting = totals.grandTotalAccounting
        return invoice
    }

    private fun vatRow(r: VatSummaryRow) =
        InvoiceVatRow(UUID.randomUUID(), UUID.randomUUID()).also {
            it.ratePercent = r.ratePercent
            it.base = r.base
            it.vat = r.vat
            it.total = r.total
            it.baseAccounting = r.baseAccounting
            it.vatAccounting = r.vatAccounting
            it.totalAccounting = r.totalAccounting
        }

    // What confirming stores, without the use case.
    private fun confirm(
        confirmed: MutableList<Invoice>,
        calculation: CreditCalculation,
        lines: List<InvoiceLine>,
    ): Invoice {
        val note = Invoice(UUID.randomUUID(), Instant.EPOCH)
        note.documentType = DocumentTypes.CREDIT_NOTE
        lines.forEachIndexed { i, line ->
            line.lineTotal = calculation.lineTotals[i]
            note.lines += line
        }
        note.vatRows += calculation.totals.rows.map(::vatRow)
        confirmed += note
        return note
    }

    private fun credit(
        invoice: Invoice,
        confirmed: MutableList<Invoice>,
        lines: List<InvoiceLine>,
    ): Pair<CreditCalculation, Invoice?> {
        val calculation = CreditNoteCalculator.calculate(invoice, confirmed, lines)
        val stands = calculation.problem == CreditProblem.None && calculation.totals.grandTotal.signum() < 0
        return calculation to if (stands) confirm(confirmed, calculation, lines) else null
    }

    private fun credit(
        invoice: Invoice,
        confirmed: MutableList<Invoice>,
        vararg lines: InvoiceLine,
    ) = credit(invoice, confirmed, lines.toList())

    private fun byLine(
        invoice: Invoice,
        position: Int,
        quantity: String,
    ) = CreditNoteCalculator.byLine(newLine(), invoice.lines[position - 1], dec(quantity), 1)

    private fun byRate(
        invoice: Invoice,
        percent: String,
        amount: String,
    ) = CreditNoteCalculator.byRate(newLine(), invoice, dec(percent), "Discount", dec(amount), 1)

    private fun everything(
        invoice: Invoice,
        confirmed: List<Invoice>,
    ) = CreditNoteCalculator.everything(invoice, confirmed, ::newLine)

    private fun sum(values: List<BigDecimal>) = values.fold(BigDecimal.ZERO, BigDecimal::add)

    private fun assertMoney(
        expected: List<String>,
        actual: List<BigDecimal>,
    ) = assertEquals(expected.map { dec(it).setScale(2) }, actual.map { it.setScale(2) })

    private fun assertWithinTheInvoice(
        invoice: Invoice,
        confirmed: List<Invoice>,
        seed: Int,
    ) {
        for (row in invoice.vatRows) {
            val credited = confirmed.flatMap { it.vatRows }.filter { it.ratePercent.compareTo(row.ratePercent) == 0 }
            val figures =
                listOf(
                    Triple("base", row.base, credited.map { it.base }),
                    Triple("vat", row.vat, credited.map { it.vat }),
                    Triple("base accounting", row.baseAccounting, credited.map { it.baseAccounting }),
                    Triple("vat accounting", row.vatAccounting, credited.map { it.vatAccounting }),
                )
            for ((name, invoiced, differences) in figures) {
                val left = invoiced.add(sum(differences))
                assertTrue(
                    left >= invoiced.min(BigDecimal.ZERO) && left <= invoiced.max(BigDecimal.ZERO),
                    "seed $seed: $name of ${row.ratePercent} % leaves $left of $invoiced",
                )
            }
        }
        for ((id, rest) in CreditNoteCalculator.leftOfLines(invoice, confirmed)) {
            val line = invoice.lines.single { it.id == id }
            assertTrue(
                rest.quantity >= line.quantity.min(BigDecimal.ZERO) && rest.quantity <= line.quantity.max(BigDecimal.ZERO),
                "seed $seed: quantity of line ${line.position} leaves ${rest.quantity}",
            )
        }
    }

    private fun assertNothingLeft(
        invoice: Invoice,
        confirmed: List<Invoice>,
        seed: Int,
    ) {
        for (percent in invoice.vatRows.map { it.ratePercent }) {
            val rows = (invoice.vatRows + confirmed.flatMap { it.vatRows }).filter { it.ratePercent.compareTo(percent) == 0 }
            val columns =
                listOf(
                    rows.map { it.base },
                    rows.map { it.vat },
                    rows.map { it.total },
                    rows.map { it.baseAccounting },
                    rows.map { it.vatAccounting },
                    rows.map { it.totalAccounting },
                )
            assertTrue(columns.all { sum(it).signum() == 0 }, "seed $seed: something of $percent % is left")
        }
    }

    @Test
    @Trait("requirement", "CN5,CN6")
    fun `credited in parts and then the rest an invoice nets to exactly zero, seeds 0 to 999`() = netsToZero(0)

    @Test
    @Trait("requirement", "CN5,CN6")
    fun `credited in parts and then the rest an invoice nets to exactly zero, seeds 1000 to 1999`() = netsToZero(1000)

    private fun Random.between(
        from: Int,
        until: Int,
    ) = from + nextInt(until - from)

    private fun Random.hundredths(value: Int) = BigDecimal.valueOf(value.toLong(), 2)

    private fun Random.oneIn(n: Int) = nextInt(n) == 0

    private fun netsToZero(firstSeed: Int) {
        var credited = 0
        for (seed in firstSeed until firstSeed + 1000) {
            val random = Random(seed.toLong())
            val rate = if (random.oneIn(3)) BigDecimal.ONE else BigDecimal.valueOf(random.between(1, 40_000_000).toLong(), 6)
            val invoice = issued(rate, random.lines())
            if (invoice.grandTotal!!.signum() <= 0) continue
            credited++

            val confirmed = mutableListOf<Invoice>()
            repeat(30) {
                credit(invoice, confirmed, random.byLines(invoice, confirmed).let { it + random.byRates(invoice, confirmed, it.size) })
                assertWithinTheInvoice(invoice, confirmed, seed)
            }

            val (last, _) = credit(invoice, confirmed, everything(invoice, confirmed))
            assertEquals(CreditProblem.None, last.problem, "seed $seed: the rest is refused")
            assertNothingLeft(invoice, confirmed, seed)
            assertTotalsNetToZero(invoice, confirmed, seed)
        }
        assertTrue(credited > 500, "the seeds give invoices to credit: $credited")
    }

    // The lines of a random invoice; no rate sums below zero (I3b).
    private fun Random.lines(): List<Spec> {
        val lines = mutableListOf<Spec>()
        val count = between(1, 8)
        val used =
            percents
                .map { it to nextInt() }
                .sortedBy { it.second }
                .map { it.first }
                .take(between(1, 4))
        repeat(count) { lines += line(used[between(0, used.size)]) }
        for (percent in used) {
            val total =
                sum(
                    lines.filter { it.percent == percent }.map { l ->
                        l.price?.let { InvoiceCalculator.lineTotal(l.quantity, it) } ?: l.total
                    },
                )
            if (total.signum() < 0) lines += Spec(BigDecimal.ONE, null, total.negate().add(hundredths(between(0, 100))), percent)
        }
        return lines
    }

    private fun Random.line(percent: BigDecimal): Spec {
        val quantity = if (oneIn(2)) BigDecimal(between(1, 6)) else BigDecimal.valueOf(between(1, 100_000).toLong(), 4)
        val sign = if (oneIn(5)) -1 else 1
        if (oneIn(4)) return Spec(quantity, null, hundredths(sign * between(1, 100_000)), percent)
        val price = if (oneIn(3)) between(1, 10) else between(1, 100_000)
        return Spec(quantity, hundredths(sign * price), BigDecimal.ZERO, percent)
    }

    private fun Random.byLines(
        invoice: Invoice,
        confirmed: List<Invoice>,
    ): List<InvoiceLine> {
        val left = CreditNoteCalculator.leftOfLines(invoice, confirmed)
        val notes = mutableListOf<InvoiceLine>()
        for (line in invoice.lines.filter { oneIn(3) }) {
            val quantity = left.getValue(line.id).quantity
            if (quantity.signum() == 0) continue
            val part =
                if (line.unitPrice == null || oneIn(3)) {
                    quantity
                } else {
                    quantity.multiply(hundredths(between(1, 100))).setScale(4, RoundingMode.HALF_EVEN).max(dec("0.0001"))
                }
            notes += CreditNoteCalculator.byLine(newLine(), line, part, notes.size + 1)
        }
        return notes
    }

    private fun Random.byRates(
        invoice: Invoice,
        confirmed: List<Invoice>,
        before: Int,
    ): List<InvoiceLine> {
        val notes = mutableListOf<InvoiceLine>()
        for (row in invoice.vatRows.filter { oneIn(3) }) {
            val credited = confirmed.flatMap { it.vatRows }.filter { it.ratePercent == row.ratePercent }
            val rest = row.base.add(sum(credited.map { it.base }))
            if (rest.signum() <= 0) continue
            val amount = if (oneIn(4)) rest else hundredths(between(1, rest.movePointRight(2).intValueExact() + 1))
            notes +=
                CreditNoteCalculator.byRate(newLine(), invoice, row.ratePercent, "Part", amount, before + notes.size + 1)
        }
        return notes
    }

    private fun assertTotalsNetToZero(
        invoice: Invoice,
        confirmed: List<Invoice>,
        seed: Int,
    ) {
        val rows = confirmed.flatMap { it.vatRows }
        val figures =
            listOf(
                invoice.totalLines to rows.map { it.base },
                invoice.grandTotal to rows.map { it.total },
                invoice.totalLinesAccounting to rows.map { it.baseAccounting },
                invoice.grandTotalAccounting to rows.map { it.totalAccounting },
            )
        assertTrue(figures.all { (invoiced, credited) -> sum(credited).add(invoiced!!).signum() == 0 }, "seed $seed: totals")
    }

    @Test
    @Trait("requirement", "CN3,CN6,CN8")
    fun `credited at once every figure is the invoice's negated`() {
        val invoice =
            issued("24.335", priced("3", "0.05", "21"), typed("1", "1234.57", "12"), priced("2.5", "19.99", "21"))
        val lines = everything(invoice, emptyList())
        assertTrue(lines.all { it.correctsLineId != null })
        assertEquals(listOf(dec("-3"), dec("-1"), dec("-2.5")), lines.map { it.quantity })
        val calculation = CreditNoteCalculator.calculate(invoice, emptyList(), lines)
        assertEquals(CreditProblem.None, calculation.problem)
        assertEquals(invoice.lines.map { it.lineTotal.negate() }, calculation.lineTotals)
        assertEquals(
            listOf(invoice.totalLines, invoice.grandTotal, invoice.totalLinesAccounting, invoice.grandTotalAccounting)
                .map { it!!.negate() },
            with(calculation.totals) { listOf(totalLines, grandTotal, totalLinesAccounting, grandTotalAccounting) },
        )
    }

    @Test
    @Trait("requirement", "CN6")
    fun `the part that brings a rate to zero takes the remaining VAT and accounting amounts`() {
        // 3 x 0.05 at 21 %: VAT of the whole is 0.03, of each third 0.01; 0.10 at 21 % would be 0.02.
        val invoice = issued("3.3", priced("3", "0.05", "21"))
        val confirmed = mutableListOf<Invoice>()
        repeat(3) {
            val (calculation, note) = credit(invoice, confirmed, byLine(invoice, 1, "1"))
            assertNotNull(note)
            assertMoney(listOf("-0.05"), listOf(calculation.totals.totalLines))
        }
        assertNothingLeft(invoice, confirmed, 0)

        // Parts whose own rounding would take more than the invoice has: no row takes more than remains.
        val small = issued("1", typed("10", "0.10", "21"))
        val parts = mutableListOf<Invoice>()
        repeat(10) { i ->
            assertNotNull(credit(small, parts, byRate(small, "21", "0.01")).second)
            assertWithinTheInvoice(small, parts, i)
        }
        assertNothingLeft(small, parts, 1)
    }

    @Test
    @Trait("requirement", "CN5")
    fun `more than was invoiced is refused per rate and per line`() {
        val invoice = issued("1", priced("2", "50", "21"), typed("1", "10", "12"))
        val confirmed = mutableListOf<Invoice>()

        fun problem(vararg lines: InvoiceLine) = credit(invoice, confirmed, lines.toList()).first.problem

        assertEquals(CreditProblem.LineExceeded, problem(byLine(invoice, 1, "2.0001")))
        assertEquals(CreditProblem.LineExceeded, problem(byLine(invoice, 1, "-1")))
        assertEquals(CreditProblem.LineExceeded, problem(byLine(invoice, 1, "1.5"), byLine(invoice, 1, "1")))
        assertEquals(CreditProblem.TypedLineOnlyWhole, problem(byLine(invoice, 2, "0.5")))
        assertEquals(CreditProblem.RateExceeded, problem(byRate(invoice, "21", "100.01")))
        assertEquals(CreditProblem.RateExceeded, problem(byRate(invoice, "15", "1")))
        assertEquals(CreditProblem.RateExceeded, problem(byLine(invoice, 1, "1"), byRate(invoice, "21", "50.01")))
        assertEquals(CreditProblem.LineNotOnInvoice, problem(byLine(issued("1", priced("1", "1", "21")), 1, "1")))
        assertTrue(confirmed.isEmpty())

        assertNotNull(credit(invoice, confirmed, byRate(invoice, "21", "100")).second)
        // The line still has its quantity, but the rate has nothing left.
        assertEquals(CreditProblem.RateExceeded, problem(byLine(invoice, 1, "1")))
        assertNotNull(credit(invoice, confirmed, everything(invoice, confirmed)).second)
        assertTrue(everything(invoice, confirmed).isEmpty())
    }

    @Test
    @Trait("requirement", "CN3,CN8")
    fun `a discount line is credited with its own sign and its credit is positive`() {
        val invoice = issued("1", priced("1", "100", "21"), priced("1", "-20", "21"))

        // The goods without the discount would credit more than the rate has, the discount alone would raise it.
        fun calculate(vararg lines: InvoiceLine) = CreditNoteCalculator.calculate(invoice, emptyList(), lines.toList())
        assertEquals(CreditProblem.RateExceeded, calculate(byLine(invoice, 1, "1")).problem)
        assertEquals(CreditProblem.RateExceeded, calculate(byLine(invoice, 2, "1")).problem)
        val both = calculate(byLine(invoice, 1, "1"), byLine(invoice, 2, "1"))
        assertEquals(CreditProblem.None, both.problem)
        assertMoney(listOf("-100", "20"), both.lineTotals)
        assertMoney(listOf("-80", "-96.8"), listOf(both.totals.totalLines, both.totals.grandTotal))
    }

    @Test
    @Trait("requirement", "CN3")
    fun `once something was credited or the lines do not add up the rest is one line per rate`() {
        val invoice = issued("1", priced("2", "50", "21"), typed("1", "10", "12"))
        val confirmed = mutableListOf<Invoice>()
        assertNotNull(credit(invoice, confirmed, byLine(invoice, 1, "1")).second)
        val rest = everything(invoice, confirmed)
        assertMoney(listOf("12", "21"), rest.map { it.taxRatePercent })
        assertMoney(listOf("-10", "-50"), rest.map { it.lineTotal })
        assertEquals("20260001 (12 %)", rest.first().narration)
        for (line in rest) {
            assertNull(line.correctsLineId)
            assertNull(line.productId)
            assertNull(line.unitPrice)
            assertEquals(dec("-1"), line.quantity)
        }

        // A loaded invoice whose stored row is not the sum of its lines.
        val loaded = issued("1", typed("1", "100", "21"))
        loaded.vatRows[0].base = dec("100.01")
        assertMoney(listOf("-100.01"), everything(loaded, emptyList()).map { it.lineTotal })
    }

    @Test
    @Trait("requirement", "CN3,CN8")
    fun `the client gives the quantity with the line's sign and the opposite is stored`() {
        for ((invoiced, given, stored) in listOf(Triple("2", "1", "-1"), Triple("-2", "-1", "1"))) {
            // A line that takes goods back sits beside one that sells more, so that the rate does not sum below zero.
            val invoice = issued("1", priced(invoiced, "10", "21"), priced("1", "100", "21"))
            val line = byLine(invoice, 1, given)
            assertEquals(dec(stored), line.quantity)
            val lines = if (invoiced == "2") listOf(line) else listOf(line, byLine(invoice, 2, "0.5"))
            val credit = CreditNoteCalculator.calculate(invoice, emptyList(), lines)
            assertEquals(CreditProblem.None, credit.problem)
            assertMoney(listOf(dec(stored).multiply(BigDecimal.TEN).toPlainString()), listOf(credit.lineTotals[0]))
            val opposite = dec(given).negate().toPlainString()
            val refused =
                CreditNoteCalculator.calculate(invoice, emptyList(), listOf(byLine(invoice, 1, opposite), byLine(invoice, 2, "0.5")))
            assertEquals(CreditProblem.LineExceeded, refused.problem)
        }
    }

    @Test
    @Trait("requirement", "CN5")
    fun `a negative VAT row of an older invoice is credited with the signs reversed`() {
        // Issued before I3b: 100 at 21 % and -20 at 12 %, 98.60 in all.
        val invoice = issued("2", priced("1", "100", "21"), priced("2", "-10", "12"))
        val confirmed = mutableListOf<Invoice>()
        assertMoney(listOf("98.6"), listOf(invoice.grandTotal!!))

        fun problem(line: InvoiceLine) = credit(invoice, confirmed, line).first.problem

        // More of the negative row than it has, and a by-rate amount that would take what remains of it away from zero.
        assertEquals(CreditProblem.LineExceeded, problem(byLine(invoice, 2, "3")))
        assertEquals(CreditProblem.RateExceeded, problem(byRate(invoice, "12", "1")))
        // The positive row alone would credit 121, more than the invoice charged.
        assertEquals(CreditProblem.TotalExceeded, problem(byLine(invoice, 1, "1")))
        assertTrue(confirmed.isEmpty())

        val (part, note) = credit(invoice, confirmed, byLine(invoice, 1, "0.5"), byLine(invoice, 2, "1"))
        assertNotNull(note)
        assertMoney(listOf("-50", "10"), part.lineTotals)
        assertWithinTheInvoice(invoice, confirmed, 0)

        val (rest, last) = credit(invoice, confirmed, everything(invoice, confirmed))
        assertNotNull(last)
        assertMoney(listOf("10", "-50"), rest.lineTotals)
        assertNothingLeft(invoice, confirmed, 1)
    }
}
