package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.Random
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is outstanding (PRD L2, L3) and what is due of an invoice in instalments (PRD IP3, IP4), over many amounts. */
class DueTest {
    private val issue = LocalDate.of(2026, 11, 1)
    private val due = LocalDate.of(2026, 11, 15)
    private val zero = BigDecimal("0.00")

    private fun cents(value: Int) = BigDecimal.valueOf(value.toLong(), 2)

    private fun confirmed() = Invoice(UUID.randomUUID(), Instant.EPOCH).also { it.status = InvoiceStatuses.CONFIRMED }

    private fun Invoice.instalment(
        day: LocalDate,
        value: BigDecimal,
    ) {
        instalments +=
            InvoiceInstalment(UUID.randomUUID(), id).also {
                it.dueDate = day
                it.amount = value
            }
    }

    @Test
    @Trait("requirement", "L2,L3")
    fun `the outstanding amount is total plus credited less paid and never below zero`() {
        val random = Random(20261229)
        for (i in 0 until 20_000) {
            val total = cents(random.nextInt(10_000_000))
            val credited = (if (i % 3 == 0) total else cents(random.nextInt(total.movePointRight(2).intValueExact() + 1))).negate()
            val paid = if (i % 4 == 0) total + credited else cents(random.nextInt(12_000_000))
            val state = listOf(PaymentStates.PAID, PaymentStates.UNPAID, PaymentStates.PARTLY_PAID, null)[i % 4]
            val invoice = confirmed()
            invoice.dueDate = due
            invoice.grandTotal = total
            invoice.creditedTotal = credited
            invoice.paymentState = state
            invoice.paidAmount = paid.takeIf { state != null }

            if (state == null) {
                assertNull(invoice.outstanding)
                assertFalse(invoice.isUnpaid)
                continue
            }
            val expected = (total + credited - paid).max(zero)
            assertEquals(0, expected.compareTo(invoice.outstanding), "case $i")
            assertEquals(expected.signum() > 0 && state != PaymentStates.PAID, invoice.isUnpaid)
            assertFalse(invoice.isOverdue(due))
            assertEquals(invoice.isUnpaid, invoice.isOverdue(due.plusDays(1)))
        }
    }

    // The second way of counting: what each instalment still asks for after the credit, from the last one back, and the
    // payment, from the first one on.
    private fun stillOpen(
        amounts: List<BigDecimal>,
        credited: BigDecimal,
        paid: BigDecimal,
    ): List<BigDecimal> {
        val open = amounts.toMutableList()

        fun take(
            from: Iterable<Int>,
            value: BigDecimal,
        ) {
            var left = value
            for (i in from) {
                val taken = open[i].min(left)
                open[i] -= taken
                left -= taken
            }
        }
        take(open.indices.reversed(), credited)
        take(open.indices, paid)
        return open
    }

    @Test
    @Trait("requirement", "IP3,IP4,L3")
    fun `credit takes from the latest instalments and payment covers the earliest`() {
        for (seed in 0 until 5000) {
            val random = Random(seed.toLong())
            val invoice = confirmed()
            var day = issue
            repeat(2 + random.nextInt(11)) {
                day = day.plusDays(1L + random.nextInt(39))
                invoice.instalment(day, cents(1 + random.nextInt(99_999)))
            }
            val total = invoice.instalments.sumOf { it.amount }
            val totalCents = total.movePointRight(2).intValueExact()
            val credited =
                when {
                    seed % 7 == 0 -> total
                    random.nextInt(3) == 0 -> cents(random.nextInt(totalCents))
                    else -> zero
                }
            val paid =
                when (random.nextInt(4)) {
                    0 -> zero
                    1 -> total - credited
                    else -> cents(random.nextInt(totalCents + 100))
                }
            invoice.grandTotal = total
            invoice.creditedTotal = credited.negate()
            invoice.dueDate = day
            invoice.paidAmount = paid
            invoice.paymentState = if (paid.signum() == 0) PaymentStates.UNPAID else PaymentStates.PARTLY_PAID

            val open = stillOpen(invoice.instalments.map { it.amount }, credited, paid)
            val dates = invoice.instalments.map { it.dueDate }
            for (asked in dates.flatMap { listOf(it.minusDays(1), it, it.plusDays(1)) } + issue) {
                val expected = open.filterIndexed { i, _ -> dates[i] < asked }.fold(zero, BigDecimal::add)
                val next = dates.indices.firstOrNull { dates[it] >= asked && open[it].signum() > 0 }?.let { dates[it] }
                assertEquals(0, expected.compareTo(invoice.amountDue(asked)), "seed $seed on $asked")
                assertEquals(next, invoice.nextDueDate(asked), "seed $seed after $asked")
                assertEquals(invoice.isUnpaid && expected.signum() > 0, invoice.isOverdue(asked))
                assertTrue(expected <= invoice.outstanding)
            }
            // Everything dated before a day after the last is what is outstanding.
            assertEquals(0, checkNotNull(invoice.outstanding).compareTo(invoice.amountDue(day.plusDays(1))))
        }
    }

    @Test
    @Trait("requirement", "IP4")
    fun `without a payment state nothing is known to be due`() {
        val invoice = confirmed()
        invoice.grandTotal = cents(1000)
        invoice.instalment(issue, cents(500))
        invoice.instalment(issue.plusDays(1), cents(500))

        assertNull(invoice.amountDue(issue.plusDays(5)))
        assertNull(invoice.nextDueDate(issue))
        assertFalse(invoice.isOverdue(issue.plusDays(5)))
    }
}
