package com.eolentislabs.eolent.invoicing.load

import com.eolentislabs.eolent.invoicing.application.InvoicingLoading
import com.eolentislabs.eolent.invoicing.application.InvoicingMasterLoading
import com.eolentislabs.eolent.invoicing.application.LoadTaxRate
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingStores
import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadCheck
import com.eolentislabs.eolent.load.LoadCheckRequest
import com.eolentislabs.eolent.load.LoadKey
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadProgram
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadRequest
import com.eolentislabs.eolent.load.LoadResult
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.parties.load.PartiesLoadConfiguration
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The application the load program is made of: Eolent's auto-configurations with the Parties and Invoicing modules. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class LoadedApp

/** Every tenant of a test is active. */
@Configuration(proxyBeanMethods = false)
open class ActiveTenants {
    @Bean
    open fun tenantDirectory(): TenantDirectory =
        object : TenantDirectory {
            override fun findById(id: UUID) = TenantInfo(id, "t-$id", TenantStatus.ACTIVE, "Tenant")

            override fun findBySlug(slug: String): TenantInfo? = null
        }
}

/** The checks in code of this load program. */
@Configuration(proxyBeanMethods = false)
open class SumChecks {
    @Bean
    open fun invoiceSums(loading: InvoicingLoading): LoadCheck = InvoicingLoadChecks.invoices(loading, table("bills"))

    @Bean
    open fun creditNoteSums(loading: InvoicingLoading): LoadCheck = InvoicingLoadChecks.creditNotes(loading, table("credits"))

    private fun table(name: String) = InvoicingSourceTable(name, "id", "seller", "old:sellers:", "issued", "currency", "total")
}

private val TENANT: UUID = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001")
private val KEY = LoadKey.fromBase64("ZW9sZW50LWNvbmZvcm1hbmNlLWxvYWQta2V5LTAwMDE=")
private val JSON = JsonMapper()

private val MAPPING =
    """
    { "mappingVersion": "1", "source": "old", "timeZone": "Europe/Prague",
      "entities": [
        { "target": "Parties.Company", "from": "firms", "key": ["id"],
          "fields": { "name": { "column": "name" }, "registrationNumber": { "column": "reg" }, "country": { "value": "CZ" }, "addressLine1": { "column": "street" }, "addressCity": { "column": "city" }, "addressCountry": { "value": "CZ" } } },
        { "target": "Invoicing.Seller", "from": "sellers", "key": ["id"],
          "fields": { "companyId": { "ref": "Parties.Company", "column": "firm" }, "defaultCurrency": { "value": "CZK" }, "invoiceNumberFormat": { "value": "{yyyy}{counter:0000}" },
            "creditNoteNumberFormat": { "value": "CN{counter:000}" }, "iban": { "column": "iban" } } },
        { "target": "Invoicing.TaxRate", "from": "rates", "key": ["id"], "fields": { "name": { "column": "name" }, "ratePercent": { "column": "percent" } } },
        { "target": "Invoicing.Unit", "from": "units", "key": ["id"], "fields": { "name": { "column": "name" }, "deactivated": { "column": "closed" } } },
        { "target": "Invoicing.Product", "from": "goods", "key": ["id"], "fields": { "name": { "column": "name" }, "sku": { "column": "code" }, "unitId": { "ref": "Invoicing.Unit", "column": "unit" } } },
        { "target": "Invoicing.Invoice", "from": "bills", "key": ["id"],
          "fields": {
            "sellerId": { "ref": "Invoicing.Seller", "column": "seller" }, "customerCompanyId": { "ref": "Parties.Company", "column": "buyer" }, "documentNumber": { "column": "no" },
            "issueDate": { "column": "issued" }, "dueDate": { "column": "due" }, "totalLines": { "column": "net" }, "grandTotal": { "column": "total" }, "lines": { "column": "lines" }, "vatRows": { "column": "vat" },
            "instalments": { "column": "parts" }, "bankName": { "column": "bankName" }, "bankIban": { "column": "iban" }, "bankSwift": { "column": "swift" }, "bankAccountNumber": { "column": "account" }, "customerName": { "column": "printedName" }, "customerTaxNumber": { "column": "printedTax" }, "customerAddressLine1": { "column": "printedAddress" },
            "sellerName": { "column": "printedSeller" }, "sellerTaxNumber": { "column": "printedSellerTax" } } },
        { "target": "Invoicing.Invoice", "from": "credits", "alias": "credits", "key": ["id"],
          "fields": {
            "documentType": { "value": "creditNote" }, "correctsInvoiceId": { "ref": "Invoicing.Invoice", "column": "bill", "table": "bills" }, "documentNumber": { "column": "no" }, "reason": { "column": "reason" },
            "issueDate": { "column": "issued" }, "totalLines": { "column": "net" }, "grandTotal": { "column": "total" }, "lines": { "column": "lines" }, "vatRows": { "column": "vat" } } }
      ] }
    """.trimIndent()

