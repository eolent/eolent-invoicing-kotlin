package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** The accounting currency of an invoice, prices and rates, and the seller's company (PRD I1, K1, P4, I3, I6, S1). */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class ReviewFixesTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
        private val lookup: InvoiceLookup,
        private val jdbc: JdbcTemplate,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private var counter = 0

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun unique() = "${System.nanoTime()}-${counter++}"

        private fun ok(
            answer: Answer,
            status: Int = 201,
        ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

        private fun refused(
            answer: Answer,
            code: String,
            pointer: String,
        ) {
            assertEquals(400, answer.status, "${answer.body}")
            assertEquals(listOf(code), answer.codes)
            assertEquals(listOf(pointer), answer.pointers)
        }

        private fun company() = ok(admin.post("/api/v1/companies", mapOf("name" to "Co ${unique()}", "kind" to "legalEntity")))

        private fun seller(company: Answer = company()): Answer {
            val created = ok(admin.post("/api/v1/sellers", mapOf("companyId" to company.id(), "defaultCurrency" to "CZK")))
            return ok(
                admin.post(
                    "/api/v1/sellers/${created.id()}/series",
                    mapOf("format" to "{yyyy}{counter:0000}", "firstCounter" to 1),
                    created.etag,
                ),
            )
        }

        private fun changeAccountingCurrency(
            seller: Answer,
            currency: String,
        ) {
            val current = admin.get("/api/v1/sellers/${seller.id()}")
            ok(admin.patch("/api/v1/sellers/${seller.id()}", mapOf("accountingCurrency" to currency), current.etag), 200)
        }

        private fun rate(extra: Map<String, Any?> = emptyMap()) =
            ok(admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${unique()}", "ratePercent" to 21) + extra))

        private fun draft(
            sellerId: String,
            extra: Map<String, Any?> = emptyMap(),
            customerId: String = company().id(),
        ) = ok(
            admin.post(
                "/api/v1/invoices",
                mapOf("sellerId" to sellerId, "customerCompanyId" to customerId, "issueDate" to "2026-12-15") + extra,
            ),
        )

        private fun line(
            invoice: Answer,
            values: Map<String, Any?> = mapOf("unitPrice" to 100),
            taxRateId: String = rate().id(),
        ) = ok(
            admin.post(
                "/api/v1/invoices/${invoice.id()}/lines",
                mapOf("taxRateId" to taxRateId, "narration" to "Work", "quantity" to 2) + values,
                invoice.etag,
            ),
        )

        private fun confirm(invoice: Answer) = admin.post("/api/v1/invoices/${invoice.id()}/confirm", null, invoice.etag)

        private fun read(invoice: Answer) = ok(admin.get("/api/v1/invoices/${invoice.id()}"), 200)

        private fun patch(
            invoice: Answer,
            vararg values: Pair<String, Any?>,
        ) = admin.patch("/api/v1/invoices/${invoice.id()}", mapOf(*values), invoice.etag)

        private fun duplicate(invoice: Answer) = admin.post("/api/v1/invoices/${invoice.id()}/duplicate")

        private fun accountingOf(invoice: Answer): String? =
            TenantContext.inTenant(UUID.fromString(Principals.TENANT)) { lookup.get(UUID.fromString(invoice.id()))!!.accountingCurrency }

        private fun Any?.number() = (this as Number?)?.toDouble()

        // --- accounting currency ----------------------------------------------------------------------------------------

        @Test
        @Trait("requirement", "K1")
        fun `a confirmed invoice keeps its accounting currency when the seller's changes, old rows too`() {
            val seller = seller()
            val invoice = ok(confirm(line(draft(seller.id()))), 200)
            val old = ok(confirm(line(draft(seller.id()))), 200)
            changeAccountingCurrency(seller, "EUR")
            assertEquals("CZK", accountingOf(invoice))
            // A row from before the column: it takes the seller's, so it is stamped before the seller's changes.
            jdbc.update("update invoicing_invoice set accounting_currency = null")
            changeAccountingCurrency(seller, "USD")
            assertEquals("EUR", accountingOf(old))
            changeAccountingCurrency(seller, "GBP")
            assertEquals("EUR", accountingOf(old))
        }

        @Test
        @Trait("requirement", "I1")
        fun `a draft in the new accounting currency is confirmed with the rate 1, another needs its rate again`() {
            val seller = seller()
            val euro = line(draft(seller.id(), mapOf("currency" to "EUR", "conversionRate" to 25)))
            val dollar = line(draft(seller.id(), mapOf("currency" to "USD", "conversionRate" to 20)))
            changeAccountingCurrency(seller, "EUR")

            val confirmed = ok(confirm(euro), 200)
            assertEquals(1.0, confirmed.body["conversionRate"].number())
            assertEquals("EUR", accountingOf(confirmed))

            refused(confirm(dollar), "Invoicing.Invoice.ConversionRateRequired", "/conversionRate")
            // The same value, sent again, sets the rate for the new accounting currency.
            val again = ok(patch(dollar, "conversionRate" to 20), 200)
            assertEquals("EUR", accountingOf(ok(confirm(again), 200)))
        }

        @Test
        @Trait("requirement", "I6")
        fun `a copy in a foreign currency is confirmed only for the tax point date of the original`() {
            val seller = seller()
            val today = LocalDate.now(ZoneOffset.UTC)
            val todaysTaxPoint = today.withDayOfMonth(1).minusDays(1).toString()
            val foreign = mapOf("currency" to "EUR", "conversionRate" to 25)

            val older = line(draft(seller.id(), foreign + ("taxPointDate" to "2026-06-30")))
            val copy = ok(duplicate(older))
            assertEquals(25.0, copy.body["conversionRate"].number(), "kept for display")
            refused(confirm(copy), "Invoicing.Invoice.ConversionRateRequired", "/conversionRate")

            val same = line(draft(seller.id(), foreign + ("taxPointDate" to todaysTaxPoint)))
            ok(confirm(ok(duplicate(same))), 200)

            // In the accounting currency the copy takes the seller's current one, with the rate 1.
            changeAccountingCurrency(seller, "EUR")
            val own = ok(duplicate(older))
            assertEquals(1.0, own.body["conversionRate"].number())
            ok(confirm(own), 200)
        }
    }
