package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreditNoteLineRequest
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.InvoicePaymentStateWriter
import com.eolentislabs.eolent.invoicing.application.PaymentStateGrant
import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentStates
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where credit notes meet the rest (PRD CN11, K1, K5) and the arithmetic end to end (CN5, CN6, CN9). */
class CreditNoteBoundaryTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : CreditNoteShop(stores, unit, ids, sequences, jdbc) {
        @Test
        @Trait("requirement", "CN11,I10,K1,K3")
        fun `no invoice operation or lookup knows a credit note and the other way round`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold()
                val before = events().size
                val note = credit(invoice, byLine(invoice, 1, "1"))
                assertTrue(events().drop(before).none { it.get("type").asString().startsWith("invoicing.invoice.") })

                assertFailsWith<NotFoundException> { s.invoices.getRequired(note.id) }
                assertFailsWith<NotFoundException> { s.creditNotes.getRequired(invoice.id) }
                val filter = InvoiceFilter()
                assertEquals(
                    listOf(invoice.id),
                    s.invoices
                        .list(10, null, filter)
                        .items
                        .map { it.id },
                )
                assertEquals(1, s.invoices.count(filter))
                val listed = s.creditNotes.list(10, null, filter).items
                assertEquals(listOf(note.id), listed.map { it.id })
                assertEquals(invoice.documentNumber, listed.single().correctedDocumentNumber)
                assertEquals(1, s.creditNotes.count(filter.copy(correctsInvoiceId = invoice.id)))
                assertEquals(0, s.creditNotes.count(filter.copy(correctsInvoiceId = UUID.randomUUID())))

