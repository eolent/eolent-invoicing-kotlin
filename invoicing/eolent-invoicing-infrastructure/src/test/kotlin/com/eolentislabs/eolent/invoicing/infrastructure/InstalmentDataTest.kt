package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.InstalmentRequest
import com.eolentislabs.eolent.invoicing.contracts.InvoiceInstalmentInfo
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** PRD IP1 to IP5 on a real database. */
class InstalmentDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : RulesDataShop(stores, unit, ids, sequences, jdbc) {
        private fun on(
            days: Long,
            amount: String,
        ) = InstalmentRequest(today.plusDays(days), money(amount))

        private fun set(
            id: UUID,
            vararg instalments: InstalmentRequest,
        ) = s.invoices.setInstalments(id, instalments.toList()) { }

        private fun schedule(invoice: Invoice) =
            invoice.instalments.sortedBy { it.dueDate }.joinToString(" ") {
                "${ChronoUnit.DAYS.between(invoice.issueDate, it.dueDate)}:${it.amount.setScale(2)}"
            }

        private fun stored(id: UUID) =
            jdbc.queryForObject(
                "select count(*) from invoicing_invoice_instalment where invoice_id = ?",
                Int::class.java,
                InvoicingDatabase.bind(id),
            )

        @Test
        @Trait("requirement", "IP1,IP2,IP3,IP4,IP5")
        fun `instalments are set as a whole, confirmed when they add up and drive the overdue filter`(): Unit =
            inTenant {
                val id = draft("100").id
                set(id, on(30, "50"), on(60, "50"))
                // Replaced as a whole: one day stays with another amount, one goes, one comes.
                set(id, on(30, "40"), on(45, "41"), on(90, "39"))
                assertEquals("30:40.00 45:41.00 90:39.00", schedule(s.invoices.getRequired(id)))
                assertEquals(today.plusDays(90), s.invoices.getRequired(id).dueDate)
                assertEquals(3, stored(id))

                val sum = assertFailsWith<ValidationException> { s.invoices.confirm(id) { } }
                assertEquals(
                    "Invoicing.Invoice.InstalmentsDoNotAddUp",
                    sum.items
                        .single()
                        .code.value,
                )
                set(id, on(30, "40.34"), on(45, "40.33"), on(90, "40.33"))
                s.invoices.confirm(id) { }
                assertFailsWith<ModuleException> { set(id) }

                // Before the first date nothing is overdue; after it what is not covered is.
                s.payments.update(id, "partlyPaid", money("40.34"), 1)
                val invoice = s.invoices.getRequired(id)
                for (days in listOf(0L, 30, 31, 45, 46, 90, 91, 200)) {
                    val day = today.plusDays(days)
                    val listed = s.invoices.list(10, null, filter().copy(overdueOn = day)).items
                    assertEquals(invoice.isOverdue(day), listed.size == 1, "day $days")
                    assertEquals(days >= 46, invoice.isOverdue(day), "day $days")
                }
                val day = today.plusDays(46)
                assertEquals(money("40.33") to today.plusDays(90), invoice.amountDue(day) to invoice.nextDueDate(day))
                assertEquals(
                    listOf(30L to "40.34", 45L to "40.33", 90L to "40.33").map { (d, a) ->
                        InvoiceInstalmentInfo(today.plusDays(d), money(a))
                    },
                    s.invoices.get(id)?.instalments,
                )
                assertEquals(
                    3,
                    s.invoices
                        .list(10, null, filter())
                        .items
                        .single()
                        .instalments.size,
                )

                // A duplicate has the same amounts, the days moved with the issue date; deleting it deletes them.
                val copy = s.invoices.duplicate(id)
                assertEquals("30:40.34 45:40.33 90:40.33", schedule(s.invoices.getRequired(copy.id)))
                assertEquals(copy.issueDate.plusDays(90), copy.dueDate)
                assertEquals(3, stored(copy.id))
                s.invoices.deleteDraft(copy.id) { }
                assertEquals(0, stored(copy.id))
                assertEquals(3, stored(id))

                // One instalment per invoice and day, whatever writes it.
                assertFailsWith<DataAccessException> {
                    jdbc.update(
                        "insert into invoicing_invoice_instalment (id, tenant_id, invoice_id, due_date, amount) values (?, ?, ?, ?, 1)",
                        InvoicingDatabase.bind(UUID.randomUUID()),
                        InvoicingDatabase.bind(tenant),
                        InvoicingDatabase.bind(id),
                        java.sql.Date.valueOf(today.plusDays(30)),
                    )
                }
            }

        @Test
        @Trait("requirement", "IP1")
        fun `of two writers of the instalments of one draft the schedule is that of one of them, whole`() {
            val id = inTenant { draft("100").id }
            val version = inTenant { s.invoices.getRequired(id).version }
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val schedules = listOf(listOf(on(10, "60"), on(20, "61")), listOf(on(10, "70"), on(30, "51")))
            val results =
                try {
                    pool
                        .invokeAll(
                            schedules.map { wanted ->
                                Callable {
                                    inTenant {
                                        var first = true
                                        runCatching {
                                            s.invoices.setInstalments(id, wanted) {
                                                // Both have read the draft before either writes.
                                                if (first) {
                                                    first = false
                                                    barrier.await(10, TimeUnit.SECONDS)
                                                }
                                                check(it.version == version) { "stale" }
                                            }
                                        }
                                    }
                                }
                            },
                            60,
                            TimeUnit.SECONDS,
                        ).map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertEquals(1, results.count { it.isSuccess }, "${results.map { it.exceptionOrNull() }}")
            inTenant {
                val left = schedule(s.invoices.getRequired(id))
                assertEquals(if (results.first().isSuccess) "10:60.00 20:61.00" else "10:70.00 30:51.00", left)
            }
        }
    }