/** One database server per test run (-Peolent.db), a new database on it for every test. */
private object Server {
    val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"
    private val isMySql = image.startsWith("mysql:")
    private val databases = AtomicInteger()

    val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (isMySql) MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    val user: String get() = if (isMySql) "root" else container.username

    fun create(): String {
        val name = "load_${databases.incrementAndGet()}"
        DriverManager.getConnection(container.jdbcUrl, user, container.password).use { connection ->
            connection.createStatement().use { it.execute("create database $name") }
        }
        return container.jdbcUrl.replaceFirst("/${container.databaseName}", "/$name")
    }
}

/** The load of an old system into Parties and Invoicing in one run (hub spec/load.md), on the database of the run. */
class InvoicingLoadTest {
    @TempDir
    lateinit var folder: Path

    private val host: ConfigurableApplicationContext by lazy {
        LoadProgram
            .application(
                LoadedApp::class.java,
                PartiesLoadConfiguration::class.java,
                InvoicingLoadConfiguration::class.java,
                SumChecks::class.java,
                ActiveTenants::class.java,
            ).run(
                "--spring.datasource.url=${Server.create()}",
                "--spring.datasource.username=${Server.user}",
                "--spring.datasource.password=${Server.container.password}",
            )
    }

    @AfterTest
    fun close() = host.close()

    private inline fun <reified T : Any> bean(): T = host.getBean(T::class.java)

    private fun write(
        table: String,
        vararg rows: Map<String, Any?>,
    ) {
        Files.writeString(folder.resolve("$table.json"), JSON.writeValueAsString(rows.toList()))
    }

    private fun run(): LoadResult =
        bean<LoadRunnerFactory>().runner().run(LoadRequest(LoadMapping.parse(MAPPING), FolderLoadSource(folder), TENANT, KEY))

    private fun <T : Any> column(
        sql: String,
        type: Class<T>,
    ): List<T?> =
        JdbcClient
            .create(bean<DataSource>())
            .sql(sql)
            .query(type)
            .list()

    private fun texts(sql: String): List<String?> = column(sql, String::class.java)

    private fun count(table: String): Int = column("select count(*) from $table", Int::class.javaObjectType).single()!!

    private fun money(sql: String): List<String> =
        column(sql, java.math.BigDecimal::class.java).map { it!!.stripTrailingZeros().toPlainString() }

    private fun snapshot(legacyId: String): JsonNode =
        JSON.readTree(texts("select snapshot from invoicing_invoice where legacy_id = '$legacyId'").single()!!)

    private fun lines(net: Int): String =
        JSON.writeValueAsString(
            listOf(mapOf("narration" to "Work", "quantity" to 1, "lineTotal" to net, "taxRate" to "old:rates:1")),
        )

    private fun vat(
        net: Int,
        vat: String,
    ): String = """[{"ratePercent":21,"base":$net,"vat":$vat}]"""

