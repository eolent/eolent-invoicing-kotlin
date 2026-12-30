package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.InvoicingMigrationGuard
import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentState
import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentStates
import com.eolentislabs.eolent.invoicing.contracts.InvoicingMigration
import com.eolentislabs.eolent.invoicing.contracts.LegacyInvoice
import com.eolentislabs.eolent.invoicing.contracts.LegacyLine
import com.eolentislabs.eolent.invoicing.contracts.LegacyVatRow
import com.eolentislabs.eolent.invoicing.contracts.SellerLookup
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The host holds the migration permission in these tests. */
@TestConfiguration(proxyBeanMethods = false)
class MigrationAllowed {
    @Bean
    fun migrationGuard(): InvoicingMigrationGuard = InvoicingMigrationGuard { }
}

/** What Invoicing offers other modules and the migration, on a real database (PRD K1 to K4, I15, G1 to G4, and the log of I12d). */
@SpringBootTest(
    classes = [InvoicingHost::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["eolent.invoicing.accepts-payment-state=true"],
)
@AutoConfigureRestTestClient
@Import(MigrationAllowed::class)
@ExtendWith(OutputCaptureExtension::class)
class ModuleInterfaceTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        tokens: OwnTokenIssuer,
        private val lookup: InvoiceLookup,
        private val sellers: SellerLookup,
        private val payment: InvoicePaymentState,
        private val migration: InvoicingMigration,
        private val jdbc: JdbcTemplate,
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

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(UUID.fromString(Principals.TENANT)) { block() }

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

        private fun rate() = ok(admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${unique()}", "ratePercent" to 21)))

        private fun confirmed(
            sellerId: String = seller().id(),
            taxPoint: String = "2026-11-30",
        ): Answer {
            val draft =
                ok(
                    admin.post(
                        "/api/v1/invoices",
                        mapOf(
                            "sellerId" to sellerId,
                            "customerCompanyId" to company().id(),
                            "issueDate" to "2026-12-15",
                            "taxPointDate" to taxPoint,
                            "paymentMethod" to "card",
                        ),
                    ),
                )
            val withLine =
                ok(
                    admin.post(
                        "/api/v1/invoices/${draft.id()}/lines",
                        mapOf("taxRateId" to rate().id(), "narration" to "Work", "quantity" to 1, "unitPrice" to 100),
                        draft.etag,
                    ),
                )
            return ok(admin.post("/api/v1/invoices/${draft.id()}/confirm", null, withLine.etag), 200)
        }

        private fun draftOnly(): Answer =
            ok(
                admin.post(
                    "/api/v1/invoices",
                    mapOf(
                        "sellerId" to seller().id(),
                        "customerCompanyId" to company().id(),
                        "issueDate" to "2026-12-15",
                    ),
                ),
            )

        @Test
        @Trait("requirement", "K1")
        fun `other modules read confirmed invoices by id, ids, number and tax point, never drafts`() {
            val sellerId = seller().id()
            val one = confirmed(sellerId, "2031-05-10")
            val two = confirmed(sellerId, "2031-05-20")
            val draft = draftOnly()
            val oneId = UUID.fromString(one.id())
            inTenant {
                val found = lookup.get(oneId)
                assertNotNull(found)
                assertEquals(one.body["documentNumber"], found.documentNumber)
                assertEquals("card", found.paymentMethod)
                assertFalse(found.paidAtConfirmation)
                assertTrue(found.snapshot.startsWith("{"))
                assertEquals(1, found.vatRows.size)
                assertNull(lookup.get(UUID.fromString(draft.id())), "a draft is never returned")
                val many = lookup.getMany(listOf(oneId, UUID.fromString(two.id()), UUID.fromString(draft.id())))
                assertEquals(2, many.size)
                assertEquals(listOf(oneId), lookup.search(one.body["documentNumber"] as String, 10).map { it.id }.filter { it == oneId })
                val range = lookup.listByTaxPoint(LocalDate.of(2031, 5, 1), LocalDate.of(2031, 5, 31), 10, null)
                assertEquals(setOf(oneId, UUID.fromString(two.id())), range.map { it.id }.toSet())
                assertEquals(1, lookup.listByTaxPoint(LocalDate.of(2031, 5, 15), LocalDate.of(2031, 5, 31), 10, null).size)
            }
        }

        @Test
        @Trait("requirement", "K2")
        fun `confirming publishes the event with the number and the totals`() {
            val invoice = confirmed()
            val events = jdbc.queryForList("select * from eolent_outbox").map { it.toString() }
            val mine = events.filter { it.contains("invoicing.invoice.confirmed") && it.contains(invoice.id()) }
            assertEquals(1, mine.size, "one event per confirmation: $mine")
            for (name in listOf(
                "invoiceId",
                "sellerId",
                "customerCompanyId",
                "grandTotal",
                "currency",
                "confirmedAt",
                "accountingCurrency",
                "paymentMethod",
                "paidAtConfirmation",
            )) {
                assertTrue(mine.single().contains(name), "the event carries $name")
            }
        }

        @Test
        @Trait("requirement", "K3")
        fun `the payment state is set by version and an older version changes nothing`() {
            val invoice = confirmed()
            val id = UUID.fromString(invoice.id())
            inTenant {
                assertTrue(payment.update(id, InvoicePaymentStates.PARTLY_PAID, BigDecimal("40.00"), 5))
                assertFalse(payment.update(id, InvoicePaymentStates.PAID, BigDecimal("121.00"), 5), "the same version is not newer")
                assertFalse(payment.update(id, InvoicePaymentStates.UNPAID, BigDecimal.ZERO, 4), "an older version is ignored")
                assertFailsWith<IllegalArgumentException>("too large to store") {
                    payment.update(id, InvoicePaymentStates.PAID, BigDecimal("1000000000000.00"), 6)
                }
            }
            val read = admin.get("/api/v1/invoices/${invoice.id()}")
            assertEquals("partlyPaid", read.body["paymentState"])
            assertEquals(5, (read.body["paymentStateVersion"] as Number).toInt())
            val events = jdbc.queryForList("select * from eolent_outbox").map { it.toString() }
            assertEquals(1, events.count { it.contains("invoicing.invoice.payment-state-changed") && it.contains(invoice.id()) })
        }

        @Test
        @Trait("requirement", "I15")
        fun `the payment state is absent until set, read-only, listed and paid above the total stays paid`() {
            val invoice = confirmed()
            for (name in listOf("paymentState", "paidAmount", "paymentStateVersion", "paymentStateAsOf")) {
                assertNull(invoice.body[name], "$name is absent until a module sets it")
            }
            val change = admin.patch("/api/v1/invoices/${invoice.id()}", mapOf("paymentState" to "paid"), invoice.etag)
            assertTrue(change.status in 400..499)
            inTenant { payment.update(UUID.fromString(invoice.id()), InvoicePaymentStates.PAID, BigDecimal("500.00"), 1) }
            val read = admin.get("/api/v1/invoices/${invoice.id()}")
            assertEquals("paid", read.body["paymentState"])
            assertEquals(500, (read.body["paidAmount"] as Number).toInt())
            assertNotNull(read.body["paymentStateAsOf"])
            val listed = admin.get("/api/v1/invoices?limit=200").items.single { it["id"] == invoice.id() }
            assertEquals("paid", listed["paymentState"])
            val print = admin.page("GET", "/api/v1/invoices/${invoice.id()}/print").body
            assertFalse(print.contains("paidAmount") || print.contains("500.00"), "the state is not printed")
        }

        @Test
        @Trait("requirement", "K4")
        fun `the seller lookup answers the accounting currency and whether the seller is active`() {
            val seller = seller()
            val id = UUID.fromString(seller.id())
            inTenant {
                val info = assertNotNull(sellers.get(id))
                assertEquals("CZK", info.accountingCurrency)
                assertTrue(info.isActive)
                assertNull(sellers.get(UUID.randomUUID()))
            }
            ok(admin.post("/api/v1/sellers/${seller.id()}/deactivate", null, seller.etag), 200)
            inTenant { assertFalse(assertNotNull(sellers.get(id)).isActive) }
        }

        private fun legacy(
            sellerId: String,
            customerId: String,
            rateId: UUID,
            legacyId: String,
            number: String,
            grandTotal: String = "121.00",
        ) = LegacyInvoice(
            legacyId = legacyId,
            sellerId = UUID.fromString(sellerId),
            customerCompanyId = UUID.fromString(customerId),
            documentNumber = number,
            currency = "CZK",
            issueDate = LocalDate.of(2020, 3, 1),
            taxPointDate = LocalDate.of(2020, 2, 29),
            dueDate = LocalDate.of(2020, 3, 15),
            paymentTermDays = 14,
            conversionRate = BigDecimal.ONE,
            isReverseCharge = false,
            printLanguage = "cs",
            totalLines = BigDecimal("100.00"),
            grandTotal = BigDecimal(grandTotal),
            totalLinesAccounting = BigDecimal("100.00"),
            grandTotalAccounting = BigDecimal(grandTotal),
            lines = listOf(LegacyLine(1, "Old work", BigDecimal.ONE, BigDecimal("100.00"), rateId, BigDecimal("21"))),
            vatRows =
                listOf(
                    LegacyVatRow(BigDecimal("21"), BigDecimal("100.00"), BigDecimal("21.00"), BigDecimal("100.00"), BigDecimal("21.00")),
                ),
        )

        @Test
        @Trait("requirement", "G1")
        fun `the legacy identifier is internal, unique per type and never shown`() {
            val seller = seller()
            val customer = company()
            val rate = UUID.fromString(rate().id())
            val legacyId = "OLD-${unique()}"
            val id = inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, legacyId, "L${unique()}".take(30))) }
            val api = admin.get("/api/v1/invoices/$id")
            assertEquals(200, api.status)
            assertFalse("$api.body".contains(legacyId) || api.body.keys.any { "$it".contains("legacy", ignoreCase = true) })
            inTenant { assertFalse(lookup.get(id)!!.toString().contains(legacyId)) }
            assertEquals(1, jdbc.queryForObject("select count(*) from invoicing_invoice where legacy_id = ?", Int::class.java, legacyId))
        }

        @Test
        @Trait("requirement", "G2")
        fun `the load can be repeated and refuses what it cannot load`() {
            val seller = seller()
            val customer = company()
            val rate = UUID.fromString(rate().id())
            val legacyId = "OLD-${unique()}"
            val first = inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, legacyId, "R${unique()}".take(30))) }
            val again = inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, legacyId, "R${unique()}".take(30))) }
            assertEquals(first, again, "a repeated load finds the invoice by its legacy id")
            assertEquals(first, inTenant { migration.resolveInvoice(legacyId) })
            assertNull(inTenant { migration.resolveInvoice("NEVER-${unique()}") })
            val unknownSeller = legacy(UUID.randomUUID().toString(), customer.id(), rate, "OLD-${unique()}", "S${unique()}".take(30))
            assertFailsWith<RuntimeException> { inTenant { migration.importInvoice(unknownSeller) } }
        }

        @Test
        @Trait("requirement", "G3")
        fun `a loaded invoice keeps its stored totals and the check lists the ones that differ`() {
            val seller = seller()
            val customer = company()
            val rate = UUID.fromString(rate().id())
            val exact =
                inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, "OLD-${unique()}", "E${unique()}".take(30))) }
            val off =
                inTenant {
                    migration.importInvoice(
                        legacy(seller.id(), customer.id(), rate, "OLD-${unique()}", "D${unique()}".take(30), "125.00"),
                    )
                }
            assertEquals(125, (admin.get("/api/v1/invoices/$off").body["grandTotal"] as Number).toInt(), "stored, not recomputed")
            val differing = inTenant { migration.findDifferences(200, null).items.map { it.invoiceId } }
            assertTrue(off in differing)
            assertFalse(exact in differing)
        }

        @Test
        @Trait("requirement", "G4")
        fun `a loaded invoice freezes the current parties and says it was at migration time`() {
            val seller = seller()
            val customer = company()
            val rate = UUID.fromString(rate().id())
            val id =
                inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, "OLD-${unique()}", "F${unique()}".take(30))) }
            val source =
                jdbc.queryForObject(
                    "select snapshot_source from invoicing_invoice where legacy_id is not null and document_number like 'F%' " +
                        "order by created_at desc limit 1",
                    String::class.java,
                )
            assertEquals("migration", source)
            val snapshot = inTenant { lookup.get(id)!!.snapshot }
            assertTrue(snapshot.contains(customer.body["name"] as String))
        }

        @Test
        @Trait("requirement", "N3")
        fun `a loaded document number cannot repeat for the same seller`() {
            val seller = seller()
            val customer = company()
            val rate = UUID.fromString(rate().id())
            val number = "N${unique()}".take(30)
            inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, "OLD-${unique()}", number)) }
            assertFailsWith<RuntimeException> {
                inTenant { migration.importInvoice(legacy(seller.id(), customer.id(), rate, "OLD-${unique()}", number)) }
            }
        }

        @Test
        @Trait("requirement", "I1")
        fun `a loaded invoice keeps the accounting currency of its seller at the load`() {
            val seller = seller()
            val rate = UUID.fromString(rate().id())
            val id =
                inTenant {
                    migration.importInvoice(legacy(seller.id(), company().id(), rate, "OLD-${unique()}", "A${unique()}".take(30)))
                }
            val current = admin.get("/api/v1/sellers/${seller.id()}")
            ok(admin.patch("/api/v1/sellers/${seller.id()}", mapOf("accountingCurrency" to "EUR"), current.etag), 200)
            assertEquals("CZK", inTenant { lookup.get(id)!!.accountingCurrency })
            assertEquals(
                "CZK",
                jdbc.queryForObject(
                    "select accounting_currency from invoicing_invoice where document_number = ?",
                    String::class.java,
                    admin.get("/api/v1/invoices/$id").body["documentNumber"],
                ),
            )
        }

        @Test
        @Trait("requirement", "I12d")
        fun `the link is in no log and no audit row`(output: CapturedOutput) {
            val invoice = confirmed()
            val link = ok(admin.post("/api/v1/invoices/${invoice.id()}/print-link"))
            val token = (link.body["url"] as String).substringAfter("/api/v1/print/")
            assertEquals(200, anonymous.page("GET", "/api/v1/print/$token").status)
            assertEquals(410, anonymous.page("GET", "/api/v1/print/$token").status)
            assertFalse(output.all.contains(token), "the log never holds the link")
            val tables =
                jdbc.queryForList(
                    "select table_name from information_schema.tables where table_name like '%audit%' " +
                        "and table_schema not in ('information_schema', 'pg_catalog')",
                    String::class.java,
                )
            for (table in tables) {
                assertFalse(jdbc.queryForList("select * from $table").any { it.toString().contains(token) }, "$table holds no link")
            }
        }
    }