                assertNull(s.invoices.get(note.id))
                assertEquals(listOf(invoice.id), s.invoices.getMany(listOf(invoice.id, note.id)).map { it.id })
                assertTrue(s.invoices.search("CN2026", 10).isEmpty())
                assertEquals(
                    listOf(invoice.id),
                    s.invoices.listByTaxPoint(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31), 10, null).map { it.id },
                )

                val writer = InvoicePaymentStateWriter(stores.invoices, unit, clock, PaymentStateGrant(true))
                assertFailsWith<NotFoundException> { writer.update(note.id, InvoicePaymentStates.PAID, BigDecimal.ONE, 1) }
                assertNull(note(note.id).paymentState)
            }

        @Test
        @Trait("requirement", "K5,CN7")
        fun `the events of a credit note are its own and the confirmed one carries the facts`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold("EUR", "25")
                val before = events().size
                val other = s.creditNotes.create(invoice.id, request()).id
                update(other, """{ "note": "x" }""")
                s.creditNotes.deleteDraft(other) { }
                val note = credit(invoice, byRate("21", "10"))

                val published = events().drop(before)
                assertEquals(
                    listOf("created", "updated", "deleted", "created", "confirmed").map { "invoicing.credit-note.$it" },
                    published.map { it.get("type").asString() },
                )
                val draft = published.first().get("data")
                assertEquals(other.toString(), draft.get("creditNoteId").asString())
                assertEquals(invoice.id.toString(), draft.get("correctedInvoiceId").asString())
                assertEquals(sellerId.toString(), draft.get("sellerId").asString())
                val data = published.last().get("data")
                assertEquals(
                    listOf(
                        "accountingCurrency",
                        "accountingGrandTotal",
                        "confirmedAt",
                        "conversionRate",
                        "correctedDocumentNumber",
                        "correctedInvoiceId",
                        "creditNoteId",
                        "currency",
                        "customerCompanyId",
                        "documentNumber",
                        "grandTotal",
                        "sellerId",
                        "taxPointDate",
                    ),
                    data.propertyNames().sorted(),
                )
                assertEquals(note.id.toString(), data.get("creditNoteId").asString())
                assertEquals(invoice.documentNumber, data.get("correctedDocumentNumber").asString())
                assertEquals(note.documentNumber, data.get("documentNumber").asString())
                assertEquals("2026-11-24", data.get("taxPointDate").asString())
                same("-12.1", data.get("grandTotal").decimalValue())
                assertEquals("EUR", data.get("currency").asString())
                assertEquals("CZK", data.get("accountingCurrency").asString())
                same("25", data.get("conversionRate").decimalValue())
                same("-302.5", data.get("accountingGrandTotal").decimalValue())
            }

        @Test
        @Trait("requirement", "CN5,CN6,CN9")
        fun `through the use cases an invoice credited in parts and then in full nets to zero in both currencies`(): Unit =
            inTenant {
                creditSeries()
                repeat(100) { seed ->
                    val random = Random(seed)
                    val id = draft("EUR", BigDecimal.valueOf(random.nextLong(1, 40_000_000), 6))
                    random.addLines(id)
                    val invoice = s.invoices.confirm(id) { }
                    if (invoice.grandTotal!!.signum() > 0) assertNetsToZero(seed, id, random.creditParts(invoice))
                }
            }

        private fun Random.addLines(invoice: UUID) {
            repeat(nextInt(1, 6)) {
                val rate = if (nextInt(2) == 0) standard else reduced
                s.invoices.addLine(
                    invoice,
                    CreateLine(rate, "Item", BigDecimal.valueOf(nextLong(1, 50_000), 3), BigDecimal.valueOf(nextLong(1, 10_000), 2)),
                ) { }
            }
        }

        // Some parts, then everything that remains.
        private fun Random.creditParts(invoice: Invoice): List<Invoice> {
            val credited = mutableListOf<Invoice>()
            repeat(6) {
                val source = invoice.lines[nextInt(invoice.lines.size)]
                val line =
                    if (nextInt(2) == 0) {
                        val part = source.quantity.multiply(BigDecimal.valueOf(nextLong(1, 60), 2))
                        CreditNoteLineRequest(source.id, part.setScale(4, RoundingMode.HALF_EVEN))
                    } else {
                        val cents = nextLong(1, source.lineTotal.movePointRight(2).toLong() + 2)
                        CreditNoteLineRequest(
                            ratePercent = source.taxRatePercent,
                            narration = "Rebate",
                            amount = BigDecimal.valueOf(cents, 2),
                        )
                    }
                // More than remains, or so little that it credits nothing: refused, and nothing is confirmed.
                runCatching { credit(invoice, line) }
                    .onSuccess { credited += it }
                    .onFailure { if (it !is ValidationException) throw it }
            }
            // The rest; refused when nothing remains.
            runCatching { credit(invoice) }
                .onSuccess { credited += it }
                .onFailure { if (it !is ValidationException) throw it }
            return credited
        }

        private fun assertNetsToZero(
            seed: Int,
            id: UUID,
            credited: List<Invoice>,
        ) {
            val invoice = invoice(id)
            (invoice.vatRows + credited.flatMap { note(it.id).vatRows }).groupBy { it.ratePercent.toInt() }.forEach { (rate, rows) ->
                listOf(rows.map { it.base }, rows.map { it.vat }, rows.map { it.baseAccounting }, rows.map { it.vatAccounting })
                    .forEach { values -> same("0", values.fold(BigDecimal.ZERO) { a, b -> a.add(b) }) }
                assertTrue(rate > 0, "seed $seed")
            }

            fun total(of: (Invoice) -> BigDecimal?) = credited.fold(BigDecimal.ZERO) { a, note -> a.add(of(note)) }.negate()

            val message = "seed $seed"
            assertEquals(0, invoice.totalLines!!.compareTo(total { it.totalLines }), message)
            assertEquals(0, invoice.grandTotal!!.compareTo(total { it.grandTotal }), message)
            assertEquals(0, invoice.totalLinesAccounting!!.compareTo(total { it.totalLinesAccounting }), message)
            assertEquals(0, invoice.grandTotalAccounting!!.compareTo(total { it.grandTotalAccounting }), message)
            assertEquals(invoice.grandTotal!!.negate(), invoice.creditedTotal, message)
            assertEquals(invoice.grandTotalAccounting!!.negate(), invoice.creditedTotalAccounting, message)
        }

        @Test
        @Trait("requirement", "CN9,K1")
        fun `the invoice lookup says what was credited against an invoice`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold("EUR", "25")
                val before = s.invoices.get(invoice.id)!!
                same("0", before.creditedTotal)
                same("0", before.creditedTotalAccounting)
                val draft = s.creditNotes.create(invoice.id, request(listOf(byRate("21", "10"))))
                same("0", s.invoices.get(invoice.id)!!.creditedTotal)
                s.creditNotes.confirm(draft.id) { }
                val after = s.invoices.get(invoice.id)!!
                same("-12.1", after.creditedTotal)
                same("-302.5", after.creditedTotalAccounting)
                assertEquals(before.grandTotal, after.grandTotal)
            }

        @Test
        @Trait("requirement", "K5,CN8")
        fun `the credit note lookup returns confirmed credit notes with their signed figures`(): Unit =
            inTenant {
                creditSeries()
                val lookup = s.creditNotes
                val invoice = sold("EUR", "25")
                val note = note(credit(invoice, byRate("21", "10")).id)
                val draft = s.creditNotes.create(invoice.id, request())

                val found = lookup.get(note.id)!!
                assertEquals(note.id, found.id)
                assertEquals("CN2026001", found.documentNumber)
                assertEquals(invoice.id, found.correctedInvoiceId)
                assertEquals(invoice.documentNumber, found.correctedDocumentNumber)
                assertEquals("Goods returned", found.reason)
                assertEquals(invoice.sellerId, found.sellerId)
                assertEquals(invoice.customerCompanyId, found.customerCompanyId)
                assertEquals("EUR", found.currency)
                assertEquals("CZK", found.accountingCurrency)
                same("25", found.conversionRate)
                assertEquals(note.issueDate, found.issueDate)
                assertEquals(note.taxPointDate, found.taxPointDate)
                assertTrue(!found.isReverseCharge)
                same("-10", found.totalLines)
                same("-12.1", found.grandTotal)
                same("-250", found.totalLinesAccounting)
                same("-302.5", found.grandTotalAccounting)
                val row = found.vatRows.single()
                same("-10", row.base)
                same("-2.1", row.vat)
                same("-52.5", row.vatAccounting)
                same("-302.5", row.totalAccounting)
                assertEquals(note.snapshot, found.snapshot)

                assertNull(lookup.get(draft.id))
                assertNull(lookup.get(invoice.id))
                assertEquals(listOf(note.id), lookup.getMany(listOf(note.id, draft.id, invoice.id)).map { it.id })
                assertEquals(listOf(note.id), lookup.search("CN2026", 10).map { it.id })
                assertTrue(lookup.search(invoice.documentNumber!!, 10).isEmpty())
                assertEquals(listOf(note.id), lookup.listByTaxPoint(DAY, DAY, 10, null).map { it.id })
                assertTrue(lookup.listByTaxPoint(DAY, DAY, 10, note.id).isEmpty())
                assertEquals(listOf(note.id), lookup.listByInvoice(invoice.id).map { it.id })
                assertTrue(lookup.listByInvoice(note.id).isEmpty())
                assertFailsWith<IllegalArgumentException> { lookup.search("x", 201) }
                assertFailsWith<IllegalArgumentException> { lookup.listByTaxPoint(DAY, DAY.minusDays(1), 10, null) }
            }
    }
