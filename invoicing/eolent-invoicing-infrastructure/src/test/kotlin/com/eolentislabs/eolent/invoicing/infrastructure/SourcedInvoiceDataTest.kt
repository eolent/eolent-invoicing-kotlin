package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.SourcedInvoiceGrant
import com.eolentislabs.eolent.invoicing.application.SourcedInvoiceService
import com.eolentislabs.eolent.invoicing.contracts.InvoiceSource
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoiceLine
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** PRD O1 to O6 on a real database: the draft another module asks for in its own unit of work. */
class SourcedInvoiceDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : RulesDataShop(stores, unit, ids, sequences, jdbc) {
        private fun count(sql: String) = jdbc.queryForObject(sql, Int::class.java, InvoicingDatabase.bind(tenant))!!

        private fun rows() =
            Triple(
                count("select count(*) from invoicing_invoice where tenant_id = ?"),
                count("select count(*) from invoicing_invoice_line where tenant_id = ?"),
                events().count { it.get("type").asString() == "invoicing.invoice.created" },
            )

        @Test
        @Trait("requirement", "O1")
        fun `without the grant of the host nothing is created but a source can be looked up`(): Unit =
            inTenant {
                val refusing = SourcedInvoiceService(s.invoices, stores.invoices, clock, SourcedInvoiceGrant(false))
                assertFailsWith<IllegalStateException> { unit.run { refusing.createDraft(order("1"), it) } }
                assertEquals(Triple(0, 0, 0), rows())
                assertNull(refusing.findBySource("Sales", "order", "1"))
            }

        @Test
        @Trait("requirement", "O1,O3")
        fun `a draft for a source takes today's date, the term and no number`(): Unit =
            inTenant {
                val created = create(order("1").copy(issueDate = null))
                val invoice = s.invoices.getRequired(created.id)
                assertEquals("draft" to null, created.status to created.documentNumber)
                assertEquals(today to today.plusDays(14), invoice.issueDate to invoice.dueDate)
                assertEquals(Triple(1, 1, 1), rows())
            }

        @Test
        @Trait("requirement", "O1")
        fun `a source has its three parts within their lengths`(): Unit =
            inTenant {
                val cases =
                    listOf(
                        InvoiceSource("", "order", "1", "") to "/source/module",
                        InvoiceSource("Sales", " ", "1") to "/source/type",
                        InvoiceSource("Sales", "order", "") to "/source/id",
                        InvoiceSource("Sales", "order", "1", "x".repeat(256)) to "/source/label",
                        InvoiceSource("m".repeat(101), "order", "1") to "/source/module",
                    )
                for ((source, pointer) in cases) {
                    val error = assertFailsWith<ValidationException> { create(order("1").copy(source = source)) }
                    assertEquals(
                        listOf(pointer),
                        error.items.map { (it.location as com.eolentislabs.eolent.kernel.errors.ProblemLocation.Pointer).pointer },
                    )
                }
                assertEquals(Triple(0, 0, 0), rows())
            }

        @Test
        @Trait("requirement", "DC6")
        fun `a line from another module may carry a line discount`(): Unit =
            inTenant {
                val line = SourcedInvoiceLine("Goods", BigDecimal("3"), standard, BigDecimal("33.33"), discountPercent = BigDecimal("10"))
                val invoice = s.invoices.getRequired(create(order("1", line)).id)
                assertEquals(money("89.99"), invoice.lines.single().lineTotal)
                assertEquals(0, BigDecimal.TEN.compareTo(invoice.lines.single().discountPercent))
            }

        @Test
        @Trait("requirement", "O1,O2,O5,O6")
        fun `a source has one invoice and is free again when its draft is deleted`(): Unit =
            inTenant {
                val first = create(order("A-1"))
                assertEquals(Triple(1, 1, 1), rows())

                // A repeat changes and publishes nothing, whatever it says.
                assertEquals(first, create(order("A-1", seller = UUID.randomUUID())))
                assertEquals(Triple(1, 1, 1), rows())

                // The identifier is exact: another case is another source, also where the database compares text without case.
                assertNotEquals(first.id, create(order("a-1")).id)

                val draft = s.invoices.getRequired(first.id)
                assertEquals(
                    listOf("Sales", "order", "A-1", "SO-A-1"),
                    listOf(draft.sourceModule, draft.sourceType, draft.sourceId, draft.sourceLabel),
                )
                s.invoices.confirm(first.id) { }

                val found = assertNotNull(s.sourced.findBySource("Sales", "order", "A-1"))
                assertEquals(first.id to "confirmed", found.id to found.status)
                assertNotNull(found.documentNumber)
                assertNull(s.sourced.findBySource("Sales", "order", "A-2"))
                assertEquals(InvoiceSource("Sales", "order", "A-1", "SO-A-1"), s.invoices.get(first.id)?.source)
                val copy = s.invoices.duplicate(first.id)
                assertNull(copy.sourceId)
                assertNull(copy.sourceKey)

                // Another tenant knows nothing of it.
                TenantContext.inTenant(UUID.randomUUID()) { assertNull(s.sourced.findBySource("Sales", "order", "A-1")) }

                val second = create(order("B-1"))
                s.invoices.deleteDraft(second.id) { }
                assertNotEquals(second.id, create(order("B-1")).id)
            }