    private fun bill(
        id: Int,
        no: String,
        issued: String,
        net: Int,
        vat: String,
        total: String,
        printedName: String? = null,
        printedTax: String? = null,
        printedAddress: String? = null,
        printedSeller: String? = null,
        buyer: Int = 2,
        iban: String? = null,
        printedSellerTax: String? = null,
    ) = mapOf(
        "id" to id,
        "seller" to 1,
        "buyer" to buyer,
        "no" to no,
        "issued" to issued,
        "due" to issued,
        "net" to net,
        "total" to total.toBigDecimal(),
        "currency" to "CZK",
        "lines" to lines(net),
        "vat" to vat(net, vat),
        "parts" to null,
        "printedName" to printedName,
        "printedTax" to printedTax,
        "printedAddress" to printedAddress,
        "printedSeller" to printedSeller,
        "bankName" to iban?.let { "Old bank" },
        "iban" to iban,
        "swift" to null,
        "account" to null,
        "printedSellerTax" to printedSellerTax,
    )

    private fun credit(
        id: Int,
        bill: Int,
        no: String,
        net: Int,
        vat: String,
        total: String,
    ) = mapOf(
        "id" to id,
        "seller" to 1,
        "bill" to bill,
        "no" to no,
        "reason" to "Returned",
        "issued" to "2025-02-01",
        "net" to -net,
        "total" to total.toBigDecimal().negate(),
        "currency" to "CZK",
        "lines" to lines(-net),
        "vat" to vat(-net, "-$vat"),
    )

    private fun firm(
        id: Int,
        name: String,
        reg: String,
        city: String,
    ) = mapOf("id" to id, "name" to name, "reg" to reg, "street" to "Long 1", "city" to city)

    private fun unit(
        id: Int,
        name: String,
        closed: Boolean,
    ) = mapOf("id" to id, "name" to name, "closed" to closed)

    private fun goods(
        id: Int,
        name: String,
        code: String,
        unit: Int,
    ) = mapOf("id" to id, "name" to name, "code" to code, "unit" to unit)

    private fun writeSample() {
        write("firms", firm(1, "Our Shop", "111", "Brno"), firm(2, "Buyer today", "222", "Praha"))
        write("sellers", mapOf("id" to 1, "firm" to 1, "iban" to "CZ65 0800 0000 1920 0014 5399"))
        write("rates", mapOf("id" to 1, "name" to "Basic", "percent" to 21))
        write("units", unit(1, "pcs", false))
        write("goods", goods(1, "Bolt", "B-1", 1))
        write(
            "bills",
            bill(
                1,
                "20240007",
                "2024-03-05",
                100,
                "21",
                "121",
                "Buyer as printed",
                "CZ-OLD-9",
                "Old 7, Olomouc",
                "Our Shop as printed",
                iban = "CZ6508000000192000145399",
            ),
            bill(2, "20250003", "2025-01-10", 200, "42", "242", printedTax = "CZ-REPEATED", printedSellerTax = "CZ-SELLER"),
            bill(3, "20250004", "2025-01-11", 50, "10.5", "99"),
            bill(4, "20250003", "2025-01-12", 1, "0.21", "1.21"),
            bill(5, "20250005", "2025-01-13", 1, "0.21", "1.21", buyer = 77),
            bill(6, "manual-1", "2025-01-14", 1, "0.21", "1.21", printedAddress = "Old 1"),
        )
        write(
            "credits",
            credit(1, 1, "CN004", 10, "2.1", "12.1"),
            credit(2, 2, "CN005", 500, "105", "605"),
            credit(3, 5, "CN006", 1, "0.21", "1.21"),
        )
    }

    @Test
    @Trait("requirement", "G2")
    fun `an old invoice of a customer erased since keeps the printed name and is marked`() {
        writeSample()
        val bills = Files.readString(folder.resolve("bills.json"))
        write("bills")
        write("credits")
        run()
        val customer = KEY.idOf(TENANT, "Parties.Company", "old:firms:2")
        TenantContext.inTenant(TENANT) {
            bean<UnitOfWork>().run { bean<LoadErasure>().forget("Parties.Company", customer) }
        }
        Files.writeString(folder.resolve("bills.json"), bills)

        val result = run()

        assertEquals("Buyer as printed", snapshot("old:bills:1").get("customer").get("name").asString())
        assertEquals(
            listOf("old:bills:1", "old:bills:2", "old:bills:3"),
            result.marked
                .filter { it.code == "Invoicing.Legacy.CustomerErased" }
                .map { it.legacyId }
                .sorted(),
        )
    }

