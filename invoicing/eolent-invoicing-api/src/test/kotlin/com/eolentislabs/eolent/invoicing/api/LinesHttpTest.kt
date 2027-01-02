package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** A draft saved whole (PRD I16) and the preview of unsaved input (I17) over HTTP. */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class LinesHttpTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))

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
            val product: String,
        ) {
            val header = mapOf("sellerId" to seller, "customerCompanyId" to customer, "issueDate" to "2026-11-24")
        }

        private fun ok(
            answer: Answer,
            status: Int = 201,
        ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

        private fun unique() = UUID.randomUUID().toString().take(8)

        private fun world(): World {
            fun create(
                uri: String,
                body: Map<String, Any?>,
                etag: String? = null,
            ) = ok(admin.post(uri, body, etag))
            val company = create("/api/v1/companies", mapOf("name" to "Seller ${unique()}", "kind" to "legalEntity")).id()
            val customer = create("/api/v1/companies", mapOf("name" to "Customer ${unique()}", "kind" to "legalEntity")).id()
            val seller =
                create("/api/v1/sellers", mapOf("companyId" to company, "defaultCurrency" to "CZK", "defaultPaymentTermDays" to 14))
            create("/api/v1/sellers/${seller.id()}/series", mapOf("format" to "{yyyy}{counter:0000}", "firstCounter" to 1), seller.etag)
            val standard = create("/api/v1/tax-rates", mapOf("name" to "Standard ${unique()}", "ratePercent" to 21)).id()
            val reduced = create("/api/v1/tax-rates", mapOf("name" to "Reduced ${unique()}", "ratePercent" to 12)).id()
            val unit = create("/api/v1/units", mapOf("name" to "piece ${unique()}", "symbol" to "pc")).id()
            val product = create("/api/v1/products", mapOf("name" to "Widget ${unique()}", "unitId" to unit)).id()
            val group = create("/api/v1/customer-groups", mapOf("name" to "Retail ${unique()}")).id()
            ok(admin.call("PUT", "/api/v1/customers/$customer/invoicing-settings", mapOf("customerGroupId" to group)), 200)
            val list = create("/api/v1/price-lists", mapOf("name" to "List ${unique()}", "customerGroupId" to group)).id()
            create("/api/v1/price-lists/$list/prices", mapOf("productId" to product, "unitPrice" to BigDecimal("19.99")))
            return World(seller.id(), customer, standard, reduced, product)
        }

        private fun lines(answer: Answer) = (answer.body["lines"] as List<*>).map { it as Map<*, *> }

        private fun narrations(answer: Answer) = lines(answer).map { it["narration"] }

        private fun decimal(value: Any?) = BigDecimal(value.toString())

        private fun same(
            expected: Any?,
            actual: Any?,
        ) = assertEquals(0, decimal(expected).compareTo(decimal(actual)), "expected $expected, was $actual")

        private fun refused(answer: Answer) =
            ok(answer, 400).let { a ->
                a.codes
                    .zip(a.pointers)
                    .map { (code, pointer) -> "$code $pointer" }
                    .sorted()
            }

        @Test
        @Trait("requirement", "I16")
        fun `a draft is created and changed with all its lines in one request`() {
            val w = world()
            val draft =
                ok(
                    admin.post(
                        "/api/v1/invoices",
                        w.header +
                            (
                                "lines" to
                                    listOf(
                                        mapOf(
                                            "taxRateId" to w.standard,
                                            "narration" to "Widgets",
                                            "productId" to w.product,
                                            "quantity" to 3,
                                            "unitPrice" to 1,
                                        ),
                                        mapOf("taxRateId" to w.reduced, "narration" to "Work", "lineTotal" to 50),
                                    )
                            ),
                    ),
                )
            assertEquals(listOf("Widgets", "Work"), narrations(draft))
            // The price list wins over the price that was sent (P4).
            same("59.97", lines(draft)[0]["lineTotal"])
            val url = "/api/v1/invoices/${draft.id()}"

            val changed =
                ok(
                    admin.patch(
                        url,
                        mapOf(
                            "note" to "n",
                            "lines" to
                                listOf(
                                    mapOf("taxRateId" to w.standard, "narration" to "Delivery", "quantity" to 1, "unitPrice" to 5),
                                    mapOf(
                                        "id" to lines(draft)[1]["id"],
                                        "taxRateId" to w.reduced,
                                        "narration" to "Work done",
                                        "lineTotal" to 60,
                                    ),
                                ),
                        ),
                        draft.etag,
                    ),
                    200,
                )
            assertEquals(listOf("Delivery", "Work done"), narrations(changed))
            assertEquals(lines(draft)[1]["id"], lines(changed)[1]["id"])
            assertNotEquals(draft.etag, changed.etag)

            // Without lines they stay, and an empty list removes them.
            val header = ok(admin.patch(url, mapOf("note" to "m"), changed.etag), 200)
            assertEquals(2, lines(header).size)
            ok(admin.patch(url, mapOf("lines" to emptyList<Any>()), changed.etag), 412)
            val empty = ok(admin.patch(url, mapOf("lines" to emptyList<Any>()), header.etag), 200)
            assertEquals(0, lines(empty).size)
        }

        @Test
        @Trait("requirement", "I16")
        fun `one wrong line saves nothing and every wrong one is named`() {
            val w = world()
            val refusedCreate =
                refused(
                    admin.post(
                        "/api/v1/invoices",
                        w.header +
                            (
                                "lines" to
                                    listOf(
                                        mapOf("taxRateId" to w.standard, "narration" to "Good", "unitPrice" to 1),
                                        mapOf("taxRateId" to w.standard, "narration" to "", "quantity" to 0, "unitPrice" to 1),
                                        mapOf("taxRateId" to w.standard, "narration" to "Typed", "quantity" to "two"),
                                        null,
                                        mapOf(
                                            "id" to UUID.randomUUID().toString(),
                                            "taxRateId" to w.standard,
                                            "narration" to "Foreign",
                                            "unitPrice" to 1,
                                        ),
                                    )
                            ),
                    ),
                )
            assertEquals(
                listOf("/lines/1/narration", "/lines/1/quantity", "/lines/2/quantity", "/lines/3", "/lines/4/id"),
                refusedCreate.map { it.substringAfter(' ') }.sorted(),
            )
            assertEquals(0, ok(admin.get("/api/v1/invoices?filter[customerCompanyId]=${w.customer}"), 200).items.size)

            val one = mapOf("taxRateId" to w.standard, "narration" to "a", "unitPrice" to 1)
            val draft = ok(admin.post("/api/v1/invoices", w.header + ("lines" to listOf(one))))
            val url = "/api/v1/invoices/${draft.id()}"
            val line = mapOf("id" to lines(draft)[0]["id"], "taxRateId" to w.standard, "narration" to "a", "unitPrice" to 2)
            assertEquals(
                listOf("Eolent.Validation.Duplicate /lines/0/id", "Eolent.Validation.Duplicate /lines/1/id"),
                refused(admin.patch(url, mapOf("lines" to listOf(line, line)), draft.etag)),
            )
            assertEquals(
                listOf("Eolent.Validation.Invalid /lines"),
                refused(admin.patch(url, mapOf("lines" to null), draft.etag)),
            )
            assertEquals(
                listOf("Eolent.Validation.OutOfRange /lines"),
                refused(admin.patch(url, mapOf("lines" to List(501) { mapOf("narration" to "x") }), draft.etag)),
            )
            same("1", lines(ok(admin.get(url), 200))[0]["unitPrice"])
        }

        @Test
        @Trait("requirement", "I17")
        fun `the preview of unsaved input says what the save then stores and writes nothing`() {
            val w = world()
            val body =
                w.header +
                    mapOf(
                        "discountPercent" to 10,
                        "lines" to
                            listOf(
                                mapOf("taxRateId" to w.standard, "narration" to "Widgets", "productId" to w.product, "quantity" to 3),
                                mapOf(
                                    "taxRateId" to w.reduced,
                                    "narration" to "Work",
                                    "quantity" to BigDecimal("1.5"),
                                    "unitPrice" to BigDecimal("10.01"),
                                    "discountPercent" to 5,
                                ),
                                mapOf("taxRateId" to w.reduced, "narration" to "Fee", "lineTotal" to 7),
                                // A price list wins over a typed total too (P4).
                                mapOf("taxRateId" to w.standard, "narration" to "Listed", "productId" to w.product, "lineTotal" to 5),
                            ),
                    )
            val preview = ok(admin.post("/api/v1/invoices/actions/preview", body), 200)
            assertEquals(0, ok(admin.get("/api/v1/invoices?filter[customerCompanyId]=${w.customer}"), 200).items.size)

            val draft = ok(admin.post("/api/v1/invoices", body))
            val url = "/api/v1/invoices/${draft.id()}"
            val saved = ok(admin.get("$url/preview"), 200)
            for (name in listOf("subtotal", "totalLines", "grandTotal", "totalLinesAccounting", "grandTotalAccounting")) {
                same(saved.body[name], preview.body[name])
            }
            for ((previewed, line) in lines(preview).zip(lines(draft))) {
                same(line["lineTotal"], previewed["lineTotal"])
                same(line["discountAmount"], previewed["discountAmount"])
            }

            // Of a saved invoice, without lines: the stored ones. No version moves.
            val again = ok(admin.post("/api/v1/invoices/actions/preview", mapOf("id" to draft.id())), 200)
            same(saved.body["grandTotal"], again.body["grandTotal"])
            assertEquals(draft.etag, ok(admin.get(url), 200).etag)
        }

        @Test
        @Trait("requirement", "I17")
        fun `unfinished input is previewed and what cannot be read is refused`() {
            val w = world()
            val preview =
                ok(
                    admin.post(
                        "/api/v1/invoices/actions/preview",
                        mapOf(
                            "sellerId" to w.seller,
                            "customerCompanyId" to "",
                            "issueDate" to "",
                            "lines" to
                                listOf(
                                    mapOf("narration" to ""),
                                    mapOf("taxRateId" to w.standard, "quantity" to 2, "unitPrice" to 3),
                                    mapOf("taxRateId" to w.standard, "quantity" to 0, "unitPrice" to 3),
                                ),
                        ),
                    ),
                    200,
                )
            assertNull(lines(preview)[0]["lineTotal"])
            same("6", lines(preview)[1]["lineTotal"])
            assertNull(lines(preview)[2]["lineTotal"])
            same("7.26", preview.body["grandTotal"])

            assertEquals(
                listOf("Eolent.Validation.Invalid /lines/0/quantity"),
                refused(admin.post("/api/v1/invoices/actions/preview", mapOf("lines" to listOf(mapOf("quantity" to "2"))))),
            )
            ok(admin.post("/api/v1/invoices/actions/preview", mapOf("id" to UUID.randomUUID().toString())), 404)
            val foreign = mapOf("id" to UUID.randomUUID().toString())
            assertEquals(
                listOf("Eolent.Validation.UnknownValue /lines/0/id"),
                refused(admin.post("/api/v1/invoices/actions/preview", mapOf("lines" to listOf(foreign)))),
            )
        }

        @Test
        @Trait("requirement", "I16")
        fun `500 ordinary lines fit the limits of a request with an Idempotency-Key`() {
            val w = world()
            val many = List(500) { mapOf("taxRateId" to w.standard, "narration" to "Work on day $it", "quantity" to 2, "unitPrice" to 100) }
            val key = mapOf("Idempotency-Key" to UUID.randomUUID().toString())
            val first = ok(admin.call("POST", "/api/v1/invoices", w.header + ("lines" to many), headers = key))
            val repeated = ok(admin.call("POST", "/api/v1/invoices", w.header + ("lines" to many), headers = key))
            assertEquals(first.id(), repeated.id())
        }
    }