        @Test
        @Trait("requirement", "O2,O3")
        fun `the draft is saved with the caller or not at all`(): Unit =
            inTenant {
                // Asked twice in one unit of work there is one draft, and the failure of the caller takes it along.
                assertFailsWith<IllegalArgumentException> {
                    unit.run {
                        val created = s.sourced.createDraft(order("1"), it)
                        assertEquals(created, s.sourced.createDraft(order("1"), it))
                        throw IllegalArgumentException("The caller's own change failed.")
                    }
                }
                assertEquals(Triple(0, 0, 0), rows())

                // A refusal leaves nothing behind, even when the caller commits.
                val good = SourcedInvoiceLine("Goods", BigDecimal.ONE, standard, BigDecimal.TEN)
                val bad = order("1", good, good.copy(taxRateId = UUID.randomUUID()))
                unit.run { outbox ->
                    refused("Invoicing.Line.TaxRateNotFound", "/lines/1/taxRateId") { s.sourced.createDraft(bad, outbox) }
                }
                assertEquals(Triple(0, 0, 0), rows())
            }

        @Test
        @Trait("requirement", "O2,O3")
        fun `of two callers at once one saves and the other finds its invoice when it repeats`() {
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val results =
                try {
                    pool
                        .invokeAll(
                            List(2) {
                                java.util.concurrent.Callable {
                                    inTenant {
                                        runCatching {
                                            unit.run { outbox ->
                                                val created = s.sourced.createDraft(order("1"), outbox)
                                                // Both have checked and neither has committed.
                                                barrier.await(10, TimeUnit.SECONDS)
                                                created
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
            val winner = results.single { it.isSuccess }.getOrThrow()
            val lost = results.single { it.isFailure }.exceptionOrNull()
            assertEquals(UniqueViolationException::class, lost!!::class, "$lost")
            inTenant {
                assertEquals(winner.id, create(order("1")).id)
                assertEquals(Triple(1, 1, 1), rows())
            }
        }

        @Test
        @Trait("requirement", "O4")
        fun `a price is never silently replaced and an agreed price is kept until a user changes it`(): Unit =
            inTenant {
                val piece = s.catalog.createUnit("piece")
                val product = s.catalog.createProduct("Widget", "W-1", piece.id).id
                val group = s.catalog.createGroup("Retail")
                s.catalog.setSettings(customer, group.id, null)
                val list = s.catalog.createPriceList("General", group.id, null, null)
                s.catalog.createPrice(list.id, product, "CZK", BigDecimal("80"))

                fun line(
                    price: String? = null,
                    total: String? = null,
                    of: UUID? = product,
                    agreed: Boolean = false,
                ) = SourcedInvoiceLine(
                    "W",
                    BigDecimal("3"),
                    standard,
                    price?.let(::BigDecimal),
                    total?.let(::BigDecimal),
                    of,
                    agreed,
                )

                refused("Invoicing.Line.PriceDiffers", "/lines/0/unitPrice") { create(order("P", line("75"))) }
                refused("Invoicing.Line.PriceDiffers", "/lines/0/lineTotal") { create(order("P", line(total = "200"))) }
                refused("Invoicing.Line.PriceRequired", "/lines/0/unitPrice") {
                    create(order("P", line(total = "240", agreed = true)))
                }
                refused("Invoicing.Line.PriceRequired", "/lines/0/unitPrice") { create(order("P", line(of = null))) }

                val listed =
                    s.invoices
                        .getRequired(create(order("L", line())).id)
                        .lines
                        .single()
                assertEquals(Triple(money("80"), money("240"), false), Triple(listed.unitPrice, listed.lineTotal, listed.agreedPrice))

                val agreed = create(order("G", line("75", agreed = true))).id

                fun first(id: UUID) =
                    s.invoices
                        .getRequired(id)
                        .lines
                        .single()

                fun shown(id: UUID) = first(id).let { Triple(it.unitPrice, it.lineTotal, it.agreedPrice) }
                assertEquals(Triple(money("75"), money("225"), true), shown(agreed))
                val currency =
                    assertFailsWith<ValidationException> {
                        s.invoices.update(agreed, patch("""{"currency":"EUR","conversionRate":25}""")) { }
                    }
                assertEquals(
                    "Invoicing.Line.PriceRequired",
                    currency.items
                        .single()
                        .code.value,
                )

                // Neither a new tax point date nor another quantity asks the price list.
                s.invoices.update(agreed, patch("""{"taxPointDate":"2026-11-01"}""")) { }
                s.invoices.updateLine(agreed, first(agreed).id, patch("""{"quantity":4}""")) { }
                assertEquals(Triple(money("75"), money("300"), true), shown(agreed))

                // Confirming does not refuse an agreed price that differs from the list.
                assertEquals(money("363"), s.invoices.confirm(agreed) { }.grandTotal)

                val changed = create(order("C", line("75", agreed = true))).id
                s.invoices.updateLine(changed, first(changed).id, patch("""{"unitPrice":70}""")) { }
                assertEquals(Triple(money("80"), money("240"), false), shown(changed))

                val copy =
                    s.invoices
                        .duplicate(agreed)
                        .lines
                        .single()
                assertEquals(money("80") to false, copy.unitPrice to copy.agreedPrice)
            }
    }
