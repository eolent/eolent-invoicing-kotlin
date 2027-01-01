package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.application.DocumentCopies
import com.eolentislabs.eolent.invoicing.application.InvoicingMigrationGuard
import com.eolentislabs.eolent.invoicing.application.MigrationService
import com.eolentislabs.eolent.invoicing.contracts.LegacyCreditNote
import com.eolentislabs.eolent.invoicing.contracts.LegacyInvoice
import com.eolentislabs.eolent.invoicing.contracts.LegacyLine
import com.eolentislabs.eolent.invoicing.contracts.LegacyVatRow
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.kernel.errors.ModuleException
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
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

private class Refused : RuntimeException()

/** Loading old credit notes and the check of the loaded documents (PRD G5). */
@SpringBootTest(classes = [InvoicingTestApp::class])
class CreditNoteMigrationTest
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
        private lateinit var seller: UUID
        private lateinit var customer: UUID
        private lateinit var rate: UUID

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant) { block() }

        @BeforeEach
        fun setUp() =
            inTenant {
                customer = companies.put("Customer")
                seller = s.sellers.create(CreateSeller(companies.put("Seller"), "CZK", "CZK", 14)).id
                rate = s.rates.create(CreateTaxRate("Standard ${UUID.randomUUID()}", BigDecimal("21"))).id
            }

        private fun service(allowed: Boolean = true) =
            MigrationService(
                stores.invoices,
                stores.sellers,
                stores.taxRates,
                companies,
                InvoicingMigrationGuard { if (!allowed) throw Refused() },
                unit,
                ids,
                Clock.systemUTC(),
                DocumentCopies(stores.sellers, stores.taxRates, stores.catalog, EnglishWords),
            )

        private fun vatOf(amount: BigDecimal) = amount.multiply(BigDecimal("0.21")).setScale(2, RoundingMode.HALF_UP)

        private fun legacy(
            id: String = "erp:1",
            number: String = "20260001",
            amount: String = "100",
        ): LegacyInvoice {
            val total = BigDecimal(amount)
            val vat = vatOf(total)
            val grand = total.add(vat)
            return LegacyInvoice(
                id,
                seller,
                customer,
                number,
                "CZK",
                LocalDate.of(2026, 10, 5),
                LocalDate.of(2026, 9, 30),
                LocalDate.of(2026, 10, 19),
                14,
                BigDecimal.ONE,
                false,
                "cs",
                total,
                grand,
                total,
                grand,
                listOf(LegacyLine(1, "Work", BigDecimal.ONE, total, rate, BigDecimal("21"))),
                listOf(LegacyVatRow(BigDecimal("21"), total, vat, total, vat)),
            )
        }

        private fun note(
            id: String = "erp:cn1",
            number: String = "CN001",
            amount: String = "40",
            invoice: String = "erp:1",
            reason: String = "Returned",
        ): LegacyCreditNote {
            val total = BigDecimal(amount).negate()
            val vat = vatOf(total)
            val grand = total.add(vat)
            return LegacyCreditNote(
                id,
                invoice,
                number,
                reason,
                LocalDate.of(2026, 10, 8),
                LocalDate.of(2026, 10, 7),
                total,
                grand,
                total,
                grand,
                listOf(LegacyLine(1, "Back", BigDecimal.ONE.negate(), total, rate, BigDecimal("21"))),
                listOf(LegacyVatRow(BigDecimal("21"), total, vat, total, vat)),
            )
        }

        private fun same(
            expected: String,
            actual: BigDecimal?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "expected $expected, was $actual")

        private fun refused(action: () -> Unit): String =
            assertFailsWith<ValidationException> { action() }
                .items
                .single()
                .code.value

        private fun documents(): Int =
            jdbc.queryForObject(
                "select count(*) from invoicing_invoice where tenant_id = ?",
                Int::class.java,
                InvoicingDatabase.bind(tenant),
            )!!

        @Test
        @Trait("requirement", "G5")
        fun `an old credit note is loaded after its invoice with its figures and lowers what was charged`(): Unit =
            inTenant {
                val migration = service()
                assertEquals("Invoicing.Legacy.InvoiceNotLoaded", refused { migration.importCreditNote(note()) })

                val invoiceId = migration.importInvoice(legacy())
                val id = migration.importCreditNote(note())
                assertEquals(id, migration.importCreditNote(note()))
                assertEquals(id, migration.resolveCreditNote("erp:cn1"))
                assertNull(migration.resolveInvoice("erp:cn1"))
                assertNull(migration.resolveCreditNote("erp:1"))

                val note = stores.invoices.find(id, DocumentTypes.CREDIT_NOTE)!!
                val invoice = stores.invoices.find(invoiceId)!!
                assertEquals(InvoiceStatuses.CONFIRMED, note.status)
                assertEquals("CN001", note.documentNumber)
                assertEquals("Returned", note.reason)
                assertEquals(invoiceId, note.correctsInvoiceId)
                assertEquals(true, note.legacyNumber)
                same("-40", note.totalLines)
                same("-48.4", note.grandTotal)
                assertEquals(invoice.sellerId, note.sellerId)
                assertEquals(invoice.customerCompanyId, note.customerCompanyId)
                assertEquals("CZK", note.currency)
                assertEquals("CZK", note.accountingCurrency)
                same("-8.4", note.vatRows.single().vat)
                same("-48.4", note.vatRows.single().total)
                same("-48.4", invoice.creditedTotal)
                same("-48.4", invoice.creditedTotalAccounting)
                assertEquals(emptyList(), migration.findDifferences(10, null).items)
            }

        @Test
        @Trait("requirement", "G5")
        fun `an old credit note without a reason a negative total or a free number or identifier is not loaded`(): Unit =
            inTenant {
                val migration = service()
                migration.importInvoice(legacy())
                val unknownRate = listOf(LegacyLine(1, "x", BigDecimal.ONE, BigDecimal.ONE, UUID.randomUUID(), BigDecimal("21")))
                listOf(
                    note(reason = " ") to "Eolent.Validation.Invalid",
                    note(amount = "-1") to "Eolent.Validation.Invalid",
                    note().copy(grandTotalAccounting = BigDecimal.ONE) to "Eolent.Validation.Invalid",
                    note(number = "20260001") to "Invoicing.Legacy.NumberExists",
                    note(id = "erp:1") to "Invoicing.Legacy.IdUsed",
                    note().copy(lines = unknownRate) to "Invoicing.Legacy.TaxRateNotLoaded",
                    note(invoice = "erp:99") to "Invoicing.Legacy.InvoiceNotLoaded",
                ).forEach { (note, code) -> assertEquals(code, refused { migration.importCreditNote(note) }) }
                migration.importCreditNote(note())
                assertEquals("Invoicing.Legacy.IdUsed", refused { migration.importInvoice(legacy("erp:cn1", "20260002")) })
                assertEquals(2, documents())

                assertFailsWith<Refused> { service(false).importCreditNote(note()) }
                assertFailsWith<Refused> { service(false).resolveCreditNote("erp:cn1") }
            }

        @Test
        @Trait("requirement", "G2,G5")
        fun `an old document with a figure too large to store is not loaded`(): Unit =
            inTenant {
                val migration = service()
                val large = BigDecimal("1000000000000.00")
                val good = legacy()
                val line = good.lines.single()
                val row = good.vatRows.single()
                listOf(
                    good.copy(conversionRate = BigDecimal("1000000000000")),
                    good.copy(totalLines = large),
                    good.copy(grandTotal = large),
                    good.copy(totalLinesAccounting = large.negate()),
                    good.copy(grandTotalAccounting = large),
                    good.copy(lines = listOf(line.copy(quantity = BigDecimal("10000000000")))),
                    good.copy(lines = listOf(line.copy(lineTotal = large))),
                    good.copy(lines = listOf(line.copy(taxRatePercent = BigDecimal("1000")))),
                    good.copy(vatRows = listOf(row.copy(ratePercent = BigDecimal("1000")))),
                    good.copy(vatRows = listOf(row.copy(base = BigDecimal("999999999999.99"), vat = BigDecimal("0.01")))),
                    good.copy(vatRows = listOf(row.copy(baseAccounting = large))),
                ).forEach { assertEquals("Eolent.Validation.Invalid", refused { migration.importInvoice(it) }) }
                assertEquals(0, documents())

                migration.importInvoice(good)
                val small = note()
                assertEquals("Eolent.Validation.Invalid", refused { migration.importCreditNote(small.copy(totalLines = large.negate())) })
                // Two credit notes that each fit, and together do not.
                migration.importCreditNote(small.copy(grandTotal = BigDecimal("-999999999999.99")))
                assertEquals("Eolent.Validation.Invalid", refused { migration.importCreditNote(note("erp:cn2", "CN002")) })
                assertEquals(2, documents())
            }

        @Test
        @Trait("requirement", "G5,I3b")
        fun `the check lists credit notes over the limit and negative old invoices`(): Unit =
            inTenant {
                val migration = service()
                migration.importInvoice(legacy())
                migration.importCreditNote(note(amount = "80"))
                migration.importCreditNote(note("erp:cn2", "CN002", "30"))
                migration.importInvoice(legacy("erp:neg", "20260060", "-100"))

                val differences = migration.findDifferences(100, null).items
                val over = differences.single { it.documentNumber == "20260001" }
                assertEquals("creditLimit:21", over.field)
                same("-110", over.stored)
                same("-100", over.recomputed)
                val negative = differences.filter { it.documentNumber == "20260060" }.sortedBy { it.field }
                assertEquals(listOf("negativeTotal", "negativeVat:21"), negative.map { it.field })
                same("-121", negative.first().stored)
                same("-21", negative.last().stored)
                assertEquals(3, differences.size)
            }

        @Test
        @Trait("requirement", "G5")
        fun `an old credit note is loaded with its invoices credited total or not at all`(): Unit =
            inTenant {
                val migration = service()
                val invoice = migration.importInvoice(legacy())
                migration.importCreditNote(note(amount = "100"))

                // Refused by the database (two lines at one position): neither the credit note nor the credited total is saved.
                val broken = note("erp:cn2", "CN002", "100")
                assertFailsWith<RuntimeException> {
                    migration.importCreditNote(broken.copy(lines = broken.lines + broken.lines))
                }
                assertNull(migration.resolveCreditNote("erp:cn2"))
                same("-121", stores.invoices.find(invoice)!!.creditedTotal)
                val version = stores.invoices.find(invoice)!!.version

                migration.importCreditNote(note("erp:cn3", "CN003", "100"))
                same("-242", stores.invoices.find(invoice)!!.creditedTotal)
                assertNotEquals(version, stores.invoices.find(invoice)!!.version, "the invoice changed, so its ETag does")
                same("-242", stores.invoices.find(invoice)!!.creditedTotalAccounting)
                assertEquals(2, stores.invoices.listConfirmedCreditNotes(invoice).size)
                val over = migration.findDifferences(10, null).items.single()
                assertEquals("20260001", over.documentNumber)
                assertEquals("creditLimit:21", over.field)
                same("-200", over.stored)
                same("-100", over.recomputed)
            }
    }
