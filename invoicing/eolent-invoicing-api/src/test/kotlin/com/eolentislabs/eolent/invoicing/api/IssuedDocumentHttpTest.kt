package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.files.contracts.FileOwner
import com.eolentislabs.eolent.files.contracts.FileUpload
import com.eolentislabs.eolent.files.contracts.RecordFileService
import com.eolentislabs.eolent.invoicing.application.DocumentCopies
import com.eolentislabs.eolent.invoicing.application.MigrationService
import com.eolentislabs.eolent.invoicing.application.PrintedLanguage
import com.eolentislabs.eolent.invoicing.contracts.LegacyInvoice
import com.eolentislabs.eolent.invoicing.contracts.LegacyLine
import com.eolentislabs.eolent.invoicing.contracts.LegacyVatRow
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingStores
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Makes the files module fail to store, when a test says so. */
class FailingFiles {
    val failing = AtomicBoolean()
}

/** The words of the module with a mark behind each, so a change of the table can be told from what a document keeps. */
class MarkedWords : PrintedLanguage {
    var mark: String = " (issued)"

    override fun of(tag: String?): String = InvoicePrintLabels.printed.of(tag)

    override fun words(language: String): Map<String, String> = InvoicePrintLabels.printed.words(language).mapValues { it.value + mark }
}

@TestConfiguration(proxyBeanMethods = false)
open class WordsThatChange {
    @Bean
    open fun words(): MarkedWords = MarkedWords()

    @Bean
    @Primary
    open fun markedDocumentCopies(
        stores: InvoicingStores,
        words: MarkedWords,
    ): DocumentCopies = DocumentCopies(stores.sellers, stores.taxRates, stores.catalog, words)
}

@TestConfiguration(proxyBeanMethods = false)
open class FilesThatCanFail {
    @Bean
    open fun switch(): FailingFiles = FailingFiles()

    @Bean
    @Primary
    open fun failingRecordFiles(
        files: com.eolentislabs.eolent.files.application.RecordFiles,
        switch: FailingFiles,
    ): RecordFileService {
        val real =
            com.eolentislabs.eolent.files.application
                .RecordFilesService(files)
        return object : RecordFileService by real {
            override fun add(
                owner: FileOwner,
                upload: FileUpload,
                outbox: com.eolentislabs.eolent.kernel.outbox.Outbox,
            ) = if (switch.failing.get()) error("The store is away.") else real.add(owner, upload, outbox)
        }
    }
}

private const val OTHER_ADMINISTRATOR = "0192f000-0000-7000-8000-00000000000e"
private const val OTHER_TENANT = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e11"

