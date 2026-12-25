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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invoicing over HTTP, on a real database, as the seeded administrator (who holds every permission of the installed modules). */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class InvoicingApiTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val nobody = PrincipalCaller(client, Principals.token(tokens, Principals.NOBODY))
        private val anonymous = PrincipalCaller(client, null)
        private var counter = 0

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun unique() = "${System.nanoTime()}-${counter++}"

        private fun company(name: String = "Acme ${unique()}") =
            admin
                .post(
                    "/api/v1/companies",
                    mapOf("name" to name, "kind" to "legalEntity"),
                ).also { assertEquals(201, it.status, "${it.body}") }

        private fun seller(): Answer {
            val created =
                admin.post("/api/v1/sellers", mapOf("companyId" to company().id(), "defaultCurrency" to "CZK")).also {
                    assertEquals(201, it.status, "${it.body}")
                }
            val withSeries =
                admin.post(
                    "/api/v1/sellers/${created.id()}/series",
                    mapOf("format" to "{yyyy}{counter:0000}", "firstCounter" to 1),
                    created.etag,
                )
            assertEquals(201, withSeries.status, "${withSeries.body}")
            return withSeries
        }

        private fun taxRate(percent: Int = 21) =
            admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${unique()}", "ratePercent" to percent)).also {
                assertEquals(201, it.status, "${it.body}")
            }

        private fun draft(sellerId: String): Answer =
            admin
                .post(
                    "/api/v1/invoices",
                    mapOf("sellerId" to sellerId, "customerCompanyId" to company().id(), "issueDate" to "2026-12-01"),
                ).also { assertEquals(201, it.status, "${it.body}") }

        @Test
        @Trait("requirement", "I3")
        fun `a draft is built with lines under If-Match, confirmed and then final`() {
            val seller = seller()
            val rate = taxRate()
            val created = draft(seller.id())
            assertEquals("/api/v1/invoices/${created.id()}", created.location)
            assertEquals("draft", created.body["status"])
            assertNull(created.body["documentNumber"])

            val withLine =
                admin.post(
                    "/api/v1/invoices/${created.id()}/lines",
                    mapOf("taxRateId" to rate.id(), "narration" to "Work", "quantity" to 2, "unitPrice" to 100),
                    created.etag,
                )
            assertEquals(201, withLine.status, "${withLine.body}")
            assertEquals(1, (withLine.body["lines"] as List<*>).size)

            val preview = admin.get("/api/v1/invoices/${created.id()}/preview")
            assertEquals(200, preview.status)
            assertEquals(200, (preview.body["totalLines"] as Number).toInt())
            assertEquals(242, (preview.body["grandTotal"] as Number).toInt())

            val stale = admin.post("/api/v1/invoices/${created.id()}/confirm", null, created.etag)
            assertEquals(412, stale.status, "the version changed with the line")
            val missing = admin.post("/api/v1/invoices/${created.id()}/confirm")
            assertEquals(428, missing.status)

            val confirmed = admin.post("/api/v1/invoices/${created.id()}/confirm", null, withLine.etag)
            assertEquals(200, confirmed.status, "${confirmed.body}")
            assertEquals("confirmed", confirmed.body["status"])
            assertEquals(
                "${java.time.Year.now(java.time.ZoneOffset.UTC).value}".length + 4,
                (confirmed.body["documentNumber"] as String).length,
            )
            assertEquals(1, (confirmed.body["vatRows"] as List<*>).size)

            val change = admin.patch("/api/v1/invoices/${created.id()}", mapOf("note" to "late"), confirmed.etag)
            assertEquals(409, change.status)
            assertEquals("Invoicing.Invoice.NotDraft", change.body["code"], "${change.body}")
            assertEquals(409, admin.call("DELETE", "/api/v1/invoices/${created.id()}", etag = confirmed.etag).status)
        }

        @Test
        @Trait("requirement", "I5")
        fun `a draft is changed by merge patch and deleted with its lines`() {
            val seller = seller()
            val created = draft(seller.id())
            val changed = admin.patch("/api/v1/invoices/${created.id()}", mapOf("note" to "hello", "paymentTermDays" to 7), created.etag)
            assertEquals(200, changed.status, "${changed.body}")
            assertEquals("hello", changed.body["note"])
            assertEquals(7, changed.body["paymentTermDays"])
            val cleared = admin.patch("/api/v1/invoices/${created.id()}", mapOf("note" to null), changed.etag)
            assertNull(cleared.body["note"])
            val wrongType = admin.patch("/api/v1/invoices/${created.id()}", mapOf("isReverseCharge" to "yes"), cleared.etag)
            assertEquals(400, wrongType.status, "${wrongType.body}")
            val deleted = admin.call("DELETE", "/api/v1/invoices/${created.id()}", etag = cleared.etag)
            assertEquals(204, deleted.status)
            assertEquals(404, admin.get("/api/v1/invoices/${created.id()}").status)
        }

        @Test
        @Trait("requirement", "I10")
        fun `invoices are listed newest first, filtered and found by their id in the cursor`() {
            val seller = seller()
            val first = draft(seller.id())
            val second = draft(seller.id())
            val list = admin.get("/api/v1/invoices?filter[sellerId]=${seller.id()}&limit=1&includeTotal=true")
            assertEquals(200, list.status, "${list.body}")
            assertEquals(second.id(), list.items.single()["id"])
            assertEquals(2, list.body["totalCount"])
            assertEquals(emptyList<Any>(), list.items.single()["lines"])
            val next = admin.get("/api/v1/invoices?filter[sellerId]=${seller.id()}&limit=1&cursor=${list.body["nextCursor"]}")
            assertEquals(first.id(), next.items.single()["id"])
            assertNull(next.body["nextCursor"])
            assertEquals(400, admin.get("/api/v1/invoices?filter[status]=weird").status)
            assertEquals(0, admin.get("/api/v1/invoices?filter[sellerId]=${seller.id()}&filter[status]=confirmed").items.size)
            assertEquals(400, admin.get("/api/v1/invoices?sort=createdAt").status)
        }

        @Test
        @Trait("requirement", "C1")
        fun `a unit and a group are created, renamed, deactivated and listed on request`() {
            val unit = admin.post("/api/v1/units", mapOf("name" to "kg ${unique()}"))
            assertEquals(201, unit.status, "${unit.body}")
            val renamed = admin.patch("/api/v1/units/${unit.id()}", mapOf("name" to "piece ${unique()}"), unit.etag)
            assertEquals(200, renamed.status)
            val off = admin.post("/api/v1/units/${unit.id()}/deactivate", null, renamed.etag)
            assertEquals("deactivated", off.body["status"])
            assertTrue(admin.get("/api/v1/units").items.none { it["id"] == unit.id() })
            assertTrue(admin.get("/api/v1/units?includeDeactivated=true").items.any { it["id"] == unit.id() })
            assertEquals(400, admin.post("/api/v1/units", mapOf("name" to renamed.body["name"])).status, "a name is unique")
        }

        @Test
        @Trait("requirement", "P5")
        fun `a price list price is found for the customer group of the invoice`() {
            val seller = seller()
            val customer = company().id()
            val group = admin.post("/api/v1/customer-groups", mapOf("name" to "VIP ${unique()}"))
            assertEquals(
                200,
                admin
                    .call(
                        "PUT",
                        "/api/v1/customers/$customer/invoicing-settings",
                        mapOf(
                            "customerGroupId" to group.id(),
                            "invoicingEmail" to "a@b.cz",
                        ),
                    ).status,
            )
            val settings = admin.get("/api/v1/customers/$customer/invoicing-settings")
            assertEquals(group.id(), settings.body["customerGroupId"])
            val stale =
                admin.call(
                    "PUT",
                    "/api/v1/customers/$customer/invoicing-settings",
                    mapOf(
                        "customerGroupId" to null,
                        "invoicingEmail" to null,
                    ),
                )
            assertEquals(428, stale.status, "changing existing settings needs If-Match")

            val unit = admin.post("/api/v1/units", mapOf("name" to "ks ${unique()}"))
            val product = admin.post("/api/v1/products", mapOf("name" to "Thing", "sku" to "S-${unique()}", "unitId" to unit.id()))
            assertEquals(201, product.status, "${product.body}")
            val list =
                admin.post(
                    "/api/v1/price-lists",
                    mapOf(
                        "name" to "L ${unique()}",
                        "customerGroupId" to group.id(),
                        "validFrom" to null,
                        "validTo" to null,
                    ),
                )
            assertEquals(201, list.status, "${list.body}")
            val price =
                admin.post(
                    "/api/v1/price-lists/${list.id()}/prices",
                    mapOf(
                        "productId" to product.id(),
                        "currency" to "CZK",
                        "unitPrice" to 50,
                    ),
                )
            assertEquals(201, price.status, "${price.body}")

            val invoice =
                admin.post(
                    "/api/v1/invoices",
                    mapOf(
                        "sellerId" to seller.id(),
                        "customerCompanyId" to customer,
                        "issueDate" to "2026-12-01",
                    ),
                )
            val found = admin.get("/api/v1/invoices/${invoice.id()}/price?productId=${product.id()}")
            assertEquals(true, found.body["found"])
            assertEquals(50, (found.body["unitPrice"] as Number).toInt())
            assertEquals(list.id(), found.body["priceListId"])
            assertEquals(false, admin.get("/api/v1/invoices/${invoice.id()}/price?productId=${java.util.UUID.randomUUID()}").body["found"])
            assertEquals(400, admin.get("/api/v1/invoices/${invoice.id()}/price?productId=nope").status)
        }

        @Test
        fun `a seller takes bank accounts and a default one`() {
            val seller = seller()
            val one =
                admin.post(
                    "/api/v1/sellers/${seller.id()}/bank-accounts",
                    mapOf(
                        "name" to "Main",
                        "iban" to "CZ6508000000192000145399",
                    ),
                    seller.etag,
                )
            assertEquals(201, one.status, "${one.body}")
            val accounts = one.body["bankAccounts"] as List<*>
            assertEquals(true, (accounts.single() as Map<*, *>)["isDefault"], "the first account is the default")
            val two =
                admin.post(
                    "/api/v1/sellers/${seller.id()}/bank-accounts",
                    mapOf("name" to "Second", "accountNumber" to "123/0800"),
                    one.etag,
                )
            val second = ((two.body["bankAccounts"] as List<*>).last() as Map<*, *>)["id"]
            val made = admin.post("/api/v1/sellers/${seller.id()}/bank-accounts/$second/make-default", null, two.etag)
            assertEquals(200, made.status, "${made.body}")
            assertEquals(listOf(false, true), (made.body["bankAccounts"] as List<*>).map { (it as Map<*, *>)["isDefault"] })
            assertNotNull(made.etag)
        }

        @Test
        fun `a tax rate is created and changed with its version`() {
            val rate = taxRate(15)
            val changed = admin.patch("/api/v1/tax-rates/${rate.id()}", mapOf("ratePercent" to 12, "isStandard" to true), rate.etag)
            assertEquals(200, changed.status, "${changed.body}")
            assertEquals(true, changed.body["isStandard"])
            assertEquals(412, admin.patch("/api/v1/tax-rates/${rate.id()}", mapOf("ratePercent" to 10), rate.etag).status)
            assertEquals(404, admin.get("/api/v1/tax-rates/not-an-id").status)
        }

        @Test
        fun `the operations need a signed-in caller who holds the permission`() {
            assertEquals(401, anonymous.get("/api/v1/invoices").status)
            assertEquals(403, nobody.get("/api/v1/invoices").status)
            assertEquals(403, nobody.post("/api/v1/tax-rates", mapOf("name" to "x", "ratePercent" to 1)).status)
            assertEquals(403, nobody.get("/api/v1/tax-rates").status)
        }
    }
