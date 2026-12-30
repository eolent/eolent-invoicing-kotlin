package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.InvoiceOrder
import com.eolentislabs.eolent.invoicing.application.ListPosition
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** PRD L1 to L4 on a real database: the list filters say what the invoice itself says. */
class DueFilterDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : RulesDataShop(stores, unit, ids, sequences, jdbc) {
        @Test
        @Trait("requirement", "L1,L3,L4")
        fun `the unpaid and overdue filters agree with the invoices and the order by due date pages through ties`(): Unit =
            inTenant {
                val day = LocalDate.of(2026, 11, 20)
                val random = Random(5)
                for (i in 0 until 24) {
                    // Six due dates, so that the order has ties.
                    val net = BigDecimal("10.01") * BigDecimal(i + 1)
                    val invoice = confirmed(net.toPlainString(), LocalDate.of(2026, 11, 1).plusDays(i % 6L))
                    if (i % 4 != 3) {
                        val state = listOf("unpaid", "partlyPaid", "paid")[i % 4]
                        val paid = if (i % 4 == 0) money("0") else BigDecimal.valueOf(random.nextInt(4000).toLong(), 2)
                        s.payments.update(invoice.id, state, paid, 1)
                    }
                    if (i % 5 == 0) {
                        // The sixth is credited whole: partly paid and nothing left to pay.
                        val some = BigDecimal.valueOf(random.nextInt(30_000).toLong(), 2)
                        val total = checkNotNull(invoice.grandTotal)
                        val credited = if (i == 5) total else total.min(some)
                        jdbc.update(
                            "update invoicing_invoice set credited_total = ? where id = ?",
                            credited.negate(),
                            InvoicingDatabase.bind(invoice.id),
                        )
                    }
                }

                val all = s.invoices.list(100, null, filter()).items
                assertEquals(24, all.size)

                fun same(
                    filter: InvoiceFilter,
                    expected: (Invoice) -> Boolean,
                ) {
                    val listed = s.invoices.list(100, null, filter).items
                    assertEquals(all.filter(expected).map { it.id }.toSet(), listed.map { it.id }.toSet(), "$filter")
                    assertEquals(all.count(expected).toLong(), s.invoices.count(filter), "$filter")
                }

                assertTrue(all.any { it.isUnpaid })
                assertTrue(all.any { it.paymentState == "partlyPaid" && !it.isUnpaid })
                same(filter().copy(unpaid = true)) { it.isUnpaid }
                same(filter().copy(overdueOn = day)) { it.isOverdue(day) }
                same(filter().copy(paymentStates = listOf("unknown"))) { it.paymentState == null }
                same(filter().copy(paymentStates = listOf("paid", "unknown"))) { it.paymentState == null || it.paymentState == "paid" }
                same(filter().copy(dueFrom = day.minusDays(4), dueTo = day.minusDays(2))) {
                    it.dueDate >= day.minusDays(4) && it.dueDate <= day.minusDays(2)
                }

                for (order in listOf(InvoiceOrder.DUE_DATE, InvoiceOrder.DUE_DATE_DESCENDING)) {
                    val seen = mutableListOf<Invoice>()
                    var after: ListPosition? = null
                    do {
                        val page = s.invoices.list(5, after, filter().copy(order = order))
                        seen += page.items
                        val last = page.items.last()
                        after = ListPosition(last.createdAt, last.id, last.dueDate)
                    } while (page.hasMore)

                    assertEquals(24, seen.map { it.id }.toSet().size)
                    val dates = seen.map { it.dueDate }
                    assertEquals(if (order == InvoiceOrder.DUE_DATE) dates.sorted() else dates.sortedDescending(), dates)
                }
            }
    }