    // An invoice of 100 + 21 with one line, and its instalments.
    private fun detailed(
        id: Int,
        no: String,
        line: Map<String, Any?>,
        due: String? = null,
        vararg parts: Pair<String, String>,
    ) = mapOf(
        "id" to id,
        "seller" to 1,
        "buyer" to 2,
        "no" to no,
        "issued" to "2025-03-01",
        "due" to due,
        "net" to 100,
        "total" to 121,
        "currency" to "CZK",
        "lines" to JSON.writeValueAsString(listOf(line)),
        "vat" to vat(100, "21"),
        "parts" to
            parts
                .takeIf { it.isNotEmpty() }
                ?.let { list -> JSON.writeValueAsString(list.map { mapOf("dueDate" to it.first, "amount" to it.second) }) },
        "printedName" to null,
        "printedTax" to null,
        "printedAddress" to null,
        "printedSeller" to null,
        "printedSellerTax" to null,
    )

    private fun sold(
        quantity: Int,
        unitPrice: String?,
        product: String = "old:goods:1",
    ) = mapOf(
        "narration" to "Bolts",
        "quantity" to quantity,
        "unitPrice" to unitPrice,
        "product" to product,
        "lineTotal" to 100,
        "taxRate" to "old:rates:1",
    )

    private fun rejected(result: LoadResult) = result.rejected.map { "${it.legacyId} ${it.code}" }.sorted()

    private fun marked(result: LoadResult) = result.marked.map { "${it.legacyId} ${it.code} ${it.field}" }.sorted()

    private fun lastNumbers(): List<Long?> =
        TenantContext.inTenant(TENANT) {
            val seller =
                bean<UnitOfWork>().run {
                    bean<InvoicingStores>().sellers.list(true).single()
                }

            fun last(
                type: String,
                year: Int,
            ): Long? {
                val series = seller.activeSeries(type)!!
                return bean<SequenceAdmin>().last(NumberFormat.sequenceKey(seller.id, series.id, series.format, year, type))
            }
            listOf(
                last(DocumentTypes.INVOICE, 2024),
                last(DocumentTypes.INVOICE, 2025),
                last(DocumentTypes.CREDIT_NOTE, 2025),
            )
        }

    @Trait("requirement", "G1")
    @Trait("requirement", "IS1")
    @Trait("requirement", "IS5")
    @Test
    fun `an old invoice keeps the account it printed and the copy of an issued document`() {
        writeSample()

        run()

        val withAccount = snapshot("old:bills:1")
        assertEquals("CZ6508000000192000145399", withAccount.get("bank").get("iban").asString())
        assertEquals("Old bank", withAccount.get("bank").get("name").asString())
        // Without one in the old system none is taken from the seller of today.
        assertEquals(true, snapshot("old:bills:2").get("bank").isNull)
        for (id in listOf("old:bills:1", "old:credits:1")) {
            val copy = snapshot(id)
            assertEquals(2, copy.get("version").asInt())
            assertEquals("1", copy.get("layout").asString())
            assertEquals("en", copy.get("language").asString())
            assertEquals("CZK", copy.get("accountingCurrency").asString())
            assertEquals(1, copy.get("lines").size())
            assertEquals(false, copy.has("completedLater"))
        }
        assertEquals("20240007", snapshot("old:credits:1").get("correctedDocumentNumber").asString())
        assertEquals(true, snapshot("old:credits:1").get("bank").isNull)
    }

