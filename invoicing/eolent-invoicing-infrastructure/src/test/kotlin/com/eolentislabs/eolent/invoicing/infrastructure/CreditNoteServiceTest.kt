package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateBankAccount
import com.eolentislabs.eolent.invoicing.application.CreateCreditNote
import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.application.CreditNoteLineRequest
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.InvoicePaymentStateWriter
import com.eolentislabs.eolent.invoicing.application.PaymentStateGrant
import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentStates
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val DAY = LocalDate.of(2026, 11, 24)
private val mapper = JsonMapper.builder().build()

/** The use cases of credit notes (PRD CN1 to CN11) on the real stores. */
@SpringBootTest(classes = [InvoicingTestApp::class])
class CreditNoteServiceTest
    @Autowired
    constructor(
        private val stores: InvoicingStores,
        private val unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        private val jdbc: JdbcTemplate,
    ) {
        private val companies = FakeCompanies()
        private val clock = Clock.fixed(Instant.parse("2026-11-24T10:00:00Z"), ZoneOffset.UTC)
        private val s = InvoicingServices(stores, unit, ids, sequences, companies, clock)
        private val tenant = UUID.randomUUID()

        private lateinit var sellerId: UUID
        private lateinit var customer: UUID
        private lateinit var standard: UUID
        private lateinit var reduced: UUID

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant) { block() }

        @BeforeEach
        fun shop() =
            inTenant {
                customer = companies.put("Customer")
                sellerId = s.sellers.create(CreateSeller(companies.put("Seller"), "CZK", "CZK", 14)).id
                s.sellers.addSeries(sellerId, CreateSeries("{yyyy}{counter:0000}", 1)) { }
                standard = s.rates.create(CreateTaxRate("Standard ${UUID.randomUUID()}", BigDecimal("21"))).id
                reduced = s.rates.create(CreateTaxRate("Reduced ${UUID.randomUUID()}", BigDecimal("12"))).id
            }

        private fun creditSeries() {
            s.sellers.addSeries(sellerId, CreateSeries("CN{yyyy}{counter:000}", 1, DocumentTypes.CREDIT_NOTE)) { }
        }

        private fun number(value: String) = BigDecimal(value)

        private fun same(
            expected: String,
            actual: BigDecimal?,
        ) = assertEquals(0, number(expected).compareTo(actual), "expected $expected, was $actual")

        private fun draft(
            currency: String = "CZK",
            rate: BigDecimal? = null,
            bankAccountId: UUID? = null,
        ): UUID =
            s.invoices
                .create(
                    CreateInvoice(
                        sellerId,
                        customer,
                        DAY,
                        currency,
                        note = "Thank you",
                        conversionRate = rate,
                        bankAccountId = bankAccountId,
                    ),
                ).id

        private fun goods(
            invoice: UUID,
            rate: UUID,
            quantity: String,
            price: String,
        ) {
            s.invoices.addLine(invoice, CreateLine(rate, "Goods", number(quantity), number(price))) { }
        }

        private fun typed(
            invoice: UUID,
            rate: UUID,
            total: String,
        ) {
            s.invoices.addLine(invoice, CreateLine(rate, "Delivery", lineTotal = number(total))) { }
        }

        // 2 x 50 at 21 % and a typed 10 at 12 %: 100 + 21 and 10 + 1.20.
        private fun sold(
            currency: String = "CZK",
            rate: String? = null,
            bankAccountId: UUID? = null,
        ): Invoice {
            val id = draft(currency, rate?.let(::number), bankAccountId)
            goods(id, standard, "2", "50")
            typed(id, reduced, "10")
            return s.invoices.confirm(id) { }
        }

        private fun request(
            lines: List<CreditNoteLineRequest>? = null,
            reason: String? = "Goods returned",
        ) = CreateCreditNote(DAY, reason, lines = lines)

        private fun byLine(
            invoice: Invoice,
            position: Int,
            quantity: String? = null,
        ) = CreditNoteLineRequest(invoice.lines.single { it.position == position }.id, quantity?.let(::number))

        private fun byRate(
            percent: String,
            amount: String,
        ) = CreditNoteLineRequest(ratePercent = number(percent), narration = "Rebate", amount = number(amount))

        private fun credit(
            invoice: Invoice,
            vararg lines: CreditNoteLineRequest,
        ): Invoice {
            val note = s.creditNotes.create(invoice.id, request(lines.toList().ifEmpty { null }))
            return s.creditNotes.confirm(note.id) { }
        }

        private fun note(id: UUID) = s.creditNotes.getRequired(id)

        private fun invoice(id: UUID) = s.invoices.getRequired(id)

        private fun refused(action: () -> Unit): String =
            assertFailsWith<ValidationException> { action() }
                .items
                .single()
                .code.value

        private fun conflict(action: () -> Unit): String = assertFailsWith<ModuleException> { action() }.type.code.value

        private fun json(text: String): JsonNode = mapper.readTree(text)

        private fun update(
            id: UUID,
            body: String,
        ) = s.creditNotes.update(id, json(body)) { }

        private fun replaceLines(
            id: UUID,
            percent: String,
            amount: String,
        ) = update(id, """{ "lines": [ { "ratePercent": $percent, "narration": "Rebate", "amount": $amount } ] }""")

        // The events of this tenant's credit notes and invoices, in the order they were written.
        private fun events(): List<JsonNode> =
            jdbc
                .queryForList(
                    "select json from eolent_outbox where tenant_id = ? order by id",
                    String::class.java,
                    InvoicingDatabase.bind(tenant),
                ).map { json(it!!) }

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
            val last = s.creditNotes.create(invoice.id, request())
            if (last.lines.isNotEmpty()) credited += s.creditNotes.confirm(last.id) { }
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
    }