/** An issued document keeps its own copy, and its PDF is stored once (PRD IS1 to IS6, ADR 0057). */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(FilesThatCanFail::class, WordsThatChange::class)
class IssuedDocumentHttpTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val switch: FailingFiles,
        private val files: RecordFileService,
        private val stores: InvoicingStores,
        private val companies: CompanyLookup,
        private val unit: UnitOfWork,
        private val ids: IdGenerator,
        private val copies: DocumentCopies,
        private val words: MarkedWords,
    ) {
        private val token = Principals.token(tokens, Principals.ADMINISTRATOR)
        private val admin = PrincipalCaller(client, token)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun ok(
            answer: Answer,
            status: Int = 201,
        ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

        /** Everything a document is made of, and the confirmed invoice and credit note made of it. */
        private inner class World(
            private val caller: PrincipalCaller = admin,
        ) {
            private val mark = UUID.randomUUID().toString().take(8)
            val sellerCompany = company("Seller $mark")
            val customerCompany = company("Customer $mark")

            init {
                address(sellerCompany, "Old Street 1")
                address(customerCompany, "Old Square 2")
            }

            private val unitId = ok(caller.post("/api/v1/units", mapOf("name" to "hour $mark")))
            private val product =
                ok(caller.post("/api/v1/products", mapOf("name" to "Consulting $mark", "sku" to "SKU-$mark", "unitId" to unitId.id())))
            private val rate = ok(caller.post("/api/v1/tax-rates", mapOf("name" to "Standard $mark", "ratePercent" to 21)))
            val seller: String
            private val bankAccount: String

            init {
                val created =
                    ok(
                        caller.post(
                            "/api/v1/sellers",
                            mapOf("companyId" to sellerCompany.id(), "defaultCurrency" to "CZK", "defaultPrintLanguage" to "cs-CZ"),
                        ),
                    )
                val url = "/api/v1/sellers/${created.id()}"
                var seller =
                    ok(
                        caller.post(
                            "$url/bank-accounts",
                            mapOf("name" to "Old Bank $mark", "iban" to "CZ6508000000192000145399", "isDefault" to true),
                            created.etag,
                        ),
                    )
                bankAccount = ((caller.get(url).body["bankAccounts"] as List<*>).single() as Map<*, *>)["id"] as String
                seller = caller.get(url)
                seller =
                    ok(caller.post("$url/series", mapOf("format" to "IS$mark-{counter:000}", "firstCounter" to 1), seller.etag))
                ok(
                    caller.post(
                        "$url/series",
                        mapOf("format" to "ISCN$mark-{counter:000}", "firstCounter" to 1, "documentType" to "creditNote"),
                        seller.etag,
                    ),
                )
                this.seller = created.id()
            }

            private fun company(name: String) =
                ok(caller.post("/api/v1/companies", mapOf("name" to name, "kind" to "legalEntity", "country" to "CZ")))

            private fun address(
                company: Answer,
                line1: String,
            ): Answer =
                ok(
                    caller.post(
                        "/api/v1/companies/${company.id()}/addresses",
                        mapOf("type" to "registeredOffice", "line1" to line1, "city" to "Praha", "country" to "CZ", "isPrimary" to true),
                        caller.get("/api/v1/companies/${company.id()}").etag,
                    ),
                )

            fun draft(): Answer {
                val draft =
                    ok(
                        caller.post(
                            "/api/v1/invoices",
                            mapOf(
                                "sellerId" to seller,
                                "customerCompanyId" to customerCompany.id(),
                                "issueDate" to "2026-11-24",
                                "bankAccountId" to bankAccount,
                            ),
                        ),
                    )
                return ok(
                    caller.post(
                        "/api/v1/invoices/${draft.id()}/lines",
                        mapOf(
                            "taxRateId" to rate.id(),
                            "narration" to "Work",
                            "quantity" to 2,
                            "unitPrice" to 100,
                            "productId" to product.id(),
                        ),
                        draft.etag,
                    ),
                )
            }

            fun confirm(draft: Answer = draft()): Answer = ok(caller.post("/api/v1/invoices/${draft.id()}/confirm", null, draft.etag), 200)

            fun creditNote(invoice: Answer): Answer {
                val line = (invoice.body["lines"] as List<*>).first() as Map<*, *>
                val draft =
                    ok(
                        caller.post(
                            "/api/v1/invoices/${invoice.id()}/credit-notes",
                            mapOf(
                                "taxPointDate" to "2026-11-25",
                                "reason" to "Returned",
                                "lines" to listOf(mapOf("invoiceLineId" to line["id"], "quantity" to 1)),
                            ),
                        ),
                    )
                return ok(caller.post("/api/v1/credit-notes/${draft.id()}/confirm", null, draft.etag), 200)
            }

            private fun change(
                url: String,
                body: Map<String, Any?>,
            ) {
                ok(caller.patch(url, body, caller.get(url).etag), 200)
            }

            /** Changes every record and setting a document came from. */
            fun changeEverything() {
                change("/api/v1/companies/${sellerCompany.id()}", mapOf("name" to "Renamed seller $mark"))
                change("/api/v1/companies/${customerCompany.id()}", mapOf("name" to "Renamed customer $mark"))
                for (company in listOf(sellerCompany, customerCompany)) {
                    val url = "/api/v1/companies/${company.id()}"
                    val answer = caller.get(url)
                    val address = (answer.body["addresses"] as List<*>).single() as Map<*, *>
                    ok(caller.patch("$url/addresses/${address["id"]}", mapOf("line1" to "New Street 9"), answer.etag), 200)
                }
                jdbc.update("update invoicing_seller_bank_account set name = 'New Bank', iban = 'DE89370400440532013000'")
                change("/api/v1/products/${product.id()}", mapOf("name" to "Renamed product $mark", "sku" to "NEW-$mark"))
                change("/api/v1/units/${unitId.id()}", mapOf("name" to "day $mark"))
                change("/api/v1/tax-rates/${rate.id()}", mapOf("name" to "Renamed rate $mark"))
                change("/api/v1/sellers/$seller", mapOf("accountingCurrency" to "EUR", "defaultPrintLanguage" to "en"))
            }
        }

        private fun pdf(
            url: String,
            bearer: String = token,
        ): ByteArray {
            val answer = download(client, bearer, "$url/pdf")
            assertEquals(200, answer.status, String(answer.bytes))
            return answer.bytes
        }

        // A binary column on MySQL.
        private fun fileId(value: Any?): String = (value as? ByteArray)?.joinToString(",") ?: value.toString()

        private fun sha(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun stored(column: String): String =
            "select $column from invoicing_issued_file f join invoicing_invoice i on i.id = f.document_id " +
                "where i.document_number = ?"

        private fun origin(number: String): String? = jdbc.queryForList(stored("f.origin"), String::class.java, number).singleOrNull()

        private fun snapshotOf(answer: Answer): Map<*, *> = answer.body["snapshot"] as Map<*, *>

        @Test
        @Trait("requirement", "IS1")
        @Trait("requirement", "IS2")
        @Trait("requirement", "IS6")
        fun `changing everything a document came from changes nothing it reads, prints or downloads`() {
            words.mark = " (issued)"
            val world = World()
            val draft = world.draft()
            assertNull(draft.body["snapshot"])
            val invoice = world.confirm(draft)
            val note = world.creditNote(invoice)
            val urls = listOf("/api/v1/invoices/${invoice.id()}", "/api/v1/credit-notes/${note.id()}")
            val snapshots = urls.map { snapshotOf(ok(admin.get(it), 200)) }
            val prints = urls.map { admin.page("GET", "$it/print").body }
            val pdfs = urls.map { pdf(it) }

            val copy = snapshots[0]
            assertEquals(2, copy["version"])
            assertEquals("cs", copy["language"])
            assertEquals("1", copy["layout"])
            assertEquals(2, copy["currencyDecimals"])
            assertEquals("CZK", copy["accountingCurrency"])
            assertNull(copy["correctedDocumentNumber"])
            assertEquals(false, copy["completedLater"])
            val line = (copy["lines"] as List<*>).single() as Map<*, *>
            assertTrue((line["productCode"] as String).startsWith("SKU-"), "$line")
            assertTrue((line["productName"] as String).startsWith("Consulting "), "$line")
            assertTrue((line["unit"] as String).startsWith("hour "), "$line")
            assertTrue((line["taxRateName"] as String).startsWith("Standard "), "$line")
            assertEquals(invoice.body["documentNumber"], snapshots[1]["correctedDocumentNumber"])
            assertNull(snapshots[1]["bank"])
            val credited = (snapshots[1]["lines"] as List<*>).single() as Map<*, *>
            assertEquals(line - "lineId", credited - "lineId")

            assertEquals("Faktura (issued)", (copy["labels"] as Map<*, *>)["title"])
            prints.forEach { assertTrue("(issued)" in it, it) }

            world.changeEverything()
            // The table of words changes too, as with a release.
            words.mark = " (changed)"

            // What a PDF made now would say, and not only the stored file.
            for ((document, type) in listOf(invoice to "invoice", note to "creditNote")) {
                val title =
                    TenantContext.inTenant(UUID.fromString(Principals.TENANT)) {
                        unit.run { _ ->
                            InvoicePdfContent.of(checkNotNull(stores.invoices.find(UUID.fromString(document.id()), type))).title
                        }
                    }
                assertTrue("(issued)" in title, title)
            }
            assertEquals(snapshots, urls.map { snapshotOf(ok(admin.get(it), 200)) })
            assertEquals(prints, urls.map { admin.page("GET", "$it/print").body })
            urls.forEachIndexed { index, url -> assertContentEquals(pdfs[index], pdf(url)) }
            val listed =
                admin.get("/api/v1/invoices?filter[customerCompanyId]=${world.customerCompany.id()}").items.single()["snapshot"]
                    as Map<*, *>
            assertNull(listed["lines"])
            assertNull(listed["labels"])
            assertEquals(copy["seller"], listed["seller"])
        }

        @Test
        @Trait("requirement", "IS3")
        fun `the PDF is stored at confirmation with its hash and every download gives that file`() {
            val world = World()
            val invoice = world.confirm()
            val note = world.creditNote(invoice)
            for ((document, url) in listOf(
                invoice to "/api/v1/invoices/${invoice.id()}",
                note to "/api/v1/credit-notes/${note.id()}",
            )) {
                val number = document.body["documentNumber"] as String
                assertEquals("issued", origin(number))
                val hash = jdbc.queryForObject(stored("f.sha256"), ByteArray::class.java, number)
                val bytes = pdf(url)
                assertContentEquals(hash, sha(bytes))
                assertContentEquals(bytes, pdf(url))
                assertEquals(
                    1,
                    jdbc.queryForObject(
                        "select count(*) from eolent_files where owner_type = 'Invoicing.IssuedFile' and " +
                            "owner_id = ?",
                        Int::class.java,
                        document.id(),
                    ),
                )
            }
        }

        @Test
        @Trait("requirement", "IS3")
        fun `a file that cannot be stored leaves the confirmation and is stored once at the first downloads`() {
            val world = World()
            val draft = world.draft()
            switch.failing.set(true)
            val invoice =
                try {
                    world.confirm(draft)
                } finally {
                    switch.failing.set(false)
                }
            val number = invoice.body["documentNumber"] as String
            assertNull(origin(number))
            val url = "/api/v1/invoices/${invoice.id()}"

            val executor = Executors.newFixedThreadPool(4)
            val downloads =
                try {
                    executor.invokeAll(List(4) { Callable { pdf(url) } }).map { it.get() }
                } finally {
                    executor.shutdown()
                }

            downloads.forEach { assertContentEquals(downloads.first(), it) }
            assertEquals("issued", origin(number))
            assertContentEquals(sha(downloads.first()), jdbc.queryForObject(stored("f.sha256"), ByteArray::class.java, number))
        }

        // As a document confirmed before it kept its own copy: the parties only, no stored file.
        private fun madeOld(
            id: String,
            keepingWords: Boolean = false,
        ) {
            val snapshot =
                tools.jackson.databind.json.JsonMapper.builder().build().readTree(
                    jdbc.queryForObject("select snapshot from invoicing_invoice where id = ?", String::class.java, key(id))!!,
                ) as tools.jackson.databind.node.ObjectNode
            listOf(
                "version",
                "language",
                "layout",
                "currencyDecimals",
                "accountingCurrency",
                "correctedDocumentNumber",
                "lines",
            ).forEach(snapshot::remove)
            if (!keepingWords) snapshot.remove("labels")
            val json = if (InvoicingDatabase.isMySql) "?" else "cast(? as jsonb)"
            jdbc.update("update invoicing_invoice set snapshot = $json where id = ?", snapshot.toString(), key(id))
            jdbc.update("delete from invoicing_issued_file where document_id = ?", key(id))
        }

        private fun key(id: String): Any =
            if (InvoicingDatabase.isMySql) {
                val uuid = UUID.fromString(id)
                java.nio.ByteBuffer
                    .allocate(16)
                    .putLong(uuid.mostSignificantBits)
                    .putLong(uuid.leastSignificantBits)
                    .array()
            } else {
                UUID.fromString(id)
            }

        @Test
        @Trait("requirement", "IS4")
        fun `documents from before are completed once, and a second run changes nothing`() {
            // A tenant of its own: what other tests leave behind is not completed here.
            val bearer = tokens.issueFor(OTHER_ADMINISTRATOR, OTHER_TENANT)
            val caller = PrincipalCaller(client, bearer)
            val world = World(caller)
            val invoice = world.confirm()
            val note = world.creditNote(invoice)
            val urls = listOf("/api/v1/invoices/${invoice.id()}", "/api/v1/credit-notes/${note.id()}")
            val before = urls.map { ok(caller.get(it), 200) }
            // The invoice keeps its words, the credit note has none.
            madeOld(invoice.id(), keepingWords = true)
            madeOld(note.id())
            val issuedMark = words.mark
            words.mark = " (later)"
            jdbc.update("update invoicing_invoice set accounting_currency = null where id = ?", key(invoice.id()))
            assertNull(snapshotOf(caller.get(urls[0]))["version"])

            val first = ok(caller.post("/api/v1/issued-documents/actions/complete"), 200)

            assertEquals(2, first.body["completed"])
            assertEquals(0, first.body["remaining"])
            val after = urls.map { ok(caller.get(it), 200) }
            after.forEachIndexed { index, answer ->
                val copy = snapshotOf(answer)
                val issued = snapshotOf(before[index])
                assertEquals(true, copy["completedLater"])
                // Words a copy holds are kept; one without gets those of today.
                assertEquals(issued - "completedLater" - "labels", copy - "completedLater" - "labels")
                val title = (copy["labels"] as Map<*, *>)["title"] as String
                assertTrue(title.endsWith(if (index == 0) issuedMark else " (later)"), title)
                assertEquals(before[index].etag, answer.etag)
                assertEquals("completedLater", origin(answer.body["documentNumber"] as String))
            }
            assertEquals(
                "CZK",
                jdbc.queryForObject(
                    "select accounting_currency from invoicing_invoice where id = ?",
                    String::class.java,
                    key(invoice.id()),
                ),
            )
            val files = urls.map { pdf(it, bearer) }

            val second = ok(caller.post("/api/v1/issued-documents/actions/complete"), 200)

            assertEquals(0, second.body["completed"])
            assertEquals(0, second.body["remaining"])
            assertEquals(after.map { snapshotOf(it) }, urls.map { snapshotOf(caller.get(it)) })
            urls.forEachIndexed { index, url -> assertContentEquals(files[index], pdf(url, bearer)) }
        }

        @Test
        @Trait("requirement", "IS4")
        fun `completing needs its permission`() {
            val nobody = PrincipalCaller(client, Principals.token(tokens, Principals.NOBODY))
            assertEquals(403, nobody.post("/api/v1/issued-documents/actions/complete").status)
        }

        @Test
        @Trait("requirement", "IS5")
        fun `a loaded invoice shows the account of the old system and its old file is the issued one`() {
            val world = World()
            val rate =
                UUID.fromString(
                    ok(admin.post("/api/v1/tax-rates", mapOf("name" to "Old ${UUID.randomUUID()}", "ratePercent" to 21))).id(),
                )
            val tenant = UUID.fromString(Principals.TENANT)
            val migration =
                MigrationService(
                    stores.invoices,
                    stores.sellers,
                    stores.taxRates,
                    companies,
                    { },
                    unit,
                    ids,
                    Clock.systemUTC(),
                    copies,
                )

            fun load(
                number: String,
                iban: String?,
                vararg names: String,
            ): UUID =
                TenantContext.inTenant(tenant) {
                    val id =
                        migration.importInvoice(
                            LegacyInvoice(
                                "old:$number",
                                UUID.fromString(world.seller),
                                UUID.fromString(world.customerCompany.id()),
                                number,
                                "CZK",
                                LocalDate.of(2025, 1, 5),
                                LocalDate.of(2025, 1, 5),
                                LocalDate.of(2025, 1, 19),
                                14,
                                BigDecimal.ONE,
                                false,
                                "cs",
                                BigDecimal("100.00"),
                                BigDecimal("121.00"),
                                BigDecimal("100.00"),
                                BigDecimal("121.00"),
                                listOf(LegacyLine(1, "Old work", BigDecimal.ONE, BigDecimal("100.00"), rate, BigDecimal("21"))),
                                listOf(
                                    LegacyVatRow(
                                        BigDecimal("21"),
                                        BigDecimal("100.00"),
                                        BigDecimal("21.00"),
                                        BigDecimal("100.00"),
                                        BigDecimal("21.00"),
                                    ),
                                ),
                                bankIban = iban,
                            ),
                        )
                    unit.run { outbox ->
                        for (name in names) {
                            files.add(
                                FileOwner("Invoicing.Invoice", id),
                                FileUpload(name, "%PDF-1.4 $name".byteInputStream()),
                                outbox,
                            )
                        }
                    }
                    id
                }
            val mark = UUID.randomUUID().toString().take(8)
            val only = load("OLD1-$mark", "CZ1234", "scan.pdf")
            val named = load("OLD2-$mark", null, "terms.pdf", "OLD2-$mark.pdf")
            val neither = load("OLD3-$mark", null, "terms.pdf", "other.pdf")

            val copy = snapshotOf(admin.get("/api/v1/invoices/$only"))
            assertEquals("CZ1234", (copy["bank"] as Map<*, *>)["iban"])
            assertEquals(2, copy["version"])
            assertEquals(false, copy["completedLater"])
            assertNotNull((copy["lines"] as List<*>).single())
            assertNull(snapshotOf(admin.get("/api/v1/invoices/$named"))["bank"])
            assertFalse("CZ6508000000192000145399" in admin.page("GET", "/api/v1/invoices/$named/print").body)
            assertNotNull((copy["labels"] as Map<*, *>)["title"])

            assertEquals("%PDF-1.4 scan.pdf", String(pdf("/api/v1/invoices/$only")))
            assertEquals("%PDF-1.4 OLD2-$mark.pdf", String(pdf("/api/v1/invoices/$named")))
            assertTrue(PdfReading.text(pdf("/api/v1/invoices/$neither")).contains("Old work"))
            assertEquals("oldSystem", origin("OLD1-$mark"))
            assertEquals("oldSystem", origin("OLD2-$mark"))
            assertEquals("issued", origin("OLD3-$mark"))
        }

        @Test
        @Trait("requirement", "IS4")
        @Trait("requirement", "IS5")
        fun `the completion copies the old file of a loaded document and the copy stays when the record's file changes`() {
            val bearer = tokens.issueFor(OTHER_ADMINISTRATOR, OTHER_TENANT)
            val caller = PrincipalCaller(client, bearer)
            val world = World(caller)
            val invoice = world.confirm()
            val number = invoice.body["documentNumber"] as String
            val id = UUID.fromString(invoice.id())
            val record = FileOwner("Invoicing.Invoice", id)
            val tenant = UUID.fromString(OTHER_TENANT)

            fun add(name: String) =
                TenantContext.inTenant(tenant) {
                    unit.run { outbox -> files.add(record, FileUpload(name, "%PDF-1.4 $name".byteInputStream()), outbox) }
                }
            // As after a load: a copy of the current version, the old system's file on the record and no stored file.
            val scan = add("scan.pdf")
            jdbc.update("update invoicing_invoice set snapshot_source = 'migration' where id = ?", key(invoice.id()))
            jdbc.update("delete from invoicing_issued_file where document_id = ?", key(invoice.id()))

            val first = ok(caller.post("/api/v1/issued-documents/actions/complete"), 200)

            assertEquals(1, first.body["completed"])
            assertEquals(0, first.body["remaining"])
            assertEquals("oldSystem", origin(number))
            val copied = jdbc.queryForMap(stored("f.file_id, f.created_at"), number)

            TenantContext.inTenant(tenant) { unit.run { outbox -> assertTrue(files.remove(record, scan.id, outbox)) } }
            add("$number.pdf")

            val second = ok(caller.post("/api/v1/issued-documents/actions/complete"), 200)

            assertEquals(0, second.body["completed"])
            assertEquals(0, second.body["remaining"])
            assertEquals("%PDF-1.4 scan.pdf", String(pdf("/api/v1/invoices/$id", bearer)))
            val kept = jdbc.queryForMap(stored("f.file_id, f.created_at"), number)
            assertEquals(copied["created_at"], kept["created_at"])
            assertEquals(fileId(copied["file_id"]), fileId(kept["file_id"]))
        }

        @Test
        @Trait("requirement", "IS3")
        fun `the PDF package without the files module stops the start`() {
            val failure =
                assertFailsWith<Exception> {
                    SpringApplicationBuilder(InvoicingHost::class.java)
                        .properties(
                            "server.port=0",
                        ).run(
                            "--spring.datasource.url=${jdbc.dataSource!!.connection.use { it.metaData.url }}",
                            "--spring.datasource.username=${InvoicingDatabase.username}",
                            "--spring.datasource.password=${InvoicingDatabase.password}",
                            "--spring.autoconfigure.exclude=com.eolentislabs.eolent.files.api.FilesAutoConfiguration",
                        ).close()
                }
            val messages = generateSequence<Throwable>(failure) { it.cause }.joinToString { it.message.orEmpty() }
            assertTrue("requires the files module" in messages, messages)
        }
    }

private fun OwnTokenIssuer.issueFor(
    principal: String,
    tenant: String,
): String =
    issue(
        com.eolentislabs.eolent.kernel.security.Caller(
            com.eolentislabs.eolent.kernel.security.PrincipalKind.USER,
            UUID.fromString(principal),
            UUID.fromString(tenant),
        ),
    )
