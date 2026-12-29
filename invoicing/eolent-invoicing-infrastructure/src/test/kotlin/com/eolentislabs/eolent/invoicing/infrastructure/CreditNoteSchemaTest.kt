package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The shape of a credit note that the database keeps, and the series of a seller (hub docs/erd/invoicing.md). */
@SpringBootTest(classes = [InvoicingTestApp::class])
class CreditNoteSchemaTest
    @Autowired
    constructor(
        private val stores: InvoicingStores,
        private val unit: UnitOfWork,
        private val ids: IdGenerator,
        sequences: SequenceAdmin,
        private val jdbc: JdbcTemplate,
    ) {
        private val companies = FakeCompanies()
        private val s = InvoicingServices(stores, unit, ids, sequences, companies)
        private val tenant = UUID.randomUUID()

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant) { block() }

        private fun seller(): Seller {
            val seller = s.sellers.create(CreateSeller(companies.put("Seller ${UUID.randomUUID()}"), "CZK", "CZK", 14))
            return s.sellers.addSeries(seller.id, CreateSeries("{yyyy}{counter:0000}", 1)) { }
        }

        private fun series(
            seller: UUID,
            format: String,
            type: String?,
        ) = s.sellers.addSeries(seller, CreateSeries(format, 1, type)) { }

        private fun codes(block: () -> Unit) = assertFailsWith<ValidationException> { block() }.items.map { it.code.value }

        @Test
        @Trait("requirement", "N1")
        fun `the credit note series lives beside the invoice series and no format is used twice`() =
            inTenant {
                val id = seller().id
                val added = series(id, "CN{yyyy}{counter:000}", DocumentTypes.CREDIT_NOTE)
                assertEquals("{yyyy}{counter:0000}", added.activeInvoiceSeries!!.format)
                assertEquals("CN{yyyy}{counter:000}", added.activeCreditNoteSeries!!.format)

                for ((format, type) in listOf(
                    "{yyyy}{counter:0000}" to DocumentTypes.CREDIT_NOTE,
                    "CN{yyyy}{counter:000}" to null,
                    "CN{yyyy}{counter:000}" to DocumentTypes.CREDIT_NOTE,
                )) {
                    assertEquals(listOf("Invoicing.Series.FormatUsed"), codes { series(id, format, type) })
                }
                assertFailsWith<ValidationException> { series(id, "D{counter:000}", "debitNote") }

                // A new credit note series retires only the credit note series.
                series(id, "D{counter:000}", DocumentTypes.CREDIT_NOTE)
                val read = s.sellers.getRequired(id)
                assertEquals("D{counter:000}", read.activeCreditNoteSeries!!.format)
                assertEquals("{yyyy}{counter:0000}", read.activeInvoiceSeries!!.format)
                assertEquals(2, read.series.count { it.isActive })
            }

        @Test
        @Trait("requirement", "N1,S1")
        fun `a seller with only a credit note series issues no invoice`() =
            inTenant {
                val created = s.sellers.create(CreateSeller(companies.put("Seller ${UUID.randomUUID()}"), "CZK", "CZK", 14))
                series(created.id, "CN{counter:000}", DocumentTypes.CREDIT_NOTE)
                assertEquals(
                    listOf("Invoicing.Invoice.SellerHasNoSeries"),
                    codes { s.invoices.create(CreateInvoice(created.id, companies.put("Customer"), LocalDate.of(2026, 3, 1))) },
                )
            }

        @Test
        @Trait("requirement", "N1")
        fun `a seller has one active series of each document type`() =
            inTenant {
                val id = seller().id
                series(id, "CN{counter:000}", DocumentTypes.CREDIT_NOTE)
                series(id, "CR{counter:000}", DocumentTypes.CREDIT_NOTE)
                val read = s.sellers.getRequired(id)
                assertEquals("{yyyy}{counter:0000}", read.activeInvoiceSeries!!.format)
                assertEquals("CR{counter:000}", read.activeCreditNoteSeries!!.format)
                assertFailsWith<RuntimeException> {
                    jdbc.update(
                        "insert into invoicing_number_series (id, tenant_id, seller_id, document_type, format, first_counter, " +
                            "status, active_marker, created_at) values (?, ?, ?, 'creditNote', 'X{counter:00}', 1, 'active', true, " +
                            "current_timestamp)",
                        InvoicingDatabase.bind(UUID.randomUUID()),
                        InvoicingDatabase.bind(tenant),
                        InvoicingDatabase.bind(id),
                    )
                }
                Unit
            }

        @Test
        @Trait("requirement", "CN1,CN7")
        fun `the database keeps the shape of a credit note and the invoice and line it corrects`() {
            val (invoice, rate) =
                inTenant {
                    val seller = seller()
                    val rate = s.rates.create(CreateTaxRate("VAT ${UUID.randomUUID()}", BigDecimal("21")))
                    val draft = s.invoices.create(CreateInvoice(seller.id, companies.put("Customer"), LocalDate.of(2026, 3, 1)))
                    s.invoices.addLine(draft.id, CreateLine(rate.id, "Work", BigDecimal.ONE, BigDecimal("100"))) { }
                    s.invoices.confirm(draft.id) { } to rate.id
                }

            fun note(
                corrects: UUID?,
                line: UUID? = null,
                type: String = DocumentTypes.CREDIT_NOTE,
            ): Invoice {
                val note = Invoice(ids.next(), Instant.now())
                note.documentType = type
                note.correctsInvoiceId = corrects
                note.sellerId = invoice.sellerId
                note.customerCompanyId = invoice.customerCompanyId
                note.currency = "CZK"
                note.issueDate = LocalDate.of(2026, 3, 2)
                note.taxPointDate = note.issueDate
                note.dueDate = note.issueDate
                note.version = "v"
                val back = InvoiceLine(ids.next(), note.id, Instant.now())
                back.position = 1
                back.narration = "Back"
                back.quantity = BigDecimal.ONE.negate()
                back.taxRateId = rate
                back.taxRatePercent = BigDecimal("21")
                back.lineTotal = BigDecimal.ONE.negate()
                back.correctsLineId = line
                note.lines += back
                return note
            }

            fun add(document: Invoice) = inTenant { unit.run { stores.invoices.add(document) } }

            for (refused in listOf(
                note(null),
                note(invoice.id, type = DocumentTypes.INVOICE),
                note(invoice.id, type = "debitNote"),
                note(UUID.randomUUID()),
                note(invoice.id, line = UUID.randomUUID()),
            )) {
                assertFailsWith<RuntimeException>(
                    "${refused.documentType} ${refused.correctsInvoiceId} ${refused.lines.single().correctsLineId}",
                ) {
                    add(refused)
                }
            }
            val draft = note(invoice.id, invoice.lines.single().id)
            add(draft)
            val credited =
                jdbc.queryForObject(
                    "select credited_total from invoicing_invoice where id = ?",
                    BigDecimal::class.java,
                    InvoicingDatabase.bind(invoice.id),
                )
            assertEquals(0, credited!!.signum())

            // What the credit notes took from an invoice is never above zero.
            for (column in listOf("credited_total", "credited_total_accounting")) {
                assertFailsWith<RuntimeException> {
                    jdbc.update("update invoicing_invoice set $column = 1 where id = ?", InvoicingDatabase.bind(invoice.id))
                }
            }

            // A confirmed credit note has a reason and a total below zero.
            for ((reason, total) in listOf(null to -1, "Returned" to 0, "Returned" to 1)) {
                assertFailsWith<RuntimeException> {
                    jdbc.update(
                        "update invoicing_invoice set status = 'confirmed', document_number = 'CN-1', confirmed_at = current_timestamp, " +
                            "snapshot = '{}', reason = ?, total_lines = $total, grand_total = $total, total_lines_accounting = $total, " +
                            "grand_total_accounting = $total where id = ?",
                        reason,
                        InvoicingDatabase.bind(draft.id),
                    )
                }
            }
            assertEquals(
                1,
                jdbc.update(
                    "update invoicing_invoice set status = 'confirmed', document_number = 'CN-1', confirmed_at = current_timestamp, " +
                        "snapshot = '{}', reason = 'Returned', total_lines = -1, grand_total = -1, total_lines_accounting = -1, " +
                        "grand_total_accounting = -1 where id = ?",
                    InvoicingDatabase.bind(draft.id),
                ),
            )
        }
    }