    @Trait("requirement", "G2")
    @Trait("requirement", "G3")
    @Trait("requirement", "G4")
    @Trait("requirement", "G5")
    @Trait("requirement", "G6")
    @Trait("requirement", "G9")
    @Test
    fun `G1 G2 G3 G4 G5 G6 G9 old invoices are written as they are, the doubtful marked, and a second run changes nothing`() {
        writeSample()

        val result = run()

        assertEquals(
            listOf(
                "old:bills:4 Invoicing.Legacy.NumberExists",
                "old:bills:5 Eolent.Validation.UnknownValue",
                "old:bills:6 Eolent.Validation.Required",
                "old:credits:3 Eolent.Validation.UnknownValue",
            ),
            rejected(result),
        )
        assertEquals(
            listOf(
                "old:bills:2 Invoicing.Legacy.SnapshotOfToday customerName",
                "old:bills:2 Invoicing.Legacy.SnapshotOfToday sellerName",
                "old:bills:3 Invoicing.Legacy.SnapshotOfToday customerName",
                "old:bills:3 Invoicing.Legacy.SnapshotOfToday sellerName",
                "old:bills:3 Invoicing.Legacy.TotalsDiffer grandTotal",
                "old:credits:2 Invoicing.Legacy.CreditExceedsInvoice grandTotal",
            ),
            marked(result),
        )
        assertEquals(2, count("parties_company"))
        assertEquals(5, count("invoicing_invoice"))
        val customer = snapshot("old:bills:1").get("customer")
        assertEquals("Buyer as printed", customer.get("name").asString())
        assertEquals("CZ-OLD-9", customer.get("taxNumber").asString())
        assertEquals("Old 7, Olomouc", customer.get("address").get("line1").asString())
        assertEquals(true, customer.get("registrationNumber").isNull)
        assertEquals("Our Shop as printed", snapshot("old:bills:1").get("seller").get("name").asString())
        assertEquals("Buyer today", snapshot("old:bills:2").get("customer").get("name").asString())
        // A tax number of the old system without a printed party goes into the copy of today's party, and into its
        // credit note; the company stays without it.
        assertEquals("CZ-REPEATED", snapshot("old:bills:2").get("customer").get("taxNumber").asString())
        assertEquals("CZ-SELLER", snapshot("old:bills:2").get("seller").get("taxNumber").asString())
        assertEquals("CZ-REPEATED", snapshot("old:credits:2").get("customer").get("taxNumber").asString())
        assertEquals(0, count("parties_company where tax_number is not null"))
        // The credit note of an invoice keeps its printed parties.
        assertEquals("Buyer as printed", snapshot("old:credits:1").get("customer").get("name").asString())
        // The old figures stay, also where they do not add up.
        assertEquals(listOf("99"), money("select grand_total from invoicing_invoice where legacy_id = 'old:bills:3'"))
        assertEquals(listOf("-12.1"), money("select credited_total from invoicing_invoice where legacy_id = 'old:bills:1'"))
        assertEquals(
            1,
            count(
                "invoicing_invoice n join invoicing_invoice i on i.id = n.corrects_invoice_id " +
                    "where n.legacy_id = 'old:credits:1' and i.legacy_id = 'old:bills:1' and n.document_type = 'creditNote'",
            ),
        )
        // Nothing leaves the process: the events in the outbox are the entries of the audit of the load only.
        assertEquals(0, count("eolent_outbox where json like '%\"invoicing.%'"))
        // The next number of each series and year is above what was loaded, also on the second run.
        assertEquals(listOf<Long?>(7, 4, 5), lastNumbers())

        val second = run()

        assertEquals(listOf(0), second.entries.map { it.created + it.updated }.distinct())
        assertEquals(5, count("invoicing_invoice"))
        assertEquals(listOf("-12.1"), money("select credited_total from invoicing_invoice where legacy_id = 'old:bills:1'"))
        assertEquals(listOf<Long?>(7, 4, 5), lastNumbers())
    }

