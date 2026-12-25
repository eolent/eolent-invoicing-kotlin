package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rules of the PRD over HTTP, on a real database, as the seeded administrator. */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class RulesTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val nobody = PrincipalCaller(client, Principals.token(tokens, Principals.NOBODY))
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

        private fun company() = ok(admin.post("/api/v1/companies", mapOf("name" to "Co ${unique()}", "kind" to "legalEntity")))

        private fun seller(): Answer {
            val created = ok(admin.post("/api/v1/sellers", mapOf("companyId" to company().id(), "defaultCurrency" to "CZK")))
            return ok(
                admin.post(
                    "/api/v1/sellers/${created.id()}/series",
                    mapOf("format" to "{yyyy}{counter:0000}", "firstCounter" to 1),
                    created.etag,
                ),
            )
        }

        private fun rate(
            percent: Number = 21,
            name: String = "VAT ${unique()}",
        ) = ok(admin.post("/api/v1/tax-rates", mapOf("name" to name, "ratePercent" to percent)))

        private fun draft(
            sellerId: String,
            extra: Map<String, Any?> = emptyMap(),
        ) = ok(
            admin.post(
                "/api/v1/invoices",
                mapOf("sellerId" to sellerId, "customerCompanyId" to company().id(), "issueDate" to "2026-12-15") + extra,
            ),
        )

        private fun withLine(
            invoice: Answer,
            rateId: String,
            price: Int = 100,
        ) = ok(
            admin.post(
                "/api/v1/invoices/${invoice.id()}/lines",
                mapOf("taxRateId" to rateId, "narration" to "Work", "quantity" to 1, "unitPrice" to price),
                invoice.etag,
            ),
        )

        private fun confirm(invoice: Answer) = ok(admin.post("/api/v1/invoices/${invoice.id()}/confirm", null, invoice.etag), 200)

        private fun confirmedInvoice(
            sellerId: String = seller().id(),
            extra: Map<String, Any?> = emptyMap(),
        ) = confirm(withLine(draft(sellerId, extra), rate().id()))

        @Test
        @Trait("requirement", "N3")
        fun `two invoices of one seller never share a document number`() {
            val sellerId = seller().id()
            val numbers = (1..3).map { confirmedInvoice(sellerId).body["documentNumber"] }
            assertEquals(3, numbers.toSet().size, "$numbers")
        }

        @Test
        @Trait("requirement", "C2")
        fun `a customer group is never deleted, and one that price lists use is not even deactivated`() {
            val group = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "Group ${unique()}")))
            ok(admin.post("/api/v1/price-lists", mapOf("name" to "List ${unique()}", "customerGroupId" to group.id())))
            assertTrue(admin.call("DELETE", "/api/v1/customer-groups/${group.id()}").status in listOf(404, 405))
            val inUse = admin.post("/api/v1/customer-groups/${group.id()}/deactivate", null, group.etag)
            assertEquals(400, inUse.status)
            assertEquals(listOf("Invoicing.CustomerGroup.InUse"), inUse.codes)
            val free = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "Free ${unique()}")))
            ok(admin.post("/api/v1/customer-groups/${free.id()}/deactivate", null, free.etag), 200)
            assertEquals(400, admin.post("/api/v1/customer-groups", mapOf("name" to "x".repeat(256))).status)
        }

        @Test
        @Trait("requirement", "T1")
        fun `tax rates are limited, never deleted and grouped by percent in the VAT`() {
            assertEquals(400, admin.post("/api/v1/tax-rates", mapOf("name" to "x ${unique()}", "ratePercent" to 100.5)).status)
            assertEquals(400, admin.post("/api/v1/tax-rates", mapOf("name" to "x ${unique()}", "ratePercent" to 12.345)).status)
            assertEquals(400, admin.post("/api/v1/tax-rates", mapOf("name" to "x ${unique()}", "ratePercent" to -1)).status)
            val a = rate(12)
            val b = rate(12)
            var invoice = draft(seller().id())
            invoice = withLine(invoice, a.id())
            invoice = withLine(invoice, b.id())
            val confirmed = confirm(invoice)
            assertEquals(1, (confirmed.body["vatRows"] as List<*>).size, "two tax rates of one percent give one VAT row")
            assertTrue(admin.call("DELETE", "/api/v1/tax-rates/${a.id()}").status in listOf(404, 405))
        }

        @Test
        @Trait("requirement", "U1")
        fun `a unit in use by a product is never deleted`() {
            val unit = ok(admin.post("/api/v1/units", mapOf("name" to "kg ${unique()}")))
            ok(admin.post("/api/v1/products", mapOf("name" to "P ${unique()}", "unitId" to unit.id())))
            assertTrue(admin.call("DELETE", "/api/v1/units/${unit.id()}").status in listOf(404, 405))
            assertEquals(200, admin.get("/api/v1/units/${unit.id()}").status)
        }

        @Test
        @Trait("requirement", "P1")
        fun `a product has an active unit and a SKU that is unique within the tenant`() {
            val unit = ok(admin.post("/api/v1/units", mapOf("name" to "pc ${unique()}")))
            val sku = "SKU-${unique()}"
            ok(admin.post("/api/v1/products", mapOf("name" to "A ${unique()}", "sku" to sku, "unitId" to unit.id())))
            assertEquals(400, admin.post("/api/v1/products", mapOf("name" to "B ${unique()}", "sku" to sku, "unitId" to unit.id())).status)
            ok(admin.post("/api/v1/products", mapOf("name" to "C ${unique()}", "unitId" to unit.id())))
            ok(admin.post("/api/v1/products", mapOf("name" to "D ${unique()}", "unitId" to unit.id())))
            val off = ok(admin.post("/api/v1/units", mapOf("name" to "off ${unique()}")))
            ok(admin.post("/api/v1/units/${off.id()}/deactivate", null, off.etag), 200)
            assertEquals(400, admin.post("/api/v1/products", mapOf("name" to "E ${unique()}", "unitId" to off.id())).status)
        }

        @Test
        @Trait("requirement", "P2")
        fun `a price list has one group, ordered dates and is not deleted while it has prices`() {
            val group = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "G ${unique()}")))
            val body = mapOf("name" to "L ${unique()}", "customerGroupId" to group.id())
            assertEquals(
                400,
                admin.post("/api/v1/price-lists", body + mapOf("validFrom" to "2026-12-31", "validTo" to "2026-01-01")).status,
            )
            val open = ok(admin.post("/api/v1/price-lists", body + mapOf("validFrom" to "2026-01-01")))
            assertNull(open.body["validTo"], "an open end is open")
            val unit = ok(admin.post("/api/v1/units", mapOf("name" to "u ${unique()}")))
            val product = ok(admin.post("/api/v1/products", mapOf("name" to "P ${unique()}", "unitId" to unit.id())))
            val price =
                ok(
                    admin.post(
                        "/api/v1/price-lists/${open.id()}/prices",
                        mapOf(
                            "productId" to product.id(),
                            "currency" to "CZK",
                            "unitPrice" to 10,
                        ),
                    ),
                )
            val refused = admin.call("DELETE", "/api/v1/price-lists/${open.id()}", etag = open.etag)
            assertTrue(refused.status in 400..499 && refused.status != 404, "refused: ${refused.status} ${refused.body}")
            ok(admin.call("DELETE", "/api/v1/prices/${price.id()}", etag = price.etag), 204)
            val gone = admin.get("/api/v1/price-lists/${open.id()}")
            val deleted = admin.call("DELETE", "/api/v1/price-lists/${open.id()}", etag = gone.etag)
            assertEquals(204, deleted.status, "${deleted.body}")
        }

        @Test
        @Trait("requirement", "I3a")
        fun `reverse charge changes no arithmetic and the page says so`() {
            val sellerId = seller().id()
            val plain = confirmedInvoice(sellerId, mapOf("printLanguage" to "cs"))
            val reverse = confirmedInvoice(sellerId, mapOf("printLanguage" to "cs", "isReverseCharge" to true))
            assertEquals(plain.body["grandTotal"], reverse.body["grandTotal"])
            assertEquals(plain.body["vatRows"], reverse.body["vatRows"])
            val text = admin.page("GET", "/api/v1/invoices/${reverse.id()}/print").body
            assertTrue(text.contains("přenesená daňová povinnost"))
            assertTrue(!admin.page("GET", "/api/v1/invoices/${plain.id()}/print").body.contains("přenesená daňová povinnost"))
        }

        @Test
        @Trait("requirement", "I4")
        fun `the snapshot of the parties does not change when the company does`() {
            val customer = company()
            val invoice =
                confirm(
                    withLine(
                        ok(
                            admin.post(
                                "/api/v1/invoices",
                                mapOf(
                                    "sellerId" to seller().id(),
                                    "customerCompanyId" to customer.id(),
                                    "issueDate" to "2026-12-15",
                                    "printLanguage" to "en",
                                ),
                            ),
                        ),
                        rate().id(),
                    ),
                )
            val before = admin.page("GET", "/api/v1/invoices/${invoice.id()}/print").body
            val name = customer.body["name"] as String
            assertTrue(before.contains(name))
            ok(admin.patch("/api/v1/companies/${customer.id()}", mapOf("name" to "Renamed ${unique()}"), customer.etag), 200)
            assertEquals(before, admin.page("GET", "/api/v1/invoices/${invoice.id()}/print").body)
        }

        @Test
        @Trait("requirement", "I6")
        fun `any invoice is duplicated into a new draft without a number`() {
            val source = confirmedInvoice()
            val copy = ok(admin.post("/api/v1/invoices/${source.id()}/duplicate"))
            assertNotEquals(source.id(), copy.id())
            assertEquals("draft", copy.body["status"])
            assertNull(copy.body["documentNumber"])
            assertEquals(1, (copy.body["lines"] as List<*>).size)
            assertEquals(LocalDate.now(java.time.ZoneOffset.UTC).toString().take(7), (copy.body["issueDate"] as String).take(7))
            assertEquals(source.body["customerCompanyId"], copy.body["customerCompanyId"])
        }

        @Test
        @Trait("requirement", "I7")
        fun `a preview saves nothing and takes no number`() {
            val created = withLine(draft(seller().id()), rate().id(), 50)
            val preview = admin.get("/api/v1/invoices/${created.id()}/preview")
            assertEquals(200, preview.status)
            val after = admin.get("/api/v1/invoices/${created.id()}")
            assertNull(after.body["documentNumber"])
            assertEquals(created.etag, after.etag)
            val confirmed = confirmedInvoice()
            assertEquals(200, admin.get("/api/v1/invoices/${confirmed.id()}/preview").status)
        }

        @Test
        @Trait("requirement", "I8")
        fun `the dates default from the issue date and the payment term`() {
            val sellerId = seller().id()
            val defaults = draft(sellerId, mapOf("paymentTermDays" to 14))
            assertEquals("2026-12-29", defaults.body["dueDate"])
            assertEquals("2026-11-30", defaults.body["taxPointDate"])
            val given = draft(sellerId, mapOf("paymentTermDays" to 14, "dueDate" to "2027-01-31", "taxPointDate" to "2026-12-01"))
            assertEquals("2027-01-31", given.body["dueDate"])
            assertEquals("2026-12-01", given.body["taxPointDate"])
        }

        @Test
        @Trait("requirement", "I9")
        fun `a deactivated tax rate or customer cannot be used`() {
            val rate = rate()
            ok(admin.post("/api/v1/tax-rates/${rate.id()}/deactivate", null, rate.etag), 200)
            val invoice = draft(seller().id())
            val refused =
                admin.post(
                    "/api/v1/invoices/${invoice.id()}/lines",
                    mapOf("taxRateId" to rate.id(), "narration" to "x", "quantity" to 1, "unitPrice" to 1),
                    invoice.etag,
                )
            assertTrue(refused.status in 400..499, "${refused.status} ${refused.body}")

            val customer = company()
            val another =
                withLine(
                    ok(
                        admin.post(
                            "/api/v1/invoices",
                            mapOf(
                                "sellerId" to seller().id(),
                                "customerCompanyId" to customer.id(),
                                "issueDate" to "2026-12-15",
                            ),
                        ),
                    ),
                    rate().id(),
                )
            ok(admin.post("/api/v1/companies/${customer.id()}/deactivate", null, customer.etag), 200)
            val confirm = admin.post("/api/v1/invoices/${another.id()}/confirm", null, another.etag)
            assertTrue(confirm.status in 400..499, "${confirm.status} ${confirm.body}")
        }

        @Test
        @Trait("requirement", "I13")
        fun `the payment method comes from the seller, is one of the known and is kept`() {
            val seller = seller()
            val plain = draft(seller.id())
            assertEquals("bankTransfer", plain.body["paymentMethod"])
            ok(admin.patch("/api/v1/sellers/${seller.id()}", mapOf("defaultPaymentMethod" to "cash"), seller.etag), 200)
            val cash = draft(seller.id())
            assertEquals("cash", cash.body["paymentMethod"])
            assertEquals(
                400,
                admin
                    .post(
                        "/api/v1/invoices",
                        mapOf(
                            "sellerId" to seller.id(),
                            "customerCompanyId" to company().id(),
                            "issueDate" to "2026-12-15",
                            "paymentMethod" to "gold",
                        ),
                    ).status,
            )
            val confirmed = confirm(withLine(cash, rate().id()))
            assertEquals("cash", confirmed.body["paymentMethod"])
        }

        @Test
        @Trait("requirement", "X1")
        fun `a change without the version, or with an old one, is refused`() {
            val unit = ok(admin.post("/api/v1/units", mapOf("name" to "u ${unique()}")))
            assertEquals(428, admin.patch("/api/v1/units/${unit.id()}", mapOf("name" to "v ${unique()}"), null).status)
            ok(admin.patch("/api/v1/units/${unit.id()}", mapOf("name" to "v ${unique()}"), unit.etag), 200)
            assertEquals(412, admin.patch("/api/v1/units/${unit.id()}", mapOf("name" to "w ${unique()}"), unit.etag).status)
            val invoice = draft(seller().id())
            assertEquals(428, admin.patch("/api/v1/invoices/${invoice.id()}", mapOf("note" to "n"), null).status)
        }

        @Test
        @Trait("requirement", "X3")
        fun `a caller without the permission sees nothing and one with it sees every seller`() {
            val one = confirmedInvoice()
            val two = confirmedInvoice()
            val ids = admin.get("/api/v1/invoices?limit=200").items.map { it["id"] }
            assertTrue(one.id() in ids && two.id() in ids, "invoices of two sellers are listed together")
            assertEquals(403, nobody.get("/api/v1/invoices/${one.id()}").status)
            assertNotNull(one.body["sellerId"])
        }
    }
