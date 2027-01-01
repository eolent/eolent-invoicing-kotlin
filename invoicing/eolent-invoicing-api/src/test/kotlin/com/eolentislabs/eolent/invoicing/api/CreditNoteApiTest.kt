package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val INVOICE_STAFF = "0192f000-0000-7000-8000-00000000000c"
private const val CREDIT_WRITER = "0192f000-0000-7000-8000-00000000000d"
private const val OTHER_ADMINISTRATOR = "0192f000-0000-7000-8000-00000000000e"
private const val OTHER_TENANT = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e11"

/**
 * What the credit note endpoints do over HTTP in the real pipeline: the operations (CN11), the version and idempotency rules
 * (X1, X2), permissions and the tenant boundary (X3).
 */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class CreditNoteApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val today = LocalDate.now(ZoneOffset.UTC).toString()
        private val year = LocalDate.now(ZoneOffset.UTC).year

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private class Sold(
            val seller: String,
            val invoice: String,
            val number: String,
            val line: String,
        )

        private fun unique() = UUID.randomUUID().toString()

        private fun ok(
            answer: Answer,
            status: Int = 201,
        ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

        private fun company() =
            ok(admin.post("/api/v1/companies", mapOf("name" to "Acme ${unique()}", "kind" to "legalEntity", "country" to "CZ"))).id()

        // A seller with both series and a confirmed invoice of four units at 25 and 21 %.
        private fun sell(): Sold {
            val seller = ok(admin.post("/api/v1/sellers", mapOf("companyId" to company(), "defaultCurrency" to "CZK")))
            val series =
                ok(
                    admin.post(
                        "/api/v1/sellers/${seller.id()}/series",
                        mapOf("format" to "{yyyy}{counter:0000}", "firstCounter" to 1),
                        seller.etag,
                    ),
                )
            ok(
                admin.post(
                    "/api/v1/sellers/${seller.id()}/series",
                    mapOf("format" to "CN{yyyy}{counter:000}", "firstCounter" to 1, "documentType" to "creditNote"),
                    series.etag,
                ),
            )
            val rate = ok(admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${unique()}", "ratePercent" to 21))).id()
            val draft =
                ok(
                    admin.post(
                        "/api/v1/invoices",
                        mapOf("sellerId" to seller.id(), "customerCompanyId" to company(), "issueDate" to today),
                    ),
                )
            val withLine =
                ok(
                    admin.post(
                        "/api/v1/invoices/${draft.id()}/lines",
                        mapOf("taxRateId" to rate, "narration" to "Work", "quantity" to 4, "unitPrice" to 25),
                        draft.etag,
                    ),
                )
            val confirmed = ok(admin.post("/api/v1/invoices/${draft.id()}/confirm", null, withLine.etag), 200)
            val line = (withLine.body["lines"] as List<*>).first() as Map<*, *>
            return Sold(seller.id(), draft.id(), confirmed.body["documentNumber"] as String, line["id"] as String)
        }

        private fun same(
            expected: String,
            actual: Any?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual.toString())), "expected $expected, was $actual")

        @Suppress("LongMethod") // One document through its whole life.
        @Test
        @Trait("requirement", "CN10,CN11,X1")
        fun `a credit note is created under its invoice changed confirmed and listed by its own operations`() {
            val sold = sell()
            val create = "/api/v1/invoices/${sold.invoice}/credit-notes"
            val line = mapOf("invoiceLineId" to sold.line, "quantity" to 1)
            val draft = ok(admin.post(create, mapOf("taxPointDate" to today, "lines" to listOf(line))))
            val url = "/api/v1/credit-notes/${draft.id()}"
            assertEquals(url, draft.location)
            assertEquals(sold.invoice, draft.body["correctedInvoiceId"])
            assertEquals(sold.number, draft.body["correctedDocumentNumber"])
            assertEquals("draft", draft.body["status"])
            same("-25", draft.body["totalLines"])
            same("-30.25", draft.body["grandTotal"])
            val first = (draft.body["lines"] as List<*>).first() as Map<*, *>
            assertEquals(sold.line, first["invoiceLineId"])
            same("-1", first["quantity"])
            same("-25", first["lineTotal"])

            val tag = draft.etag
            assertEquals(428, admin.patch(url, mapOf("reason" to "x"), null).status)
            assertEquals(400, admin.patch(url, mapOf("lines" to "all"), tag).status)
            assertEquals(400, admin.patch(url, mapOf("lines" to listOf(mapOf("quantity" to "one"))), tag).status)
            assertEquals(400, admin.patch(url, mapOf("lines" to null), tag).status)
            val changed =
                ok(
                    admin.patch(
                        url,
                        mapOf("reason" to "One returned", "lines" to listOf(mapOf("invoiceLineId" to sold.line, "quantity" to 2))),
                        tag,
                    ),
                    200,
                )
            assertEquals("One returned", changed.body["reason"])
            same("-60.5", changed.body["grandTotal"])
            assertEquals(412, admin.patch(url, mapOf("note" to "y"), tag).status)
            assertEquals(412, admin.post("$url/confirm", null, tag).status)
            assertEquals(428, admin.post("$url/confirm").status)

            val confirmed = ok(admin.post("$url/confirm", null, changed.etag), 200)
            assertEquals("CN${year}001", confirmed.body["documentNumber"])
            assertEquals("confirmed", confirmed.body["status"])
            same("-60.5", confirmed.body["grandTotal"])
            assertEquals(409, admin.patch(url, mapOf("note" to "z"), confirmed.etag).status)
            assertEquals(409, admin.call("DELETE", url, etag = confirmed.etag).status)

            val list =
                ok(
                    admin.get(
                        "/api/v1/credit-notes?filter[correctedInvoiceId]=${sold.invoice}&filter[status]=confirmed" +
                            "&filter[sellerId]=${sold.seller}&filter[taxPointFrom]=$today&filter[taxPointTo]=$today" +
                            "&filter[issuedFrom]=$today&q=CN$year&includeTotal=true",
                    ),
                    200,
                )
            assertEquals(1, list.body["totalCount"])
            assertEquals(confirmed.body["documentNumber"], list.items.single()["documentNumber"])
            assertEquals(sold.number, list.items.single()["correctedDocumentNumber"])
            assertEquals(0, (list.items.single()["lines"] as List<*>).size)
            val later = LocalDate.parse(today).plusDays(1)
            assertEquals(
                0,
                admin.get("/api/v1/credit-notes?filter[correctedInvoiceId]=${sold.invoice}&filter[taxPointFrom]=$later").items.size,
            )
            assertEquals(400, admin.get("/api/v1/credit-notes?filter[status]=sent").status)

            // The invoice operations neither list nor find it.
            val invoices = admin.get("/api/v1/invoices?filter[sellerId]=${sold.seller}")
            assertEquals(listOf(sold.invoice), invoices.items.map { it["id"] })
            listOf("", "/preview").forEach { assertEquals(404, admin.get("/api/v1/invoices/${draft.id()}$it").status) }
            assertEquals(404, admin.page("GET", "/api/v1/invoices/${draft.id()}/print").status)
            assertEquals(404, admin.post("/api/v1/invoices/${draft.id()}/duplicate").status)
            assertEquals(404, admin.post("/api/v1/invoices/${draft.id()}/print-link").status)
            assertEquals(404, admin.call("DELETE", "/api/v1/invoices/${draft.id()}", etag = confirmed.etag).status)
            assertEquals(404, admin.get("/api/v1/credit-notes/${sold.invoice}").status)

            // A confirmed credit note is printed and has print links.
            val printed = admin.page("GET", "$url/print")
            assertEquals(200, printed.status)
            assertTrue(sold.number in printed.body)
            val link = ok(admin.post("$url/print-link")).body["url"] as String
            val anonymous = PrincipalCaller(client, null)
            val path = java.net.URI(link).rawPath
            val opened = anonymous.page("GET", path)
            assertEquals(200, opened.status)
            assertTrue("CN${year}001" in opened.body)
            assertTrue("<strong>${sold.number}" in opened.body)
            assertEquals(410, anonymous.get(path).status)

            // The invoice and the list say what was credited against it; a draft invoice says nothing.
            val read = ok(admin.get("/api/v1/invoices/${sold.invoice}"), 200)
            same("-60.5", read.body["creditedTotal"])
            same("-60.5", read.body["creditedTotalAccounting"])
            same("121", read.body["grandTotal"])
            same("-60.5", admin.get("/api/v1/invoices?filter[sellerId]=${sold.seller}").items.single()["creditedTotal"])
            val copy = ok(admin.post("/api/v1/invoices/${sold.invoice}/duplicate"))
            assertNull(copy.body["creditedTotal"])

            // A draft is not printed.
            val unprinted = ok(admin.post(create, mapOf("taxPointDate" to today)))
            assertEquals(409, admin.page("GET", "/api/v1/credit-notes/${unprinted.id()}/print").status)
            assertEquals(409, admin.post("/api/v1/credit-notes/${unprinted.id()}/print-link").status)

            // A draft is deleted with the version.
            val other = ok(admin.post(create, mapOf("taxPointDate" to today)))
            assertEquals(204, admin.call("DELETE", "/api/v1/credit-notes/${other.id()}", etag = other.etag).status)
            assertEquals(404, admin.get("/api/v1/credit-notes/${other.id()}").status)
        }

        @Test
        @Trait("requirement", "X2")
        fun `creating and confirming a credit note again with the same key makes one and takes one number`() {
            val sold = sell()
            val create = "/api/v1/invoices/${sold.invoice}/credit-notes"
            val body = mapOf("taxPointDate" to today, "reason" to "Cancelled")
            val key = mapOf("Idempotency-Key" to unique())
            val first = ok(admin.call("POST", create, body, headers = key))
            val again = ok(admin.call("POST", create, body, headers = key))
            assertEquals(first.id(), again.id())
            val url = "/api/v1/credit-notes/${first.id()}"
            val confirm = mapOf("Idempotency-Key" to unique())
            val one = ok(admin.call("POST", "$url/confirm", etag = first.etag, headers = confirm), 200)
            val two = ok(admin.call("POST", "$url/confirm", etag = first.etag, headers = confirm), 200)
            assertEquals("CN${year}001", one.body["documentNumber"])
            assertEquals("CN${year}001", two.body["documentNumber"])
            assertEquals(1, admin.get("/api/v1/credit-notes?filter[correctedInvoiceId]=${sold.invoice}").items.size)
        }

        // A user of the tenant who holds exactly these permissions.
        private fun holding(
            principal: String,
            vararg permissions: String,
        ): PrincipalCaller {
            val role = ok(admin.post("/api/v1/roles", mapOf("name" to "role ${unique()}")))
            ok(admin.post("/api/v1/roles/${role.id()}/grants", mapOf("permissions" to permissions.toList())), 200)
            ok(admin.call("PUT", "/api/v1/users/$principal/roles/${role.id()}"), 200)
            return PrincipalCaller(client, Principals.token(tokens, principal))
        }

        @Test
        @Trait("requirement", "CN11,X3")
        fun `each credit note operation has its own permission and another tenant sees nothing`() {
            val sold = sell()
            val create = "/api/v1/invoices/${sold.invoice}/credit-notes"
            val body = mapOf("taxPointDate" to today, "reason" to "Cancelled")
            val note = ok(admin.post(create, body))
            val url = "/api/v1/credit-notes/${note.id()}"
            val tag = note.etag

            // Every permission on invoices gives none on credit notes.
            val invoicing =
                holding(
                    INVOICE_STAFF,
                    "Invoicing.Invoices.Read",
                    "Invoicing.Invoices.Create",
                    "Invoicing.Invoices.Update",
                    "Invoicing.Invoices.Delete",
                    "Invoicing.Invoices.Confirm",
                )
            assertEquals(403, invoicing.get("/api/v1/credit-notes").status)
            assertEquals(403, invoicing.get(url).status)
            assertEquals(403, invoicing.post(create, body).status)
            assertEquals(403, invoicing.patch(url, mapOf("note" to "x"), tag).status)
            assertEquals(403, invoicing.call("DELETE", url, etag = tag).status)
            assertEquals(403, invoicing.post("$url/confirm", null, tag).status)
            assertEquals(403, invoicing.page("GET", "$url/print").status)
            assertEquals(403, invoicing.post("$url/print-link").status)

            // Writing drafts does not confirm them, and confirming invoices does not confirm credit notes.
            val writer =
                holding(
                    CREDIT_WRITER,
                    "Invoicing.CreditNotes.Read",
                    "Invoicing.CreditNotes.Create",
                    "Invoicing.CreditNotes.Update",
                    "Invoicing.Invoices.Confirm",
                )
            ok(writer.get(url), 200)
            ok(writer.post(create, body))
            assertEquals(403, writer.post("$url/confirm", null, tag).status)

            val foreign =
                PrincipalCaller(
                    client,
                    tokens.issue(Caller(PrincipalKind.USER, UUID.fromString(OTHER_ADMINISTRATOR), UUID.fromString(OTHER_TENANT))),
                )
            assertEquals(404, foreign.get(url).status)
            assertEquals(404, foreign.post(create, body).status)
            assertEquals(404, foreign.patch(url, mapOf("note" to "x"), tag).status)
            assertEquals(404, foreign.call("DELETE", url, etag = tag).status)
            assertEquals(404, foreign.post("$url/confirm", null, tag).status)
            assertEquals(404, foreign.page("GET", "$url/print").status)
            assertEquals(404, foreign.post("$url/print-link").status)
            // Other tests issue documents of their own in that tenant.
            assertTrue(ok(foreign.get("/api/v1/credit-notes"), 200).items.none { it["id"] == url.substringAfterLast('/') })

            ok(admin.post("$url/confirm", null, tag), 200)
        }
    }