    @Trait("requirement", "G2")
    @Trait("requirement", "G3")
    @Trait("requirement", "G10")
    @Trait("requirement", "G11")
    @Test
    fun `G2 G3 G10 G11 lines bring product, quantity and price, an invoice its instalments, and no amount is computed again`() {
        writeSample()
        write("units", unit(1, "pcs", false), unit(2, "box", true))
        write("goods", goods(1, "Bolt", "B-1", 1), goods(2, "Nut", "N-1", 2), goods(3, "Bolt again", "B-1", 1))
        write(
            "bills",
            detailed(10, "A1", sold(4, "25"), "2025-04-01", "2025-03-15" to "60.5", "2025-04-01" to "60.5"),
            detailed(11, "A2", sold(3, "33.333")),
            detailed(12, "A3", sold(1, null, "old:goods:2"), "2025-03-20", "2025-03-15" to "60", "2025-04-15" to "60"),
            detailed(13, "A4", sold(1, "100", "old:goods:9")),
            detailed(14, "A5", sold(1, "100"), null, "2025-03-15" to "60", "2025-03-15" to "61"),
            detailed(15, "A6", sold(1, "100"), null, "2025-03-15" to "121", "2025-04-15" to "0"),
        )
        write("credits")

        val result = run()

        assertEquals(
            listOf(
                "old:bills:13 Invoicing.Legacy.ProductNotLoaded",
                "old:bills:14 Eolent.Validation.Invalid",
                "old:bills:15 Eolent.Validation.Invalid",
                "old:goods:3 Invoicing.Product.SkuExists",
            ),
            rejected(result),
        )
        assertEquals(
            listOf(
                "old:bills:11 Invoicing.Legacy.UnitPriceDiffers lines",
                "old:bills:12 Invoicing.Legacy.DueDateDiffers dueDate",
                "old:bills:12 Invoicing.Legacy.InstalmentsDiffer instalments",
                "old:goods:2 Invoicing.Product.UnitNotActive unitId",
            ),
            marked(result).filterNot { "SnapshotOfToday" in it },
        )
        assertEquals(2, count("invoicing_product"))
        val line =
            "select l.unit_price from invoicing_invoice_line l join invoicing_invoice i on i.id = l.invoice_id " +
                "where i.legacy_id = "
        assertEquals(listOf("25"), money("$line 'old:bills:10'"))
        assertEquals(listOf("33.33"), money("$line 'old:bills:11'"))
        assertEquals(listOf(null), column("$line 'old:bills:12'", java.math.BigDecimal::class.java))
        assertEquals(
            3,
            count("invoicing_invoice_line l join invoicing_product p on p.id = l.product_id"),
        )
        assertEquals(
            listOf("60.5", "60.5"),
            money(
                "select s.amount from invoicing_invoice_instalment s join invoicing_invoice i on i.id = s.invoice_id " +
                    "where i.legacy_id = 'old:bills:10' order by s.due_date",
            ),
        )
        // The due date is the last instalment's, also where the old document said another.
        assertEquals(
            listOf<String?>("2025-04-01", "2025-04-15"),
            column(
                "select due_date from invoicing_invoice where legacy_id in ('old:bills:10', 'old:bills:12') order by legacy_id",
                java.sql.Date::class.java,
            ).map { it.toString() },
        )

        val second = run()

        assertEquals(listOf(0), second.entries.map { it.created + it.updated }.distinct())
    }

    @Trait("requirement", "DC1")
    @Trait("requirement", "DC2")
    @Trait("requirement", "G3")
    @Test
    fun `DC1 DC2 G3 line and document discounts are kept and checked by the rules of the module`() {
        writeSample()

        // 2 x 100 less 10 percent on the line is 180; less 5 percent on the document 171, plus 21 percent VAT.
        fun discounted(
            id: Int,
            line: Int,
            unitPrice: Int? = 100,
            document: Int = 5,
        ) = bill(id, "D$id", "2025-03-01", 171, "35.91", "206.91") +
            mapOf(
                "discount" to document,
                "lines" to
                    JSON.writeValueAsString(
                        listOf(sold(2, unitPrice?.toString()) + mapOf("discountPercent" to line, "lineTotal" to 180)),
                    ),
            )
        write(
            "bills",
            discounted(20, 10),
            discounted(21, 9),
            discounted(22, 10, document = 0),
            discounted(23, 101),
            discounted(24, 10, unitPrice = null),
        )
        write("credits")
        val mapping =
            MAPPING.replace("\"instalments\": { \"column\": \"parts\" }", "\"discountPercent\": { \"column\": \"discount\" }")

        val result =
            bean<LoadRunnerFactory>()
                .runner()
                .run(LoadRequest(LoadMapping.parse(mapping), FolderLoadSource(folder), TENANT, KEY))

        assertEquals(
            listOf("old:bills:23 Eolent.Validation.Invalid", "old:bills:24 Eolent.Validation.Invalid"),
            rejected(result),
        )
        assertEquals(
            listOf(
                "old:bills:21 Invoicing.Legacy.UnitPriceDiffers lines",
                "old:bills:22 Invoicing.Legacy.TotalsDiffer grandTotal",
                "old:bills:22 Invoicing.Legacy.TotalsDiffer totalLines",
                "old:bills:22 Invoicing.Legacy.TotalsDiffer vat:21",
            ),
            marked(result).filterNot { "SnapshotOfToday" in it },
        )
        val loaded = "invoicing_invoice i where i.legacy_id = 'old:bills:20'"
        assertEquals(listOf("5"), money("select i.discount_percent from $loaded"))
        val of = "i on i.id = x.invoice_id where i.legacy_id = 'old:bills:20'"
        assertEquals(listOf("10"), money("select x.discount_percent from invoicing_invoice_line x join invoicing_invoice $of"))
        assertEquals(listOf("9"), money("select x.discount from invoicing_invoice_vat_row x join invoicing_invoice $of"))
    }

