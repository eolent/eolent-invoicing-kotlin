package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The printable invoice and its print link over HTTP, on a real database. */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class PrintTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val anonymous = PrincipalCaller(client, null)
        private var counter = 0

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun unique() = "${System.nanoTime()}-${counter++}"

        private fun company(name: String) =
            admin
                .post(
                    "/api/v1/companies",
                    mapOf("name" to name, "kind" to "legalEntity"),
                ).also { assertEquals(201, it.status, "${it.body}") }

        private fun draft(language: String = "cs-CZ"): Answer {
            val seller =
                admin.post("/api/v1/sellers", mapOf("companyId" to company("Seller ${unique()}").id(), "defaultCurrency" to "CZK")).also {
                    assertEquals(201, it.status, "${it.body}")
                }
            val withSeries =
                admin.post(
                    "/api/v1/sellers/${seller.id()}/series",
                    mapOf("format" to "{yyyy}{counter:0000}", "firstCounter" to 1),
                    seller.etag,
                )
            assertEquals(201, withSeries.status, "${withSeries.body}")
            return admin
                .post(
                    "/api/v1/invoices",
                    mapOf(
                        "sellerId" to seller.id(),
                        "customerCompanyId" to company("Buyer <b>& ${unique()}").id(),
                        "issueDate" to "2026-12-01",
                        "printLanguage" to language,
                    ),
                ).also { assertEquals(201, it.status, "${it.body}") }
        }

        private fun confirmed(language: String = "cs-CZ"): Answer {
            val created = draft(language)
            val rate = admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${unique()}", "ratePercent" to 21))
            val line =
                admin.post(
                    "/api/v1/invoices/${created.id()}/lines",
                    mapOf("taxRateId" to rate.id(), "narration" to "<script>alert(1)</script>", "quantity" to 2, "unitPrice" to 1000),
                    created.etag,
                )
            assertEquals(201, line.status, "${line.body}")
            return admin.post("/api/v1/invoices/${created.id()}/confirm", null, line.etag).also {
                assertEquals(200, it.status, "${it.body}")
            }
        }

        @Test
        @Trait("requirement", "I11")
        fun `a confirmed invoice prints from its snapshot, encoded, in its language`() {
            val invoice = confirmed()
            val page = admin.page("GET", "/api/v1/invoices/${invoice.id()}/print")
            assertEquals(200, page.status, page.body)
            assertTrue(
                page.headers.contentType
                    .toString()
                    .startsWith("text/html"),
            )
            assertTrue(page.body.contains("<html lang=\"cs\">"))
            assertTrue(page.body.contains("Faktura ${invoice.body["documentNumber"]}"))
            assertTrue(page.body.contains("Buyer &lt;b&gt;&amp;"), "data is HTML-encoded")
            assertTrue(page.body.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
            assertFalse(page.body.contains("<script>"))
            assertTrue(page.body.contains("2 420.00"), "total with VAT, thousands separated by a space")

            assertTrue(page.body.contains("Způsob úhrady: Bankovní převod"), "the payment method (PRD I13)")

            val draft = draft()
            assertEquals(409, admin.page("GET", "/api/v1/invoices/${draft.id()}/print").status)
            assertEquals(404, admin.page("GET", "/api/v1/invoices/not-an-id/print").status)
        }

        @Test
        @Trait("requirement", "I11")
        fun `a language that is held back prints in English, a tag of a released language prints in it`() {
            val german = confirmed("de-DE")
            val page = admin.page("GET", "/api/v1/invoices/${german.id()}/print")
            assertEquals(200, page.status, page.body)
            assertTrue(page.body.contains("<html lang=\"en\">"), "a held language is printed, and marked, as English")
            assertTrue(page.body.contains("Invoice ${german.body["documentNumber"]}"))
            assertFalse(page.body.contains("Rechnung"))

            val traditional = admin.page("GET", "/api/v1/invoices/${confirmed("zh-TW").id()}/print")
            assertTrue(traditional.body.contains("<html lang=\"en\">"), "Traditional Chinese is not offered")

            val czech = admin.page("GET", "/api/v1/invoices/${confirmed("CS").id()}/print")
            assertTrue(czech.body.contains("<html lang=\"cs\">"), "the tag is matched without regard to case")
        }

        @Test
        @Trait("requirement", "I13")
        fun `the page says how the invoice is paid`() {
            val page = admin.page("GET", "/api/v1/invoices/${confirmed("en").id()}/print").body
            assertTrue(page.contains("Payment method: Bank transfer"), page)
        }

        @Test
        @Trait("requirement", "I12a")
        fun `a draft and an unknown invoice have no print link`() {
            assertEquals(409, admin.post("/api/v1/invoices/${draft().id()}/print-link").status)
            assertEquals(404, admin.post("/api/v1/invoices/0192f000-0000-7000-8000-0000000000ff/print-link").status)
            assertEquals(401, anonymous.post("/api/v1/invoices/${draft().id()}/print-link").status)
        }

        @Test
        @Trait("requirement", "I12b")
        fun `the link is an address of the API with a long secret and needs no credential`() {
            val invoice = confirmed()
            val link = admin.post("/api/v1/invoices/${invoice.id()}/print-link")
            assertEquals(201, link.status, "${link.body}")
            assertEquals("no-store", link.headers("Cache-Control"))
            val url = link.body["url"] as String
            val token = url.substringAfter("/api/v1/print/")
            assertTrue(url.contains("/api/v1/print/") && token.length >= 43, "256 bits in url-safe base64")
            val page = anonymous.page("GET", "/api/v1/print/$token")
            assertEquals(200, page.status, page.body)
            assertTrue(page.body.contains("${invoice.body["documentNumber"]}"))
        }

        @Test
        @Trait("requirement", "I12c")
        fun `a link opens once and then is gone, like an unknown one`() {
            val link = admin.post("/api/v1/invoices/${confirmed().id()}/print-link")
            val token = (link.body["url"] as String).substringAfter("/api/v1/print/")
            assertEquals(200, anonymous.page("GET", "/api/v1/print/$token").status)
            val again = anonymous.page("GET", "/api/v1/print/$token")
            assertEquals(410, again.status)
            assertTrue(again.body.contains("Invoicing.PrintLink.Gone"))
            assertEquals(410, anonymous.page("GET", "/api/v1/print/unknown-${unique()}").status)
            assertFalse(again.body.contains(token), "the answer never repeats the link")
        }

        @Test
        @Trait("requirement", "I12e")
        fun `the page carries the policy, no referrer and no caching`() {
            val link = admin.post("/api/v1/invoices/${confirmed().id()}/print-link")
            val token = (link.body["url"] as String).substringAfter("/api/v1/print/")
            val page = anonymous.page("GET", "/api/v1/print/$token")
            val policy = page.headers.getFirst("Content-Security-Policy").orEmpty()
            for (part in listOf(
                "default-src 'none'",
                "style-src 'unsafe-inline'",
                "img-src data:",
                "base-uri 'none'",
                "form-action 'none'",
                "frame-ancestors 'none'",
            )) {
                assertTrue(policy.contains(part), "policy has $part: $policy")
            }
            assertEquals("no-referrer", page.headers.getFirst("Referrer-Policy"))
            assertEquals("no-store", page.headers.getFirst("Cache-Control"))
        }
    }
