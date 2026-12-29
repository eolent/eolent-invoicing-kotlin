package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateBankAccount
import com.eolentislabs.eolent.invoicing.application.CreateCreditNote
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.CreditNoteLineRequest
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The use cases of credit notes (PRD CN1 to CN10) on the real stores. */
class CreditNoteServiceTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : CreditNoteShop(stores, unit, ids, sequences, jdbc) {
        @Test
        @Trait("requirement", "CN1,CN2")
        fun `a draft credit note repeats the invoice and is dated today with the tax point date of the user`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold("EUR", "24.335")
                val id = s.creditNotes.create(invoice.id, CreateCreditNote(LocalDate.of(2026, 11, 20), note = " sorry ")).id
                val note = note(id)

                assertEquals(DocumentTypes.CREDIT_NOTE, note.documentType)
                assertEquals(InvoiceStatuses.DRAFT, note.status)
                assertEquals(invoice.id, note.correctsInvoiceId)
                assertEquals(invoice.documentNumber, note.correctedDocumentNumber)
                assertEquals(DAY, note.issueDate)
                assertEquals(LocalDate.of(2026, 11, 20), note.taxPointDate)
                assertEquals("sorry", note.note)
                assertEquals(invoice.sellerId, note.sellerId)
                assertEquals(invoice.customerCompanyId, note.customerCompanyId)
                assertEquals("EUR", note.currency)
                same("24.335", note.conversionRate)
                assertEquals("CZK", note.accountingCurrency)
                assertEquals(invoice.printLanguage, note.printLanguage)
                assertEquals(invoice.paymentMethod, note.paymentMethod)
                assertEquals(0, note.paymentTermDays)
                assertNull(note.bankAccountId)
                assertTrue(!note.paidAtConfirmation)
                assertNull(note.documentNumber)
                assertNull(note.grandTotal)
                assertNull(note.reason)

