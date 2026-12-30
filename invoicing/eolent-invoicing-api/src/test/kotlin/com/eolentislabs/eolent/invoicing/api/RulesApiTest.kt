package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentState
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The list filters, discounts, a customer's terms and instalments over HTTP, on a real database. */
@SpringBootTest(
    classes = [InvoicingHost::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["eolent.invoicing.accepts-payment-state=true"],
)
@AutoConfigureRestTestClient
class RulesApiTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
        private val payment: InvoicePaymentState,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val nobody = PrincipalCaller(client, Principals.token(tokens, Principals.NOBODY))
        private var counter = 0

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private class World(
            val seller: String,
            val customer: String,
            val standard: String,
            val reduced: String,
        )

        private fun unique() = "${System.nanoTime()}-${counter++}"

        private fun ok(
            answer: Answer,
            status: Int = 201,
        ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

        private fun company() = ok(admin.post("/api/v1/companies", mapOf("name" to "Co ${unique()}", "kind" to "legalEntity"))).id()

        private fun world(): World {
            val created =
                ok(
                    admin.post(
                        "/api/v1/sellers",
                        mapOf("companyId" to company(), "defaultCurrency" to "CZK", "defaultPaymentTermDays" to 14),
                    ),
                )
            ok(
                admin.post(
                    "/api/v1/sellers/${created.id()}/series",
                    mapOf("format" to "A${counter++}{yyyy}{counter:0000}", "firstCounter" to 1),
                    created.etag,
                ),
            )

            fun rate(percent: Int) = ok(admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${unique()}", "ratePercent" to percent))).id()
            return World(created.id(), company(), rate(21), rate(12))
        }

        private fun draft(
            world: World,
            issue: String = "2026-11-24",
        ) = ok(
            admin.post(
                "/api/v1/invoices",
                mapOf(
                    "sellerId" to world.seller,
                    "customerCompanyId" to world.customer,
                    "issueDate" to issue,
                    "printLanguage" to "cs",
                ),
            ),
        )

        private fun line(
            id: String,
            tag: String?,
            rate: String,
            total: Int,
        ) = ok(
            admin.post("/api/v1/invoices/$id/lines", mapOf("taxRateId" to rate, "narration" to "Work", "lineTotal" to total), tag),
        )

        private fun confirmed(
            world: World,
            total: Int,
            issue: String,
        ): String {
            val id = draft(world, issue)
            val with = line(id.id(), id.etag, world.standard, total)
            ok(admin.post("/api/v1/invoices/${id.id()}/confirm", null, with.etag), 200)
            return id.id()
        }

        private fun pay(
            id: String,
            state: String,
            paid: String,
        ) {
            TenantContext.inTenant(UUID.fromString(Principals.TENANT)) {
                payment.update(UUID.fromString(id), state, BigDecimal(paid), 1)
            }
        }

        private fun same(
            expected: String,
            actual: Any?,
        ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual.toString())), "expected $expected, was $actual")

        private fun maps(value: Any?) = (value as List<*>).map { it as Map<*, *> }

        @Test
        @Trait("requirement", "I2")
        fun `a value too large to be stored is a validation refusal also when only a product or a sum is`() {
            val largest = BigDecimal("999999999999.99")
            val over = BigDecimal("1000000000000")
            val tooMany = BigDecimal("10000000000")
            val world = world()

            fun refused(
                pointer: String,
                answer: Answer,
            ) {
                assertEquals(400, answer.status, "${answer.body}")
                assertEquals(listOf("Eolent.Validation.Invalid"), answer.codes, "${answer.body}")
                assertEquals(listOf(pointer), answer.pointers, "${answer.body}")
            }

            fun patch(
                url: String,
                body: Any,
                tag: String?,
            ) = admin.call("PATCH", url, body, tag, patch = true)

            val unit = ok(admin.post("/api/v1/units", mapOf("name" to "pcs ${unique()}"))).id()
            val product = ok(admin.post("/api/v1/products", mapOf("name" to "Widget ${unique()}", "unitId" to unit))).id()
            val group = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "Group ${unique()}"))).id()
            val list = ok(admin.post("/api/v1/price-lists", mapOf("name" to "List ${unique()}", "customerGroupId" to group))).id()
            val prices = "/api/v1/price-lists/$list/prices"
            refused("/unitPrice", admin.post(prices, mapOf("productId" to product, "unitPrice" to over)))
            val price = ok(admin.post(prices, mapOf("productId" to product, "unitPrice" to largest)))
            refused("/unitPrice", patch("/api/v1/prices/${price.id()}", mapOf("unitPrice" to over), price.etag))

            fun invoice(extra: Map<String, Any>) =
                admin.post(
                    "/api/v1/invoices",
                    mapOf("sellerId" to world.seller, "customerCompanyId" to world.customer, "issueDate" to "2026-11-24") + extra,
                )
            refused("/conversionRate", invoice(mapOf("currency" to "EUR", "conversionRate" to over)))

            val created = draft(world)
            val url = "/api/v1/invoices/${created.id()}"

            fun add(
                to: String,
                tag: String?,
                body: Map<String, Any>,
            ) = admin.post("$to/lines", mapOf("taxRateId" to world.standard, "narration" to "Work") + body, tag)

            fun priced(
                quantity: BigDecimal,
                unitPrice: BigDecimal,
            ) = mapOf("quantity" to quantity, "unitPrice" to unitPrice)
            refused("/quantity", add(url, created.etag, priced(tooMany, BigDecimal.ONE)))
            refused("/unitPrice", add(url, created.etag, priced(BigDecimal.ONE, over.negate())))
            refused("/lineTotal", add(url, created.etag, mapOf("lineTotal" to over)))
            refused("/lineTotal", add(url, created.etag, priced(BigDecimal(2), largest)))

            // The line fits; the grand total with the VAT does not.
            val added = ok(add(url, created.etag, priced(BigDecimal.ONE, largest)))
            val line = maps(added.body["lines"]).single()["id"]
            refused("/lineTotal", patch("$url/lines/$line", mapOf("quantity" to 2), added.etag))
            refused("/quantity", patch("$url/lines/$line", mapOf("quantity" to tooMany), added.etag))
            refused("/lines", admin.post("$url/confirm", null, added.etag))

            // The amounts fit in the currency of the invoice but not in the accounting currency.
            val euro = ok(invoice(mapOf("currency" to "EUR", "conversionRate" to 1000)))
            val euroUrl = "/api/v1/invoices/${euro.id()}"
            val inEuro = ok(add(euroUrl, euro.etag, priced(BigDecimal.ONE, BigDecimal("10000000000"))))
            refused("/lines", admin.post("$euroUrl/confirm", null, inEuro.etag))

            // Nothing is left to pay, but the discount itself is too large.
            val free = ok(invoice(mapOf("discountPercent" to 100)))
            val freeUrl = "/api/v1/invoices/${free.id()}"
            val one = ok(add(freeUrl, free.etag, priced(BigDecimal.ONE, largest)))
            val two = ok(add(freeUrl, one.etag, priced(BigDecimal.ONE, largest)))
            refused("/lines", admin.post("$freeUrl/confirm", null, two.etag))

            // A change of the header brings the price of the list, which makes a line too large: the caller sent no line total.
            val other = draft(world)
            val otherUrl = "/api/v1/invoices/${other.id()}"
            val listed = ok(add(otherUrl, other.etag, priced(BigDecimal(2), BigDecimal.ONE) + ("productId" to product)))
            ok(admin.call("PUT", "/api/v1/customers/${world.customer}/invoicing-settings", mapOf("customerGroupId" to group)), 200)
            refused("/lines", patch(otherUrl, mapOf("taxPointDate" to "2026-11-25"), listed.etag))
        }

        @Test
        @Trait("requirement", "L1,L2,L3,L4")
        fun `the list finds unpaid and overdue invoices and shows what is outstanding`() {
            val world = world()
            // Due 14 days after the issue date.
            val unpaid = confirmed(world, 100, "2026-10-01")
            val partly = confirmed(world, 200, "2026-11-01")
            val paid = confirmed(world, 300, "2026-10-05")
            val unknown = confirmed(world, 400, "2026-12-01")
            val draft = draft(world, "2026-10-01").id()
            pay(unpaid, "unpaid", "0")
            pay(partly, "partlyPaid", "42")
            pay(paid, "paid", "400")

            fun outstanding(id: String) = admin.get("/api/v1/invoices/$id").body["outstanding"]
            same("121", outstanding(unpaid))
            same("200", outstanding(partly))
            same("0", outstanding(paid))
            assertNull(outstanding(unknown))
            assertNull(outstanding(draft))

            val base = "/api/v1/invoices?filter[sellerId]=${world.seller}&"

            fun found(query: String) = ok(admin.get(base + query), 200).items.map { it["id"] }
            assertEquals(listOf(unpaid), found("filter[paymentState]=unpaid"))
            assertEquals(listOf(unknown), found("filter[paymentState]=unknown"))
            assertEquals(listOf(unknown, partly), found("filter[paymentState]=partlyPaid,unknown"))
            assertEquals(listOf(partly, unpaid), found("filter[unpaid]=true"))
            assertEquals(listOf(unpaid), found("filter[overdue]=true&asOf=2026-11-15"))
            assertEquals(listOf(partly, unpaid), found("filter[overdue]=true&asOf=2026-11-16"))
            // Due on 2026-10-15: not overdue on that day.
            assertEquals(emptyList(), found("filter[overdue]=true&asOf=2026-10-15"))
            // Without asOf it is today (the clock of the host is the real one).
            assertTrue(unpaid in found("filter[overdue]=true"))
            assertEquals(listOf(unpaid, paid, partly, unknown), found("sort=dueDate&filter[status]=confirmed"))
            assertEquals(listOf(unknown, partly, paid, unpaid), found("sort=-dueDate&filter[status]=confirmed"))
            assertEquals(listOf(paid, partly), found("sort=dueDate&filter[dueDate][gt]=2026-10-15&filter[dueDate][lt]=2026-12-15"))
            assertEquals(listOf(unpaid, paid), found("sort=dueDate&filter[dueDate][lte]=2026-10-19"))
            assertEquals(listOf(paid), found("filter[dueDate]=2026-10-19"))
            assertEquals(emptyList(), found("filter[dueDate][gt]=9999-12-31"))
            assertEquals(emptyList(), found("filter[dueDate][lt]=0001-01-01"))
            assertEquals(emptyList(), found("filter[overdue]=true&asOf=0001-01-01"))

            // A page after the other by the due date; the draft, due 2026-10-15 too, is in the list when no filter asks
            // about payment.
            val url = base + "sort=dueDate&limit=2&includeTotal=true"
            val seen = mutableListOf<Any?>()
            var next: String? = url
            while (next != null) {
                val page = ok(admin.get(next), 200)
                assertEquals(5, page.body["totalCount"])
                seen.addAll(page.items.map { it["id"] })
                next = (page.body["nextCursor"] as String?)?.let { "$url&cursor=$it" }
            }
            assertEquals(5, seen.toSet().size)
            assertEquals(listOf<Any?>(paid, partly, unknown), seen.drop(2))

            val wrong =
                listOf(
                    "filter[paymentState]=late",
                    "filter[unpaid]=false",
                    "filter[overdue]=1",
                    "asOf=tomorrow",
                    "asOf=2026-11-15&asOf=2026-11-16",
                    "filter[dueDate][lt]=soon",
                    "filter[dueDate]=2026-10-19,2026-10-20",
                    "filter[status]=draft,confirmed",
                    "filter[issuedFrom]=2026-10-19,2026-10-20",
                    "filter[sellerId]=0192f000-0000-7000-8000-000000000001,0192f000-0000-7000-8000-000000000002",
                    "sort=dueDate,createdAt",
                    "sort=createdAt",
                    "unknownParameter=1",
                )
            for (query in wrong) assertEquals(400, admin.get(base + query).status, query)

            // A wrong asOf refuses a write before anything is written.
            val own = admin.get("/api/v1/invoices/$draft")
            assertEquals(400, admin.patch("/api/v1/invoices/$draft?asOf=soon", mapOf("note" to "x"), own.etag).status)
            assertEquals(own.etag, admin.get("/api/v1/invoices/$draft").etag)
        }

        @Test
        @Trait("requirement", "DC1,DC2,DC3,DC4,DC5,DC6")
        fun `discounts are set shown printed duplicated and credited`() {
            val world = world()
            var current = draft(world)
            var url = "/api/v1/invoices/${current.id()}"

            fun send(
                method: String,
                path: String,
                body: Any?,
                status: Int = 200,
            ): Answer {
                val answer = ok(admin.call(method, path, body, current.etag, patch = method == "PATCH"), status)
                if (status == 200 || status == 201) current = answer
                return answer
            }

            send(
                "POST",
                "$url/lines",
                mapOf(
                    "taxRateId" to world.standard,
                    "narration" to "Chairs",
                    "quantity" to 3,
                    "unitPrice" to BigDecimal("33.33"),
                    "discountPercent" to 10,
                ),
                201,
            )
            send("POST", "$url/lines", mapOf("taxRateId" to world.reduced, "narration" to "Delivery", "lineTotal" to 50), 201)
            val typed = mapOf("taxRateId" to world.reduced, "narration" to "Typed", "lineTotal" to 5, "discountPercent" to 1)
            assertEquals(listOf<String?>("/discountPercent"), send("POST", "$url/lines", typed, 400).pointers)
            for (wrong in listOf("-1", "100.01", "1.005")) {
                send("PATCH", url, mapOf("discountPercent" to BigDecimal(wrong)), 400)
            }
            send("PATCH", url, mapOf("discountPercent" to 5))

            val preview = ok(admin.get("$url/preview"), 200)
            // 3 x 33.33 less 10 % = 89.99; less 5 % = 85.49; 50 less 5 % = 47.50.
            same("139.99", preview.body["subtotal"])
            same("132.99", preview.body["totalLines"])
            assertEquals(listOf("2.5", "4.5"), maps(preview.body["vatRows"]).map { plain(it["discount"]) })

            send("POST", "$url/confirm", null)
            val invoice = ok(admin.get(url), 200)
            same("5", invoice.body["discountPercent"])
            same("139.99", invoice.body["subtotal"])
            same("132.99", invoice.body["totalLines"])
            val first = maps(invoice.body["lines"]).first()
            same("33.33", first["unitPrice"])
            same("10", first["discountPercent"])
            same("10", first["discountAmount"])
            same("89.99", first["lineTotal"])

            val printed = admin.page("GET", "$url/print").body
            for (text in listOf("Sleva %", "Mezisoučet: 139.99", "Sleva na fakturu: 5 %", "-4.50", "85.49")) {
                assertTrue(text in printed, "$text in $printed")
            }

            val copy = ok(admin.post("$url/duplicate"))
            same("5", copy.body["discountPercent"])
            same("10", maps(copy.body["lines"]).first()["discountPercent"])
            same("89.99", maps(copy.body["lines"]).first()["lineTotal"])

            val note = ok(admin.post("$url/credit-notes", mapOf("taxPointDate" to "2026-11-24", "reason" to "Returned")))
            same("5", note.body["discountPercent"])
            same("10", maps(note.body["lines"]).first()["discountPercent"])
            same("-132.99", note.body["totalLines"])
            same(BigDecimal(invoice.body["grandTotal"].toString()).negate().toPlainString(), note.body["grandTotal"])
            assertEquals(listOf("-2.5", "-4.5"), maps(note.body["vatRows"]).map { plain(it["discount"]) })

            // A typed total takes the discount of the line away.
            current = copy
            url = "/api/v1/invoices/${copy.id()}"
            send("PATCH", "$url/lines/${maps(copy.body["lines"]).first()["id"]}", mapOf("lineTotal" to 70))
            val changed = maps(current.body["lines"]).first()
            same("0", changed["discountPercent"])
            same("70", changed["lineTotal"])
            same("0", changed["discountAmount"])
        }

        private fun plain(value: Any?) = BigDecimal(value.toString()).stripTrailingZeros().toPlainString()

        @Test
        @Trait("requirement", "CL1,CL2,CL3")
        fun `a customer's term and limit are set and kept and the credit position is asked for`() {
            val world = world()
            val url = "/api/v1/customers/${world.customer}/invoicing-settings"
            val position = "/api/v1/customers/${world.customer}/credit-position"
            var tag: String? = null

            fun put(body: Map<String, Any?>): Answer = ok(admin.call("PUT", url, body, tag), 200).also { tag = it.etag }

            put(mapOf("paymentTermDays" to 30, "creditLimit" to BigDecimal("1000.50"), "creditCurrency" to "CZK"))
            // A client that does not know the term and the limit changes neither.
            val kept = put(mapOf("invoicingEmail" to "billing@example.com"))
            assertEquals(30, kept.body["paymentTermDays"])
            same("1000.50", kept.body["creditLimit"])
            assertEquals("CZK", kept.body["creditCurrency"])
            val wrong =
                listOf(
                    mapOf("paymentTermDays" to -1),
                    mapOf("paymentTermDays" to 3651),
                    mapOf("paymentTermDays" to 1.5),
                    mapOf("paymentTermDays" to "soon"),
                    mapOf("creditLimit" to BigDecimal("-0.01")),
                    mapOf("creditLimit" to BigDecimal("1.005")),
                    mapOf("creditCurrency" to "czk"),
                    mapOf("creditLimit" to null),
                    mapOf("creditCurrency" to null),
                )
            for (body in wrong) assertEquals(400, admin.call("PUT", url, body, tag).status, "$body")

            val draft = draft(world).id()
            assertEquals("2026-12-24", admin.get("/api/v1/invoices/$draft").body["dueDate"])
            val answer = ok(admin.get("$position?draftId=$draft"), 200).body
            same("1000.50", answer["creditLimit"])
            assertEquals("CZK", answer["currency"])
            same("0", answer["openAmount"])
            same("0", answer["unknownAmount"])
            assertEquals(false, answer["otherCurrencies"])
            assertEquals(false, answer["exceeded"])

            assertEquals(404, admin.get("$position?draftId=${UUID.randomUUID()}").status)
            assertEquals(400, admin.get("$position?draftId=x").status)
            assertEquals(404, admin.get("/api/v1/customers/${UUID.randomUUID()}/credit-position").status)
            assertEquals(403, nobody.get(position).status)

            val cleared = put(mapOf("creditLimit" to null, "creditCurrency" to null, "paymentTermDays" to null))
            assertNull(cleared.body["creditLimit"])
            assertNull(cleared.body["paymentTermDays"])
            assertNull(ok(admin.get(position), 200).body["openAmount"])
        }

        @Test
        @Trait("requirement", "IP1,IP2,IP3,IP4")
        fun `instalments are set over HTTP shown printed and reduced by a credit note`() {
            val world = world()
            var current = draft(world)
            val id = current.id()
            val url = "/api/v1/invoices/$id"
            current = line(id, current.etag, world.standard, 100)

            fun send(
                method: String,
                path: String,
                body: Any?,
                status: Int = 200,
            ): Answer {
                val answer = ok(admin.call(method, path, body, current.etag, patch = method == "PATCH"), status)
                if (status == 200) current = answer
                return answer
            }

            fun set(vararg rows: Pair<String, String>) =
                mapOf("instalments" to rows.map { mapOf("dueDate" to it.first, "amount" to BigDecimal(it.second)) })

            val two = set("2026-12-01" to "60", "2027-01-01" to "61")
            val wrong =
                listOf<Map<String, Any>>(
                    set("2026-12-01" to "121"),
                    set("2026-12-01" to "60", "2026-12-01" to "61"),
                    set("2027-01-01" to "60", "2026-12-01" to "61"),
                    set("2026-11-23" to "60", "2026-12-01" to "61"),
                    set("2026-12-01" to "0", "2027-01-01" to "121"),
                    set("2026-12-01" to "0.005", "2027-01-01" to "121"),
                    set(*Array(61) { LocalDate.of(2026, 12, 1).plusDays(it.toLong()).toString() to "1" }),
                    emptyMap(),
                )
            for (body in wrong) send("PUT", "$url/instalments", body, 400)

            send("PUT", "$url/instalments", two)
            assertEquals(
                listOf<String?>("Invoicing.Invoice.DueDateFromInstalments"),
                send("PATCH", url, mapOf("dueDate" to "2027-02-01"), 400).codes,
            )
            assertEquals(
                listOf<String?>("Invoicing.Invoice.InstalmentBeforeIssueDate"),
                send("PATCH", url, mapOf("issueDate" to "2026-12-02"), 400).codes,
            )
            send("PATCH", url, mapOf("paymentMethod" to "cashOnDelivery"))
            assertEquals(listOf<String?>("Invoicing.Invoice.InstalmentsNotAllowed"), send("POST", "$url/confirm", null, 400).codes)
            send("PATCH", url, mapOf("paymentMethod" to "bankTransfer"))

            // Removed: the due date is the term again.
            send("PUT", "$url/instalments", set())
            assertEquals("2026-12-08", current.body["dueDate"])
            assertEquals(emptyList<Any>(), current.body["instalments"])

            send("PUT", "$url/instalments", two)
            send("POST", "$url/confirm", null)
            pay(id, "partlyPaid", "20")
            val invoice = ok(admin.get("$url?asOf=2026-12-02"), 200).body
            assertEquals(2, maps(invoice["instalments"]).size)
            assertEquals("2026-12-01", maps(invoice["instalments"]).first()["dueDate"])
            assertEquals("2027-01-01", invoice["dueDate"])
            same("40", invoice["amountDue"])
            assertEquals("2027-01-01", invoice["nextDueDate"])
            val overdue = "/api/v1/invoices?filter[sellerId]=${world.seller}&filter[overdue]=true&asOf=2026-12-02"
            val listed = ok(admin.get(overdue), 200).items.single()
            assertEquals(id, listed["id"])
            same("40", listed["amountDue"])

            val printed = admin.page("GET", "$url/print").body
            assertTrue("Splátky" in printed || "Spl&#225;tky" in printed, printed)
            assertTrue("<tr><td>2027-01-01</td><td class=\"n\">61.00</td></tr>" in printed, printed)

            // What is credited comes off the latest instalment; the stored schedule stays.
            val allowance = mapOf("ratePercent" to 21, "narration" to "Allowance", "amount" to 70)
            val note =
                ok(
                    admin.post(
                        "$url/credit-notes",
                        mapOf("taxPointDate" to "2026-11-24", "reason" to "Allowance", "lines" to listOf(allowance)),
                    ),
                )
            val seller = admin.get("/api/v1/sellers/${world.seller}")
            ok(
                admin.post(
                    "/api/v1/sellers/${world.seller}/series",
                    mapOf("format" to "CN${counter++}{yyyy}{counter:000}", "firstCounter" to 1, "documentType" to "creditNote"),
                    seller.etag,
                ),
            )
            ok(admin.post("/api/v1/credit-notes/${note.id()}/confirm", null, note.etag), 200)
            val credited = ok(admin.get("$url?asOf=2027-01-02"), 200).body
            // 121 less 84.70 is 36.30, all on the first instalment; 20 is paid.
            same("16.30", credited["amountDue"])
            assertEquals(2, maps(credited["instalments"]).size)
            assertNull(credited["nextDueDate"])
        }
    }
