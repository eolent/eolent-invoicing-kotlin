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

        private fun lines(invoice: Answer) = (invoice.body["lines"] as List<*>).map { it as Map<*, *> }

        private fun Any?.number() = (this as Number?)?.toDouble()

        // --- catalog ----------------------------------------------------------------------------------------------------

        private inner class Priced {
            val group = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "G ${unique()}"))).id()
            val product =
                ok(
                    admin.post(
                        "/api/v1/products",
                        mapOf(
                            "name" to "P ${unique()}",
                            "unitId" to ok(admin.post("/api/v1/units", mapOf("name" to "u ${unique()}"))).id(),
                        ),
                    ),
                ).id()

            fun customer(): String =
                company().id().also {
                    ok(admin.call("PUT", "/api/v1/customers/$it/invoicing-settings", mapOf("customerGroupId" to group)), 200)
                }

            fun price(
                amount: Int,
                currency: String? = "CZK",
                from: String? = null,
                to: String? = null,
            ): Answer {
                val list =
                    ok(
                        admin.post(
                            "/api/v1/price-lists",
                            mapOf("name" to "L ${unique()}", "customerGroupId" to group, "validFrom" to from, "validTo" to to),
                        ),
                    )
                return ok(
                    admin.post(
                        "/api/v1/price-lists/${list.id()}/prices",
                        mapOf("productId" to product, "currency" to currency, "unitPrice" to amount),
                    ),
                )
            }
        }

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

        // --- prices and rates -------------------------------------------------------------------------------------------

        @Test
        @Trait("requirement", "P4")
        fun `a change of the customer or the tax point date resolves the prices of the lines again`() {
            val priced = Priced()
            priced.price(100, to = "2026-11-30")
            priced.price(130, from = "2026-12-01")
            val other = Priced()
            val start = draft(seller().id(), customerId = priced.customer())
            var invoice = line(start, mapOf("productId" to priced.product))
            assertEquals(100.0, lines(invoice)[0]["unitPrice"].number())

            invoice = ok(patch(invoice, "taxPointDate" to "2026-12-01"), 200)
            assertEquals(130.0, lines(invoice)[0]["unitPrice"].number())
            assertEquals(260.0, lines(invoice)[0]["lineTotal"].number())

            // No price for this customer: the line keeps its price as a typed one.
            invoice = ok(patch(invoice, "customerCompanyId" to other.customer()), 200)
            assertEquals(130.0, lines(invoice)[0]["unitPrice"].number())

            invoice = ok(patch(invoice, "customerCompanyId" to priced.customer(), "taxPointDate" to "2026-11-30"), 200)
            assertEquals(100.0, lines(invoice)[0]["unitPrice"].number())
        }

        @Test
        @Trait("requirement", "P4")
        fun `a change of the currency is refused while a line has a list price without one in the new currency`() {
            val priced = Priced()
            priced.price(100)
            val invoice = line(draft(seller().id(), customerId = priced.customer()), mapOf("productId" to priced.product))

            refused(patch(invoice, "currency" to "EUR", "conversionRate" to 25), "Invoicing.Line.PriceRequired", "/currency")
            assertEquals("CZK", read(invoice).body["currency"])
            assertEquals(invoice.etag, read(invoice).etag, "nothing changed")

            priced.price(4, "EUR")
            val euro = ok(patch(invoice, "currency" to "EUR", "conversionRate" to 25), 200)
            assertEquals(4.0, lines(euro)[0]["unitPrice"].number())
            assertEquals(8.0, lines(euro)[0]["lineTotal"].number())
        }

        @Test
        @Trait("requirement", "P4")
        fun `typed prices and typed totals survive a change of the currency`() {
            val priced = Priced()
            var invoice = draft(seller().id(), customerId = priced.customer())
            invoice = line(invoice, mapOf("productId" to priced.product, "unitPrice" to 70))
            invoice = line(invoice, mapOf("productId" to priced.product, "lineTotal" to 55))
            val euro = ok(patch(invoice, "currency" to "EUR", "conversionRate" to 25), 200)
            assertEquals(listOf(70.0, null), lines(euro).map { it["unitPrice"].number() })
            assertEquals(listOf(140.0, 55.0), lines(euro).map { it["lineTotal"].number() })
        }

        @Test
        @Trait("requirement", "I6")
        fun `a copy takes the prices that apply now`() {
            val priced = Priced()
            val price = priced.price(100)
            val source = line(draft(seller().id(), customerId = priced.customer()), mapOf("productId" to priced.product))
            ok(admin.patch("/api/v1/prices/${price.id()}", mapOf("unitPrice" to 120), price.etag), 200)
            val copy = ok(duplicate(source))
            assertEquals(120.0, lines(copy)[0]["unitPrice"].number())
            assertEquals(240.0, lines(copy)[0]["lineTotal"].number())
        }

        @Test
        @Trait("requirement", "P4")
        fun `a draft with another price than the one that applies now is not confirmed`() {
            val priced = Priced()
            val price = priced.price(100)
            val invoice = line(draft(seller().id(), customerId = priced.customer()), mapOf("productId" to priced.product))
            ok(admin.patch("/api/v1/prices/${price.id()}", mapOf("unitPrice" to 120), price.etag), 200)

            refused(confirm(invoice), "Invoicing.Line.PriceChanged", "/lines")
            assertEquals("draft", read(invoice).body["status"])

            // Saving the line takes the price that applies.
            val saved =
                ok(
                    admin.patch(
                        "/api/v1/invoices/${invoice.id()}/lines/${lines(invoice)[0]["id"]}",
                        mapOf("narration" to "Work"),
                        invoice.etag,
                    ),
                    200,
                )
            ok(confirm(saved), 200)
        }

        @Test
        @Trait("requirement", "I3")
        fun `every tax rate must be valid on the tax point date, a deactivated one does not block`() {
            val seller = seller()
            val old = rate(mapOf("validTo" to "2026-06-30"))
            val source = line(draft(seller.id(), mapOf("taxPointDate" to "2026-06-30")), taxRateId = old.id())
            val copy = ok(duplicate(source))
            refused(confirm(copy), "Invoicing.Line.TaxRateNotValid", "/lines")

            val dropped = rate()
            val invoice = line(draft(seller.id()), taxRateId = dropped.id())
            ok(admin.post("/api/v1/tax-rates/${dropped.id()}/deactivate", null, dropped.etag), 200)
            ok(confirm(invoice), 200)
        }

        // --- the seller's company ---------------------------------------------------------------------------------------

        private fun noInvoiceFor(action: String) {
            val company = company()
            val seller = seller(company)
            val invoice = line(draft(seller.id()))
            ok(admin.post("/api/v1/companies/${company.id()}/$action", null, company.etag), 200)
            val create =
                admin.post(
                    "/api/v1/invoices",
                    mapOf("sellerId" to seller.id(), "customerCompanyId" to company().id(), "issueDate" to "2026-12-15"),
                )
            refused(create, "Invoicing.Invoice.SellerNotActive", "/sellerId")
            refused(duplicate(invoice), "Invoicing.Invoice.SellerNotActive", "/sellerId")
            refused(confirm(invoice), "Invoicing.Invoice.SellerNotActive", "/sellerId")
        }

        @Test
        @Trait("requirement", "S1")
        fun `no invoice for a seller whose company is deactivated`() = noInvoiceFor("deactivate")

        @Test
        @Trait("requirement", "S1")
        fun `no invoice for a seller whose company is erased`() = noInvoiceFor("erase")
    }
