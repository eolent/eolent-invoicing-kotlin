package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** No invoice charges less than nothing (PRD I3b): per tax rate, checked at confirmation. */
@SpringBootTest(classes = [InvoicingTestApp::class])
class NegativeInvoiceTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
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

        // A draft, a standard and a reduced tax rate.
        private fun draft(): Triple<UUID, UUID, UUID> {
            val seller = s.sellers.create(CreateSeller(companies.put("Seller ${UUID.randomUUID()}"), "CZK", "CZK", 14))
            s.sellers.addSeries(seller.id, CreateSeries("{yyyy}{counter:0000}", 1)) { }
            val standard = s.rates.create(CreateTaxRate("Standard ${UUID.randomUUID()}", BigDecimal("21")))
            val reduced = s.rates.create(CreateTaxRate("Reduced ${UUID.randomUUID()}", BigDecimal("12")))
            val invoice = s.invoices.create(CreateInvoice(seller.id, companies.put("Customer"), LocalDate.of(2026, 3, 1)))
            return Triple(invoice.id, standard.id, reduced.id)
        }

        // A typed total of zero is a line too; the quantity stays 1.
        private fun add(
            invoice: UUID,
            rate: UUID,
            total: String,
        ) {
            s.invoices.addLine(invoice, CreateLine(rate, "Line", lineTotal = BigDecimal(total))) { }
        }

        private fun confirmedEvents(invoice: UUID): Int =
            jdbc
                .queryForList("select * from eolent_outbox")
                .map { it.toString() }
                .count { it.contains("invoicing.invoice.confirmed") && it.contains(invoice.toString()) }

        @ParameterizedTest
        @CsvSource("100, -100.01, 50", "-1, 0, 50", "100, 0, -0.01", "-100, 0, 0")
        @Trait("requirement", "I3b")
        fun `a rate whose lines sum below zero is not confirmed and takes no number`(
            first: String,
            discount: String,
            other: String,
        ) = inTenant {
            val (invoice, standard, reduced) = draft()
            add(invoice, standard, first)
            add(invoice, standard, discount)
            add(invoice, reduced, other)

            val refused = assertFailsWith<ValidationException> { s.invoices.confirm(invoice) { } }

            assertEquals(listOf("Invoicing.Invoice.NegativeRate"), refused.items.map { it.code.value })
            val read = s.invoices.getRequired(invoice)
            assertTrue(read.isDraft)
            assertNull(read.documentNumber)
            assertTrue(read.vatRows.isEmpty())
            assertEquals(0, confirmedEvents(invoice))
        }

        @ParameterizedTest
        @CsvSource("100, -100, 0", "100, -40, 0.01", "0, 0, 0")
        @Trait("requirement", "I3b")
        fun `a discount line may bring a rate down to zero`(
            first: String,
            discount: String,
            other: String,
        ) = inTenant {
            val (invoice, standard, reduced) = draft()
            add(invoice, standard, first)
            add(invoice, standard, discount)
            add(invoice, reduced, other)

            val confirmed = s.invoices.confirm(invoice) { }

            assertEquals(InvoiceStatuses.CONFIRMED, confirmed.status)
            assertTrue(confirmed.grandTotal!!.signum() >= 0)
        }

        @Test
        @Trait("requirement", "I3b")
        fun `a negative quantity and a negative unit price count like a typed negative total`() =
            inTenant {
                val (invoice, standard, _) = draft()

                fun line(
                    narration: String,
                    quantity: String,
                    price: String,
                ) {
                    s.invoices.addLine(invoice, CreateLine(standard, narration, BigDecimal(quantity), BigDecimal(price))) { }
                }
                line("Returned", "-2", "10")
                line("Goods", "1", "19.99")
                assertFailsWith<ValidationException> { s.invoices.confirm(invoice) { } }
                line("More goods", "1", "0.01")
                assertEquals(
                    0,
                    s.invoices
                        .confirm(invoice) { }
                        .grandTotal!!
                        .signum(),
                )
            }
    }
