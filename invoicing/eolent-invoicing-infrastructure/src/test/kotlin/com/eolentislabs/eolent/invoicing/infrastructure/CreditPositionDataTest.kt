package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CustomerTerms
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** PRD CL1 to CL3 on a real database: the sums the database makes are the sums of the invoices. */
class CreditPositionDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : RulesDataShop(stores, unit, ids, sequences, jdbc) {
        private fun settings(terms: CustomerTerms) = s.catalog.setSettings(customer, null, null, { terms })

        @Test
        @Trait("requirement", "CL1,CL2,CL3")
        fun `the credit position adds up the invoices and the customer's term comes first`(): Unit =
            inTenant {
                assertNull(s.invoices.creditPosition(customer, null).creditLimit)

                val random = Random(9)
                var open = money("0")
                var unknown = money("0")
                repeat(16) { i ->
                    val invoice = confirmed((BigDecimal.valueOf(random.nextInt(500_000) + 10_000L, 2)).toPlainString())
                    val total = checkNotNull(invoice.grandTotal)
                    val credited = if (i % 3 == 0) BigDecimal.valueOf(random.nextInt(4999) + 1L, 2) else money("0")
                    jdbc.update(
                        "update invoicing_invoice set credited_total = ? where id = ?",
                        credited.negate(),
                        InvoicingDatabase.bind(invoice.id),
                    )
                    if (i % 4 == 3) {
                        unknown += total - credited
                    } else {
                        val state = listOf("unpaid", "partlyPaid", "paid")[i % 4]
                        val paid = if (i % 4 == 0) money("0") else BigDecimal.valueOf(random.nextInt(20_000).toLong(), 2)
                        s.payments.update(invoice.id, state, paid, 1)
                        if (state != "paid") open += (total - credited - paid).max(money("0"))
                    }
                }

                // Another currency is told, not added; a draft in it is not yet.
                val other =
                    draft("10", CreateInvoice(sellerId, customer, today, "EUR", conversionRate = BigDecimal("25")))
                assertFalse(stores.invoices.creditFigures(customer, "CZK").otherCurrencies)
                s.invoices.confirm(other.id) { }

                val pending = draft("100")
                settings(CustomerTerms(45, open + money("121"), "CZK"))
                val position = s.invoices.creditPosition(customer, null)
                assertEquals(open + money("121"), position.creditLimit)
                assertEquals("CZK", position.currency)
                assertEquals(open, position.openAmount)
                assertEquals(unknown, position.unknownAmount)
                assertTrue(position.otherCurrencies)
                assertFalse(position.exceeded)

                // With the draft it is at the limit and not above it, and one cent above with a cent less of limit.
                assertFalse(s.invoices.creditPosition(customer, pending.id).exceeded)
                settings(CustomerTerms(45, open + money("120.99"), "CZK"))
                assertTrue(s.invoices.creditPosition(customer, pending.id).exceeded)
                assertFalse(s.invoices.creditPosition(customer, null).exceeded)

                // The customer's term comes before the seller's 14 days; a term or a due date of the request comes first;
                // drafts that exist keep theirs.
                assertEquals(14 to today.plusDays(14), pending.paymentTermDays to pending.dueDate)
                val own = draft("1")
                assertEquals(45 to today.plusDays(45), own.paymentTermDays to own.dueDate)
                val asked = draft("1", CreateInvoice(sellerId, customer, today, paymentTermDays = 7))
                assertEquals(7 to today.plusDays(7), asked.paymentTermDays to asked.dueDate)
                assertEquals(today.plusDays(3), draft("1", CreateInvoice(sellerId, customer, today, dueDate = today.plusDays(3))).dueDate)

                // Nothing is refused because of the limit.
                s.invoices.confirm(pending.id) { }
                assertTrue(s.invoices.creditPosition(customer, null).unknownAmount!! > unknown)
            }
    }
