package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The arithmetic of an invoice: the worked examples of the old system's data dictionary, with the one rounding rule of
 * the new module (half away from zero). Where the old figure differs, the test says by how much and why.
 */
class CalculatorTest {
    private fun d(text: String) = BigDecimal(text)

    private fun calculate(
        rate: String,
        vararg lines: Pair<String, String>,
    ) = InvoiceCalculator.calculate(lines.map { d(it.first) to d(it.second) }, d(rate))

    @Test
    @Trait("requirement", "I3")
    fun `two lines at one rate give one VAT row`() {
        val totals = calculate("1", "500" to "20", "500" to "20")
        val row = totals.rows.single()
        assertEquals(listOf(d("1000.00"), d("200.00"), d("1200.00")), listOf(row.base, row.vat, row.total))
        assertEquals(listOf(d("1000.00"), d("1200.00")), listOf(totals.totalLines, totals.grandTotal))
    }

    @Test
    @Trait("requirement", "I3")
    fun `two rates give two rows ordered by rate`() {
        val totals = calculate("1", "100.00" to "21", "50.00" to "12")
        assertEquals(listOf(d("12.00"), d("21.00")), totals.rows.map { it.ratePercent })
        assertEquals(listOf(d("6.00"), d("21.00")), totals.rows.map { it.vat })
        assertEquals(listOf(d("150.00"), d("177.00")), listOf(totals.totalLines, totals.grandTotal))
    }

    @Test
    @Trait("requirement", "I3")
    fun `lines of one rate are summed before the VAT is taken, never per line`() {
        // Three lines of 0.50 at 21 %: per group 1.50 x 21 % = 0.315 -> 0.32. Per line it would be 3 x 0.11 = 0.33.
        val totals = calculate("1", "0.50" to "21", "0.50" to "21", "0.50" to "21")
        assertEquals(d("0.32"), totals.rows.single().vat)
        assertEquals(d("1.82"), totals.grandTotal)
    }

    @Test
    @Trait("requirement", "I3")
    fun `a midpoint of VAT goes away from zero where the old system went to the even neighbour`() {
        val totals = calculate("1", "0.50" to "21")
        assertEquals(d("0.11"), totals.rows[0].vat)
        assertEquals(d("0.61"), totals.grandTotal)
    }

    @Test
    @Trait("requirement", "I3")
    fun `foreign currency converts part by part and the parts add up`() {
        val totals = calculate("24.335", "100.00" to "21")
        val row = totals.rows.single()
        assertEquals(listOf(d("2433.50"), d("511.04"), d("2944.54")), listOf(row.baseAccounting, row.vatAccounting, row.totalAccounting))
        assertEquals(listOf(d("2433.50"), d("2944.54")), listOf(totals.totalLinesAccounting, totals.grandTotalAccounting))
    }

    @Test
    @Trait("requirement", "I3")
    fun `the accounting grand total is the sum of its parts where the old system was a cent off`() {
        val totals = calculate("22.343", "235.15" to "15")
        assertEquals(d("35.27"), totals.rows[0].vat)
        assertEquals(d("270.42"), totals.grandTotal)
        assertEquals(listOf(d("5253.96"), d("6042.00")), listOf(totals.totalLinesAccounting, totals.grandTotalAccounting))
        assertEquals(totals.totalLinesAccounting + totals.rows.sumOf { it.vatAccounting }, totals.grandTotalAccounting)
    }

    @Test
    @Trait("requirement", "I3")
    fun `mixed rates in a foreign currency`() {
        val totals = calculate("25.123", "33.33" to "21", "66.67" to "21", "10.10" to "12")
        assertEquals(listOf(d("110.10"), d("132.31")), listOf(totals.totalLines, totals.grandTotal))
        assertEquals(listOf(d("1.21"), d("21.00")), totals.rows.map { it.vat })
        assertEquals(listOf(d("30.40"), d("527.58")), totals.rows.map { it.vatAccounting })
        assertEquals(listOf(d("2766.04"), d("3324.02")), listOf(totals.totalLinesAccounting, totals.grandTotalAccounting))
    }