    @Trait("requirement", "G7")
    @Test
    fun `G7 a load that stops half way leaves the series above the numbers it wrote`() {
        writeSample()
        // The credit notes cannot be read, after the invoices were written.
        Files.writeString(folder.resolve("credits.json"), "[{ \"id\": 1, \"seller\": 1, \"bill\": ")

        assertFailsWith<LoadRefusedException> { run() }

        assertEquals(3, count("invoicing_invoice"))
        assertEquals(4, lastNumbers()[1])
    }

    @Trait("requirement", "G8")
    @Test
    fun `G8 the check compares the totals by seller, year and currency`() {
        writeSample()
        run()

        val report =
            bean<LoadRunnerFactory>()
                .runner()
                .check(LoadCheckRequest(LoadMapping.parse(MAPPING), FolderLoadSource(folder), TENANT))

        // The three rows that were not loaded are the difference of 2025.
        assertEquals("failed", report.verdict)
        assertEquals(true, "old:sellers:1 2024 CZK" in report.toJson())
        val sums = TenantContext.inTenant(TENANT) { bean<InvoicingLoading>().totals(DocumentTypes.INVOICE) }
        assertEquals(
            listOf("2024 121", "2025 341"),
            sums.sortedBy { it.year }.map { "${it.year} ${it.grandTotal.stripTrailingZeros().toPlainString()}" },
        )
    }

    @Test
    fun `a plan names the values that are one once they are stored with the code of the run`() {
        writeSample()
        write("sellers", mapOf("id" to 1, "firm" to 1), mapOf("id" to 2, "firm" to 1))
        write("rates", mapOf("id" to 1, "name" to "Basic", "percent" to 21), mapOf("id" to 2, "name" to "Basic ", "percent" to 15))
        write("units", unit(1, "pcs", false), unit(2, " pcs", false))
        write("goods", goods(1, "Bolt", "B-1", 1), goods(2, "Nut", "B-1 ", 1))
        write("bills", bill(1, "20240007", "2024-03-05", 100, "21", "121"), bill(4, "20240007", "2024-03-06", 1, "0.21", "1.21"))
        write("credits")

        val plan =
            bean<LoadRunnerFactory>()
                .runner()
                .plan(LoadPlanRequest(LoadMapping.parse(MAPPING), FolderLoadSource(folder), TENANT))
        val repeated = plan.repeated.map { "${it.entity} ${it.code}" }.sorted()

        assertEquals(
            listOf(
                "Invoicing.Invoice Invoicing.Legacy.NumberExists",
                "Invoicing.Product Invoicing.Product.SkuExists",
                "Invoicing.Seller Invoicing.Seller.AlreadyRegistered",
                "Invoicing.TaxRate Invoicing.TaxRate.NameExists",
                "Invoicing.Unit Invoicing.Unit.NameExists",
            ),
            repeated,
        )
        assertEquals(repeated, run().rejected.map { "${it.entity} ${it.code}" }.sorted())
    }

    @Test
    fun `the loading operations refuse to run outside a load`() {
        assertFailsWith<IllegalStateException> {
            TenantContext.inTenant(TENANT) {
                bean<InvoicingMasterLoading>().createTaxRate(LoadTaxRate("Basic", null), "old:rates:1")
            }
        }
    }
}