                assertEquals(
                    "Invoicing.CreditNote.IssueDateBeforeInvoice",
                    refused { s.creditNotes.create(invoice.id, CreateCreditNote(DAY, issueDate = DAY.minusDays(1))) },
                )
                assertFailsWith<ValidationException> { s.creditNotes.create(invoice.id, CreateCreditNote(null)) }
            }

        @Test
        @Trait("requirement", "CN2,I3b")
        fun `only a confirmed invoice with a total above zero can be credited`(): Unit =
            inTenant {
                creditSeries()
                assertEquals("Invoicing.CreditNote.InvoiceNotConfirmed", conflict { s.creditNotes.create(draft(), request()) })

                val free = draft().also { typed(it, standard, "0") }
                s.invoices.confirm(free) { }
                assertEquals("Invoicing.CreditNote.InvoiceNotCreditable", conflict { s.creditNotes.create(free, request()) })

                // A negative invoice issued before the rule: read as it was, and not creditable.
                val old = sold()
                jdbc.update(
                    "update invoicing_invoice set total_lines = -100, grand_total = -121 where id = ?",
                    InvoicingDatabase.bind(old.id),
                )
                same("-121", invoice(old.id).grandTotal)
                assertEquals("Invoicing.CreditNote.InvoiceNotCreditable", conflict { s.creditNotes.create(old.id, request()) })

                assertFailsWith<NotFoundException> { s.creditNotes.create(UUID.randomUUID(), request()) }
                val note = credit(sold())
                assertFailsWith<NotFoundException> { s.creditNotes.create(note.id, request()) }
            }

        @Test
        @Trait("requirement", "CN2")
        fun `no tax rate of today is read and an invoice without a known accounting currency is not credited`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold()
                val older = sold()
                jdbc.update(
                    "update invoicing_tax_rate set status = 'deactivated', rate_percent = 30, valid_to = ? where id in (?, ?)",
                    DAY.minusDays(30),
                    InvoicingDatabase.bind(standard),
                    InvoicingDatabase.bind(reduced),
                )
                val note = credit(invoice)
                assertEquals(listOf(number("12.00"), number("21.00")), note.vatRows.map { it.ratePercent.setScale(2) }.sorted())
                same("-132.2", note.grandTotal)

                // A row from before the invoice kept its accounting currency takes the seller's.
                jdbc.update("update invoicing_invoice set accounting_currency = null where id = ?", InvoicingDatabase.bind(older.id))
                val draft = s.creditNotes.create(older.id, request())
                assertEquals("CZK", draft.accountingCurrency)

                // Its rate says it was converted to another currency than the seller's of today, which is its own.
                jdbc.update("update invoicing_invoice set conversion_rate = 24 where id = ?", InvoicingDatabase.bind(older.id))
                assertEquals("Invoicing.CreditNote.AccountingCurrencyUnknown", conflict { s.creditNotes.create(older.id, request()) })
            }

        @Test
        @Trait("requirement", "CN3")
        fun `a line is credited by line or by rate and a draft without lines takes all that remains`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold()
                val all = s.creditNotes.create(invoice.id, request())
                val taken = all.lines.sortedBy { it.position }
                assertEquals(invoice.lines.sortedBy { it.position }.map { it.id }, taken.map { it.correctsLineId })
                assertEquals(listOf("-2", "-1"), taken.map { it.quantity.stripTrailingZeros().toPlainString() })
                assertEquals(listOf("-100", "-10"), taken.map { it.lineTotal.stripTrailingZeros().toPlainString() })

                val mixed =
                    s.creditNotes.create(
                        invoice.id,
                        request(listOf(byLine(invoice, 1, "0.5"), byRate("12", "4"), byLine(invoice, 1))),
                    )
                val lines = mixed.lines.sortedBy { it.position }
                assertEquals(listOf("-0.5", "-1", "-1.5"), lines.map { it.quantity.stripTrailingZeros().toPlainString() })
                assertEquals(listOf("-25", "-4", "-75"), lines.map { it.lineTotal.stripTrailingZeros().toPlainString() })
                assertEquals(listOf("50", null, "50"), lines.map { it.unitPrice?.stripTrailingZeros()?.toPlainString() })
                assertEquals(listOf("Goods", "Rebate", "Goods"), lines.map { it.narration })
                assertEquals(listOf(1, 2, 3), lines.map { it.position })

                for (
                (line, code) in
                listOf(
                    byLine(invoice, 1, "3") to "LineExceeded",
                    byLine(invoice, 1, "-1") to "LineExceeded",
                    byLine(invoice, 2, "0.5") to "TypedLineOnlyWhole",
                    CreditNoteLineRequest(UUID.randomUUID()) to "LineNotOnInvoice",
                    byRate("15", "1") to "RateNotOnInvoice",
                    byRate("21", "100.01") to "RateExceeded",
                )
                ) {
                    assertEquals("Invoicing.CreditNote.$code", refused { s.creditNotes.create(invoice.id, request(listOf(line))) })
                }

                // Neither form is mixed with the other, and the client gives positive amounts.
                val first = invoice.lines.first().id
                val one = BigDecimal.ONE
                val rate = number("21")
                listOf(
                    CreditNoteLineRequest(first, amount = one),
                    CreditNoteLineRequest(first, BigDecimal.ZERO),
                    CreditNoteLineRequest(first, number("0.00001")),
                    CreditNoteLineRequest(first, ratePercent = rate),
                    CreditNoteLineRequest(),
                    CreditNoteLineRequest(ratePercent = rate, narration = "x"),
                    CreditNoteLineRequest(ratePercent = rate, amount = one),
                    byRate("21", "-1"),
                    byRate("21", "0"),
                    byRate("21", "0.001"),
                    CreditNoteLineRequest(ratePercent = rate, narration = "x", amount = one, quantity = one),
                ).forEach { line ->
                    assertFailsWith<ValidationException>("$line") { s.creditNotes.create(invoice.id, request(listOf(line))) }
                }
            }

        @Test
        @Trait("requirement", "CN4")
        fun `an erased customer and an erased and deactivated seller do not stop a credit note`(): Unit =
            inTenant {
                creditSeries()
                val account =
                    s.sellers
                        .addBankAccount(sellerId, CreateBankAccount("Main", "CZ6508000000192000145399", null, null, false)) { }
                        .bankAccounts
                        .single()
                        .id
                val invoice = sold(bankAccountId = account)
                val snapshot = mapper.readTree(invoice.snapshot)
                assertTrue(!snapshot.get("bank").isNull)

                // Nothing is read from Parties: not even that the companies are there.
                companies.clear()
                jdbc.update("update invoicing_seller set status = 'deactivated' where id = ?", InvoicingDatabase.bind(sellerId))

                val note = credit(invoice)
                val taken = mapper.readTree(note.snapshot)
                assertEquals(snapshot.get("seller"), taken.get("seller"))
                assertEquals(snapshot.get("customer"), taken.get("customer"))
                assertTrue(taken.get("bank").isNull)
                assertEquals(invoice.snapshotSource, note.snapshotSource)
                assertNull(note.bankAccountId)
            }

        @Test
        @Trait("requirement", "CN5")
        fun `more than was invoiced is refused when a draft is saved and again when it is confirmed`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold()

                // Two drafts of the whole invoice: a draft reserves nothing.
                val first = s.creditNotes.create(invoice.id, request(listOf(byLine(invoice, 1), byLine(invoice, 2))))
                val second = s.creditNotes.create(invoice.id, request(listOf(byRate("21", "0.01"))))
                s.creditNotes.confirm(first.id) { }

                assertEquals("Invoicing.CreditNote.RateExceeded", refused { s.creditNotes.confirm(second.id) { } })
                assertTrue(note(second.id).isDraft)
                assertNull(note(second.id).documentNumber)
                assertEquals(
                    "Invoicing.CreditNote.RateExceeded",
                    refused { s.creditNotes.create(invoice.id, request(listOf(byRate("21", "0.01")))) },
                )
                same("-132.2", invoice(invoice.id).creditedTotal)

                // Nothing remains: a draft without lines has none, and is not confirmed.
                val empty = s.creditNotes.create(invoice.id, request())
                assertTrue(empty.lines.isEmpty())
                assertEquals("Invoicing.CreditNote.NoLines", refused { s.creditNotes.confirm(empty.id) { } })
            }

        @Test
        @Trait("requirement", "CN7,CN8,CN9,N2")
        fun `confirming takes a number of the credit note series and lowers what the invoice charged`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold("EUR", "24.335")
                same("0", invoice.creditedTotal)
                same("0", invoice.creditedTotalAccounting)
                val note = note(credit(invoice, byLine(invoice, 1, "1")).id)

                assertEquals(InvoiceStatuses.CONFIRMED, note.status)
                assertEquals("CN2026001", note.documentNumber)
                assertEquals(DAY, note.issueDate)
                assertNotNull(note.confirmedAt)
                same("-50", note.totalLines)
                same("-60.5", note.grandTotal)
                same("-1216.75", note.totalLinesAccounting)
                val row = note.vatRows.single()
                same("21", row.ratePercent)
                same("-50", row.base)
                same("-10.5", row.vat)
                same("-60.5", row.total)
                same("-1216.75", row.baseAccounting)
                same("-255.52", row.vatAccounting)
                same("-1472.27", row.totalAccounting)
                same("-60.5", invoice(invoice.id).creditedTotal)
                same("-1472.27", invoice(invoice.id).creditedTotalAccounting)

                assertEquals("CN2026002", credit(invoice).documentNumber)
                val read = invoice(invoice.id)
                assertEquals(read.grandTotal!!.negate(), read.creditedTotal)
                assertEquals(read.grandTotalAccounting!!.negate(), read.creditedTotalAccounting)
            }

        @Test
        @Trait("requirement", "CN7")
        fun `a credit note needs a line a reason something to credit and a series`(): Unit =
            inTenant {
                val invoice = sold()
                val id = s.creditNotes.create(invoice.id, request(reason = null)).id
                assertEquals("Invoicing.CreditNote.ReasonRequired", refused { s.creditNotes.confirm(id) { } })
                update(id, """{ "reason": "Wrong quantity" }""")
                assertEquals("Invoicing.CreditNote.SellerHasNoCreditNoteSeries", refused { s.creditNotes.confirm(id) { } })
                s.sellers.addSeries(sellerId, CreateSeries("CN{counter:00}", 1, DocumentTypes.CREDIT_NOTE)) { }

                update(id, """{ "lines": [] }""")
                assertEquals("Invoicing.CreditNote.NoLines", refused { s.creditNotes.confirm(id) { } })
                val long = "x".repeat(1001)
                assertFailsWith<ValidationException> { s.creditNotes.create(invoice.id, request(reason = long)) }
                assertFailsWith<ValidationException> { update(id, """{ "reason": "$long" }""") }

                // A part so small that it rounds to nothing credits nothing.
                val cheap = draft().also { goods(it, standard, "100", "0.01") }
                val sold = s.invoices.confirm(cheap) { }
                val nothing = s.creditNotes.create(cheap, request(listOf(byLine(sold, 1, "0.4"))))
                assertEquals("Invoicing.CreditNote.NothingCredited", refused { s.creditNotes.confirm(nothing.id) { } })
                same("0", invoice(cheap).creditedTotal)
            }

        @Test
        @Trait("requirement", "CN10,I5")
        fun `a draft credit note is changed and deleted and a confirmed one is final`(): Unit =
            inTenant {
                creditSeries()
                val invoice = sold()
                val id = s.creditNotes.create(invoice.id, request()).id
                update(id, """{ "issueDate": "2026-11-30", "taxPointDate": "2026-11-26", "reason": " Damaged ", "note": "n" }""")
                val changed = note(id)
                assertEquals(LocalDate.of(2026, 11, 30), changed.issueDate)
                assertEquals(LocalDate.of(2026, 11, 30), changed.dueDate)
                assertEquals(LocalDate.of(2026, 11, 26), changed.taxPointDate)
                assertEquals("Damaged", changed.reason)
                assertEquals("n", changed.note)
                assertEquals(2, changed.lines.size)
                assertFailsWith<ValidationException> { update(id, """{ "taxPointDate": null }""") }
                assertEquals(
                    "Invoicing.CreditNote.IssueDateBeforeInvoice",
                    refused { update(id, """{ "issueDate": "2026-11-01" }""") },
                )

                // The lines are replaced as a whole; a set that breaks a rule changes nothing.
                assertFailsWith<ValidationException> { replaceLines(id, "21", "1000") }
                assertEquals(2, note(id).lines.size)
                replaceLines(id, "21", "1")
                same("-1", note(id).lines.single().lineTotal)
                same(
                    "-1.21",
                    s.creditNotes
                        .calculate(note(id))
                        .totals.grandTotal,
                )

                val other = s.creditNotes.create(invoice.id, request()).id
                s.creditNotes.deleteDraft(other) { }
                assertFailsWith<NotFoundException> { note(other) }

                s.creditNotes.confirm(id) { }
                listOf<() -> Unit>(
                    { update(id, """{ "note": "x" }""") },
                    { s.creditNotes.deleteDraft(id) { } },
                    { s.creditNotes.confirm(id) { } },
                ).forEach { assertEquals("Invoicing.CreditNote.NotDraft", conflict(it)) }
            }

        @Test
        @Trait("requirement", "CN10")
        fun `a draft shows the totals that a confirmation now would store`(): Unit =
            inTenant {
                creditSeries()
                val id = draft().also { goods(it, standard, "3", "0.05") }
                val invoice = s.invoices.confirm(id) { }
                val third = s.creditNotes.create(id, request(listOf(byLine(invoice, 1, "1")))).id
                same(
                    "-0.06",
                    s.creditNotes
                        .calculate(note(third))
                        .totals.grandTotal,
                )
                listOf("0.03", "0.03", "0.04").forEach { credit(invoice, byRate("21", it)) }

                // The three took the whole VAT of 0.03: what was 0.05 + 0.01 is now what remains, 0.05 and nothing.
                same(
                    "-0.05",
                    s.creditNotes
                        .calculate(note(third))
                        .totals.grandTotal,
                )
                s.creditNotes.confirm(third) { }
                same("-0.05", note(third).grandTotal)
                assertEquals(invoice(id).grandTotal!!.negate(), invoice(id).creditedTotal)
            }
    }