    @Test
    @Trait("requirement", "I3")
    fun `a zero rate still has a row with no VAT`() {
        val totals = calculate("1", "100" to "0")
        assertEquals(listOf(d("100.00"), d("0.00"), d("100.00")), listOf(totals.rows[0].base, totals.rows[0].vat, totals.grandTotal))
    }

    @Test
    @Trait("requirement", "I2")
    fun `a line total is quantity times price rounded half away from zero`() {
        for (
        (price, quantity, expected) in
        listOf(
            Triple("19.99", "2.5", "49.98"),
            Triple("0.33", "0.5", "0.17"),
            Triple("12.5", "3", "37.50"),
            Triple("10", "-1", "-10.00"),
        )
        ) {
            assertEquals(d(expected), InvoiceCalculator.lineTotal(d(quantity), d(price)), "$quantity x $price")
        }
    }

    @Test
    @Trait("requirement", "I3")
    fun `a rate that is not positive is refused`() {
        assertFailsWith<IllegalArgumentException> { InvoiceCalculator.calculate(listOf(d("1") to d("21")), BigDecimal.ZERO) }
    }

    @Test
    @Trait("requirement", "N1")
    fun `a number is rendered from the format, the year and the counter`() {
        assertEquals("20260007", NumberFormat.render("{yyyy}{counter:0000}", 2026, 7))
        assertEquals("INV-2026-000012", NumberFormat.render("INV-{yyyy}-{counter:000000}", 2026, 12))
        assertEquals("4711", NumberFormat.render("{counter:0}", 2026, 4711))
    }

    @Test
    @Trait("requirement", "N1")
    fun `a format needs exactly one counter and no other braces`() {
        for (valid in listOf("{yyyy}{counter:0000}", "{counter:0}")) assertTrue(NumberFormat.isValid(valid), valid)
        for (invalid in listOf("", "no counter", "{counter:00}{counter:00}", "{counter:4}", "{counter:00}{month}", "{counter:00}}")) {
            assertFalse(NumberFormat.isValid(invalid), invalid)
        }
        assertFalse(NumberFormat.isValid(null))
    }

    @Test
    @Trait("requirement", "N1")
    fun `a series with a year has one counter per year, one without has one in all, and each series has its own`() {
        val seller = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val series = UUID.fromString("66666666-7777-4888-8999-aaaaaaaaaaaa")
        val other = UUID.fromString("bbbbbbbb-cccc-4ddd-8eee-ffffffffffff")
        val yearly = "{yyyy}{counter:0000}"
        val endless = "{counter:0000}"
        assertEquals(
            "invoicing.invoice:11111111-2222-4333-8444-555555555555:66666666-7777-4888-8999-aaaaaaaaaaaa:2026",
            NumberFormat.sequenceKey(seller, series, yearly, 2026),
        )
        assertNotEquals(NumberFormat.sequenceKey(seller, series, yearly, 2026), NumberFormat.sequenceKey(seller, series, yearly, 2027))
        assertEquals(NumberFormat.sequenceKey(seller, series, endless, 2026), NumberFormat.sequenceKey(seller, series, endless, 2027))
        assertNotEquals(NumberFormat.sequenceKey(seller, series, endless, 2026), NumberFormat.sequenceKey(seller, other, endless, 2026))
    }

    @Test
    @Trait("requirement", "N4")
    fun `the first free counter lies after the highest legacy number of the year`() {
        val numbers = listOf("20260007", "20260012", "20250099", "garbage")
        assertEquals(13L, LegacyNumbers.firstFreeCounter("{yyyy}{counter:0000}", 2026, numbers))
        assertEquals(1L, LegacyNumbers.firstFreeCounter("{yyyy}{counter:0000}", 2027, numbers))
    }

    @Test
    @Trait("requirement", "I14")
    fun `only a payment in personal contact can be paid at confirmation`() {
        assertTrue(PaymentMethods.canBePaidAtConfirmation(PaymentMethods.CASH))
        assertTrue(PaymentMethods.canBePaidAtConfirmation(PaymentMethods.CARD))
        assertFalse(PaymentMethods.canBePaidAtConfirmation(PaymentMethods.BANK_TRANSFER))
        assertFalse(PaymentMethods.isValid("barter"))
        assertFalse(PaymentMethods.isValid(null))
    }
}
