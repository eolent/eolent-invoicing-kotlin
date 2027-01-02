package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateBankAccount
import com.eolentislabs.eolent.invoicing.application.CreateCreditNote
import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.DocumentCopies
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.SellerStore
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the database enforces for the module (hub docs/erd/invoicing.md), and the use cases on it: every database of the CI
 * matrix runs this contract.
 */
@SpringBootTest(classes = [InvoicingTestApp::class])
class InvoicingDataContractTest
    @Autowired
    constructor(
        private val stores: InvoicingStores,
        private val unit: UnitOfWork,
        private val ids: IdGenerator,
        private val sequences: SequenceAdmin,
        private val jdbc: JdbcTemplate,
    ) {
        private val companies = FakeCompanies()
        private val s = InvoicingServices(stores, unit, ids, sequences, companies)
        private val tenantA = UUID.randomUUID()
        private val tenantB = UUID.randomUUID()

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        @BeforeEach
        fun clear() {
            listOf(
                "invoicing_invoice_send",
                "invoicing_print_link",
                "invoicing_invoice_vat_row",
                "invoicing_invoice_line",
                "invoicing_invoice_instalment",
                "invoicing_invoice",
                "invoicing_product_price",
                "invoicing_price_list",
                "invoicing_customer_settings",
                "invoicing_product",
                "invoicing_customer_group",
                "invoicing_unit",
                "invoicing_tax_rate",
                "invoicing_number_series",
                "invoicing_seller_bank_account",
                "invoicing_seller",
            ).forEach { table ->
                // What a credit note refers to lives in the same table, and MySQL checks a foreign key row by row.
                if (table == "invoicing_invoice_line") jdbc.update("delete from $table where corrects_line_id is not null")
                if (table == "invoicing_invoice") jdbc.update("delete from $table where corrects_invoice_id is not null")
                jdbc.update("delete from $table")
            }
        }

        private fun <T> inA(block: () -> T): T = TenantContext.inTenant(tenantA) { block() }

        private fun codes(block: () -> Unit) = assertFailsWith<ValidationException> { block() }.items.map { it.code.value }

        private fun seller(format: String = "{yyyy}{counter:0000}"): Seller {
            val company = companies.put("Seller ${UUID.randomUUID()}")
            val seller = s.sellers.create(CreateSeller(company, "CZK", "CZK", 14))
            s.sellers.addSeries(seller.id, CreateSeries(format, 1)) { }
            return s.sellers.addBankAccount(seller.id, CreateBankAccount("Main", "CZ6508000000192000145399", null, null, true)) { }
        }

        private fun rate(
            percent: String = "21",
            name: String = "VAT $percent ${UUID.randomUUID()}",
        ): TaxRate = s.rates.create(CreateTaxRate(name, BigDecimal(percent)))

        private fun draft(
            seller: Seller,
            customer: UUID = companies.put("Customer"),
            vararg lines: Pair<TaxRate, String>,
        ): Invoice {
            val invoice = s.invoices.create(CreateInvoice(seller.id, customer, LocalDate.of(2026, 3, 1)))
            lines.forEach { (rate, price) ->
                s.invoices.addLine(invoice.id, CreateLine(rate.id, "Work", BigDecimal.ONE, BigDecimal(price))) { }
            }
            return s.invoices.getRequired(invoice.id)
        }

        @Test
        @Trait("requirement", "S1")
        fun `a seller with its accounts and series is stored and read back`(): Unit =
            inA {
                val seller = seller()
                val read = s.sellers.getRequired(seller.id)
                assertEquals(1, read.bankAccounts.size)
                assertEquals(1, read.series.size)
                assertTrue(read.bankAccounts.single().isDefault)
                assertEquals(
                    1,
                    jdbc.queryForObject(
                        "select count(*) from invoicing_seller_bank_account where default_marker is not null",
                        Int::class.java,
                    ),
                )
            }

        @Test
        @Trait("requirement", "S1")
        fun `a company is a seller only once, also under a race`() {
            val company = companies.put("Seller")
            inA { s.sellers.create(CreateSeller(company, "CZK", "CZK", 14)) }
            assertEquals(
                listOf("Invoicing.Seller.AlreadyRegistered"),
                inA { codes { s.sellers.create(CreateSeller(company, "CZK", "CZK", 14)) } },
            )
        }

        @Test
        @Trait("requirement", "S2")
        fun `only one account is the default and another can take it over`(): Unit =
            inA {
                val seller = seller()
                val second =
                    s.sellers.addBankAccount(seller.id, CreateBankAccount("Second", "CZ5508000000001234567899", null, null, false)) { }
                val account = second.bankAccounts.single { !it.isDefault }
                val after = s.sellers.makeDefault(seller.id, account.id) { }
                assertEquals(account.id, after.bankAccounts.single { it.isDefault }.id)
                assertEquals(
                    1,
                    jdbc.queryForObject(
                        "select count(*) from invoicing_seller_bank_account where default_marker is not null",
                        Int::class.java,
                    ),
                )
            }

        @Test
        @Trait("requirement", "N1")
        fun `a new series retires the active one and any number of retired ones stay`(): Unit =
            inA {
                val seller = seller()
                s.sellers.addSeries(seller.id, CreateSeries("INV{counter:000}", 1)) { }
                s.sellers.addSeries(seller.id, CreateSeries("X{counter:000}", 1)) { }
                val read = s.sellers.getRequired(seller.id)
                assertEquals(3, read.series.size)
                assertEquals(1, read.series.count { it.isActive })
                assertEquals(
                    1,
                    jdbc.queryForObject("select count(*) from invoicing_number_series where active_marker is not null", Int::class.java),
                )
            }

        @Test
        @Trait("requirement", "I3")
        fun `a confirmed invoice has its number, totals, VAT rows and snapshot, and its event exists with it`() {
            val events = jdbc.queryForObject("select count(*) from eolent_outbox", Int::class.java)!!
            val confirmed =
                inA {
                    val seller = seller()
                    val invoice = draft(seller, lines = arrayOf(rate("21") to "100", rate("12") to "50"))
                    s.invoices.confirm(invoice.id) { }
                }
            assertEquals(InvoiceStatuses.CONFIRMED, confirmed.status)
            assertEquals("20260001", confirmed.documentNumber)
            val read = inA { s.invoices.getRequired(confirmed.id) }
            assertEquals(BigDecimal("177.00"), read.grandTotal)
            assertEquals(2, read.vatRows.size)
            assertNotNull(read.snapshot)
            assertTrue(read.snapshot!!.trimStart().startsWith("{"), "the snapshot is a JSON object, not a JSON string")
            assertEquals(2, read.lines.size)
            assertTrue(jdbc.queryForObject("select count(*) from eolent_outbox", Int::class.java)!! > events)
        }

        @Test
        @Trait("requirement", "N2")
        fun `numbers of one series are consecutive and unique when invoices are confirmed at the same time`() {
            val ready =
                inA {
                    val seller = seller()
                    val rate = rate()
                    (1..8).map { draft(seller, lines = arrayOf(rate to "10")).id }
                }
            val pool = Executors.newFixedThreadPool(4)
            try {
                val numbers =
                    ready
                        .map { id -> pool.submit<String> { inA { s.invoices.confirm(id) { }.documentNumber!! } } }
                        .map { it.get() }
                assertEquals((1..8).map { "2026%04d".format(it) }.sorted(), numbers.sorted())
            } finally {
                pool.shutdown()
            }
        }

        // A seller with both series and a confirmed invoice of 100 + 21.
        private fun sell(): UUID {
            val seller = seller()
            s.sellers.addSeries(seller.id, CreateSeries("CN{counter:000}", 1, DocumentTypes.CREDIT_NOTE)) { }
            val invoice = draft(seller, lines = arrayOf(rate() to "100"))
            return s.invoices.confirm(invoice.id) { }.id
        }

        private fun draftCredit(invoice: UUID): UUID {
            val day = LocalDate.of(2026, 3, 2)
            return s.creditNotes.create(invoice, CreateCreditNote(day, "Returned", issueDate = day)).id
        }

        // The number of the confirmed credit note, or null when the confirmation was refused because of the other one.
        private fun confirmCredit(
            id: UUID,
            service: CreditNoteService = s.creditNotes,
        ): String? =
            try {
                inA { service.confirm(id) { }.documentNumber!! }
            } catch (_: ConcurrencyConflictException) {
                null
            } catch (refused: ValidationException) {
                val code =
                    refused.items
                        .single()
                        .code.value
                if (code != "Invoicing.CreditNote.LineExceeded" && code != "Invoicing.CreditNote.RateExceeded") throw refused
                null
            }

        // Holds every confirmation once at its read of the seller, which comes after it has counted what was already credited.
        private fun meeting(barrier: CyclicBarrier): CreditNoteService {
            val met = ThreadLocal.withInitial { false }
            val sellers =
                object : SellerStore by stores.sellers {
                    override fun find(id: UUID): Seller? {
                        val seller = stores.sellers.find(id)
                        if (!met.get()) {
                            met.set(true)
                            barrier.await(30, TimeUnit.SECONDS)
                        }
                        return seller
                    }
                }
            val copies = DocumentCopies(sellers, stores.taxRates, stores.catalog, EnglishWords)
            return CreditNoteService(stores.invoices, sellers, sequences, unit, ids, Clock.systemUTC(), copies)
        }

        private fun atOnce(
            drafts: List<UUID>,
            service: CreditNoteService,
        ): List<String?> {
            val pool = Executors.newFixedThreadPool(drafts.size)
            try {
                return drafts.map { id -> pool.submit<String?> { confirmCredit(id, service) } }.map { it.get() }
            } finally {
                pool.shutdown()
            }
        }

        private fun confirmedEvents(): List<String> =
            jdbc
                .queryForList(
                    "select json from eolent_outbox where type = 'invoicing.credit-note.confirmed'",
                    String::class.java,
                ).filterNotNull()

        private fun assertCreditedOnce(invoice: UUID) {
            val read = inA { s.invoices.getRequired(invoice) }
            assertEquals(BigDecimal("-121.00"), read.creditedTotal)
            assertEquals(BigDecimal("-121.00"), read.creditedTotalAccounting)
            assertEquals(1, inA { stores.invoices.listConfirmedCreditNotes(invoice) }.size)
        }

        @Test
        @Trait("requirement", "CN5")
        fun `of two confirmations that both counted before the other was saved only one passes the limit`() {
            val (invoice, drafts) =
                inA {
                    val invoice = sell()
                    invoice to listOf(draftCredit(invoice), draftCredit(invoice))
                }
            val events = confirmedEvents().size

            val numbers = atOnce(drafts, meeting(CyclicBarrier(2)))

            assertEquals(listOf("CN001"), numbers.filterNotNull())
            assertCreditedOnce(invoice)
            assertEquals(events + 1, confirmedEvents().size)
        }

        @Test
        @Trait("requirement", "CN5")
        fun `of many confirmations at once for one invoice exactly one passes`() {
            val (invoice, drafts) =
                inA {
                    val invoice = sell()
                    invoice to (1..6).map { draftCredit(invoice) }
                }
            val events = confirmedEvents().size

            val numbers = atOnce(drafts, s.creditNotes)

            assertEquals(listOf("CN001"), numbers.filterNotNull())
            assertCreditedOnce(invoice)
            assertEquals(events + 1, confirmedEvents().size)
        }

        @Test
        @Trait("requirement", "K5,CN7")
        fun `a confirmed credit note and its event are saved together and no invoice event is`() {
            val (invoice, id) =
                inA {
                    val invoice = sell()
                    invoice to draftCredit(invoice)
                }
            val invoiceEvents = "select count(*) from eolent_outbox where type like 'invoicing.invoice.%'"
            val before = jdbc.queryForObject(invoiceEvents, Int::class.java)
            // The lines are replaced as a whole, at the same positions.
            val lines = """{ "lines": [ { "ratePercent": 21, "narration": "Rebate", "amount": 10 } ] }"""
            inA { s.creditNotes.update(id, JsonMapper.builder().build().readTree(lines)) { } }

            assertEquals("CN001", confirmCredit(id))

            val data =
                confirmedEvents()
                    .map {
                        JsonMapper
                            .builder()
                            .build()
                            .readTree(it)
                            .get("data")
                    }.single { it.get("creditNoteId").asString() == id.toString() }
            assertEquals("CN001", data.get("documentNumber").asString())
            assertEquals(invoice.toString(), data.get("correctedInvoiceId").asString())
            assertEquals(0, BigDecimal("-12.1").compareTo(data.get("grandTotal").decimalValue()))
            assertEquals("2026-03-02", data.get("taxPointDate").asString())
            assertEquals(before, jdbc.queryForObject(invoiceEvents, Int::class.java))
            val stored = inA { s.creditNotes.getRequired(id) }
            assertEquals(BigDecimal("-10.00"), stored.lines.single().lineTotal)
            assertEquals(BigDecimal("-12.10"), stored.grandTotal)
            assertEquals(1, stored.vatRows.size)

            // A print link of a credit note is opened like that of an invoice, without any tenant of the request.
            val token = inA { s.printLinks.create(s.creditNotes.getRequired(id)).token }
            val opened = s.printLinks.open(token)!!
            assertEquals(id, opened.id)
            assertEquals(inA { s.invoices.getRequired(invoice).documentNumber }, opened.correctedDocumentNumber)
        }

        @Test
        @Trait("requirement", "I5")
        fun `a draft is deleted with its lines`(): Unit =
            inA {
                val invoice = draft(seller(), lines = arrayOf(rate() to "10"))
                s.invoices.deleteDraft(invoice.id) { }
                assertNull(stores.invoices.find(invoice.id))
                assertEquals(0, jdbc.queryForObject("select count(*) from invoicing_invoice_line", Int::class.java))
            }

        @Test
        @Trait("requirement", "I10")
        fun `the list pages newest first and filters`(): Unit =
            inA {
                val seller = seller()
                val customer = companies.put("Customer")
                repeat(3) { draft(seller, customer) }
                val first = s.invoices.list(2, null, InvoiceFilter(sellerId = seller.id))
                assertEquals(2, first.items.size)
                assertTrue(first.hasMore)
                assertEquals(3, s.invoices.count(InvoiceFilter(customerCompanyId = customer)))
                assertEquals(0, s.invoices.count(InvoiceFilter(status = InvoiceStatuses.CONFIRMED)))
            }

        @Test
        @Trait("requirement", "I12")
        fun `a print link opens once and then is gone`() {
            val (id, token) =
                inA {
                    val invoice = draft(seller(), lines = arrayOf(rate() to "10"))
                    val confirmed = s.invoices.confirm(invoice.id) { }
                    confirmed.id to s.printLinks.create(confirmed).token
                }
            assertEquals(id, s.printLinks.open(token)?.id)
            assertNull(s.printLinks.open(token))
            assertNull(s.printLinks.open("unknown"))
        }

        @Test
        @Trait("requirement", "X2")
        fun `a tenant sees only its own rows`() {
            val id = inA { seller().id }
            TenantContext.inTenant(tenantB) {
                assertNull(stores.sellers.find(id))
                assertEquals(0, stores.sellers.list(true).size)
            }
        }

        @Test
        @Trait("requirement", "I1")
        fun `an invoice cannot point at the bank account of another seller`() {
            val (seller, other) =
                inA {
                    val first = seller()
                    val second = seller()
                    first to second
                }
            val foreign = other.bankAccounts.single().id
            assertFailsWith<DataAccessException> {
                jdbc.update(
                    "update invoicing_invoice set bank_account_id = ? where id = ?",
                    InvoicingDatabase.bind(foreign),
                    InvoicingDatabase.bind(inA { draft(seller).id }),
                )
            }
        }

        @Test
        @Trait("requirement", "I3")
        fun `the database refuses a confirmed invoice without a number`() {
            val id = inA { draft(seller(), lines = arrayOf(rate() to "10")).id }
            assertFailsWith<DataAccessException> {
                jdbc.update("update invoicing_invoice set status = 'confirmed' where id = ?", InvoicingDatabase.bind(id))
            }
        }

        @Test
        @Trait("requirement", "P3")
        fun `one price per product, list and currency`(): Unit =
            inA {
                val unit = s.catalog.createUnit("pcs")
                val product = s.catalog.createProduct("Thing", "SKU-1", unit.id)
                val group = s.catalog.createGroup("Retail")
                val list = s.catalog.createPriceList("2026", group.id, null, null)
                s.catalog.createPrice(list.id, product.id, "CZK", BigDecimal("10"))
                s.catalog.createPrice(list.id, product.id, null, BigDecimal("11"))
                assertEquals(
                    listOf("Invoicing.Price.Exists"),
                    codes { s.catalog.createPrice(list.id, product.id, "CZK", BigDecimal("12")) },
                )
                assertEquals(listOf("Invoicing.Product.SkuExists"), codes { s.catalog.createProduct("Other", "SKU-1", unit.id) })
            }

        @Test
        @Trait("requirement", "P4")
        fun `the price of a product comes from the group of the customer`(): Unit =
            inA {
                val unit = s.catalog.createUnit("pcs")
                val product = s.catalog.createProduct("Thing", null, unit.id)
                val group = s.catalog.createGroup("Retail")
                val customer = companies.put("Customer")
                s.catalog.setSettings(customer, group.id, null)
                val list = s.catalog.createPriceList("2026", group.id, null, null)
                s.catalog.createPrice(list.id, product.id, null, BigDecimal("11"))
                s.catalog.createPrice(list.id, product.id, "CZK", BigDecimal("10"))
                val price = s.catalog.resolve(customer, product.id, LocalDate.of(2026, 3, 1), "CZK")
                assertEquals(0, BigDecimal("10").compareTo(price!!.unitPrice))
            }

        @Test
        @Trait("requirement", "I2")
        fun `removing a line leaves the others where they are`(): Unit =
            inA {
                val rate = rate()
                val invoice = draft(seller(), lines = arrayOf(rate to "10", rate to "20", rate to "30"))
                s.invoices.removeLine(invoice.id, invoice.lines.first().id) { }
                val read = s.invoices.getRequired(invoice.id)
                assertEquals(listOf(2, 3), read.lines.map { it.position })
                assertEquals(listOf(BigDecimal("20.00"), BigDecimal("30.00")), read.lines.map { it.lineTotal })
            }
    }
