package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.DocumentCopies
import com.eolentislabs.eolent.invoicing.application.InvoicePaymentStateWriter
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.application.PaymentStateGrant
import com.eolentislabs.eolent.invoicing.application.PrintLinkService
import com.eolentislabs.eolent.invoicing.application.PrintedLanguage
import com.eolentislabs.eolent.invoicing.application.SellerService
import com.eolentislabs.eolent.invoicing.application.SourcedInvoiceGrant
import com.eolentislabs.eolent.invoicing.application.SourcedInvoiceService
import com.eolentislabs.eolent.invoicing.application.TaxRateService
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.parties.contracts.AddressInfo
import com.eolentislabs.eolent.parties.contracts.CompanyInfo
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import jakarta.persistence.EntityManager
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.nio.ByteBuffer
import java.time.Clock
import java.util.UUID

/** The application of the data tests: Boot's auto-configuration with Eolent's, the module's tables and stores, on one real database. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class InvoicingTestApp {
    @Bean
    open fun invoicingSchema(): ModuleSchema = ModuleSchema("invoicing")

    @Bean
    open fun invoicingEvents(): EventEnvelopeFactory {
        val manifest = ManifestReader.read(File(MANIFEST).readText(), "invoicing")
        // Invoicing depends on Parties, which the module set must hold; nothing of it is used here.
        val parties = ManifestReader.read("""{ "manifestVersion": "0.2", "name": "parties", "version": "0.2.0-alpha.19" }""", "parties")
        return EventEnvelopeFactory(ModuleSet.of(listOf(parties, manifest)), UuidV7Generator(Clock.systemUTC()), Clock.systemUTC())
    }

    @Bean
    open fun invoicingStores(em: EntityManager): InvoicingStores = InvoicingStores(em)

    @Bean
    open fun invoicingIds(): IdGenerator = UuidV7Generator(Clock.systemUTC())

    private companion object {
        const val MANIFEST = "../eolent-invoicing-api/src/main/resources/META-INF/eolent/modules/invoicing/module.json"
    }
}

/** The Parties companies of a test: a company exists when it was put here. */
class FakeCompanies : CompanyLookup {
    private val all = mutableMapOf<UUID, CompanyInfo>()

    fun clear() = all.clear()

    fun put(
        name: String,
        status: String = "active",
    ): UUID {
        val id = UUID.randomUUID()
        val address = AddressInfo(UUID.randomUUID(), "postal", "Main 1", null, "Praha", "11000", null, "CZ", true)
        all[id] =
            CompanyInfo(
                id,
                name,
                "legalEntity",
                "12345678",
                "CZ12345678",
                "CZ",
                "$name@example.test",
                "cs",
                status,
                false,
                address,
                emptyList(),
            )
        return id
    }

    override fun get(id: UUID): CompanyInfo? = all[id]

    override fun getMany(ids: Collection<UUID>): List<CompanyInfo> = ids.mapNotNull { all[it] }

    override fun search(
        text: String,
        limit: Int,
        includeDeactivated: Boolean,
    ): List<CompanyInfo> = all.values.filter { it.name.contains(text, ignoreCase = true) }.take(limit)
}

/** Every tenant of a test is active. */
class ActiveTenants : TenantDirectory {
    override fun findById(id: UUID): TenantInfo = TenantInfo(id, "t-$id", TenantStatus.ACTIVE, "Tenant")

    override fun findBySlug(slug: String): TenantInfo? = null
}

/** The services of the module over the real stores, as the API layer wires them. */
class InvoicingServices(
    stores: InvoicingStores,
    unit: UnitOfWork,
    ids: IdGenerator,
    sequences: SequenceAdmin,
    val companies: FakeCompanies,
    val clock: Clock = Clock.systemUTC(),
) {
    val copies = DocumentCopies(stores.sellers, stores.taxRates, stores.catalog, EnglishWords)
    val rates = TaxRateService(stores.taxRates, unit, ids, clock)
    val catalog = CatalogService(stores.catalog, companies, unit, ids, clock, stores.sends)
    val sellers = SellerService(stores.sellers, stores.invoices, companies, unit, ids, clock)
    val invoices = InvoiceService(stores.invoices, stores.sellers, stores.taxRates, companies, sequences, catalog, unit, ids, clock, copies)
    val creditNotes = CreditNoteService(stores.invoices, stores.sellers, sequences, unit, ids, clock, copies)
    val printLinks = PrintLinkService(stores.printLinks, stores.invoices, unit, ids, clock, ActiveTenants())
    val payments = InvoicePaymentStateWriter(stores.invoices, unit, clock, PaymentStateGrant(true))
    val sourced = SourcedInvoiceService(invoices, stores.invoices, clock, SourcedInvoiceGrant(true))
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7); one container for every test class. */
object InvoicingDatabase {
    val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"
    val isMySql: Boolean = image.startsWith("mysql:")

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> =
            when {
                image.startsWith("postgres:") -> PostgreSQLContainer(image)
                isMySql -> MySQLContainer(image)
                else -> error("Unknown database image $image")
            }
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.flyway.enabled") { "false" }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.data.outbox.dispatch") { "false" }
    }

    /** A UUID as raw JDBC binds it: MySQL keeps UUIDs as binary(16), so the driver needs the bytes. */
    fun bind(uuid: UUID): Any =
        if (isMySql) {
            ByteBuffer
                .allocate(16)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
                .array()
        } else {
            uuid
        }
}

/** The print in English, for tests below the module that has the words. */
internal object EnglishWords : PrintedLanguage {
    override fun of(tag: String?): String = "en"

    override fun words(language: String): Map<String, String> = mapOf("title" to "Invoice")
}
