package com.eolentislabs.eolent.invoicing.load

import com.eolentislabs.eolent.invoicing.application.InvoicingLoading
import com.eolentislabs.eolent.invoicing.application.InvoicingMasterLoading
import com.eolentislabs.eolent.invoicing.application.LoadInvoice
import com.eolentislabs.eolent.invoicing.application.LoadMarker
import com.eolentislabs.eolent.invoicing.application.LoadProduct
import com.eolentislabs.eolent.invoicing.application.LoadSeller
import com.eolentislabs.eolent.invoicing.application.LoadTaxRate
import com.eolentislabs.eolent.invoicing.application.LoadUnit
import com.eolentislabs.eolent.invoicing.application.MigrationService
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingRecordTypes
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingStores
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingUnitOfWork
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.load.LoadRecord
import com.eolentislabs.eolent.load.LoadUniqueRule
import com.eolentislabs.eolent.load.LoadWriter
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

private const val MODULE = "invoicing"

// The load stores these texts without the spaces at their ends.
private fun stored(
    field: String,
    code: String,
): LoadUniqueRule = LoadUniqueRule(listOf(field), code) { it.trim() }

private val LoadRecord.marker: LoadMarker get() = { code, field -> mark(code, field) }

/**
 * The writers of `Invoicing.Seller`, `Invoicing.TaxRate`, `Invoicing.Unit`, `Invoicing.Product` and `Invoicing.Invoice`
 * (credit notes are rows of the last one, with `documentType` `creditNote`). After a load the number series are raised
 * above the numbers that were loaded. Import it in a load program that has the Invoicing module and the writers of
 * Parties, never in a web application.
 */
@Configuration(proxyBeanMethods = false)
public class InvoicingLoadConfiguration {
    @Bean
    public fun eolentInvoicingMasterLoading(
        stores: InvoicingStores,
        companies: CompanyLookup,
        ids: IdGenerator,
        unit: UnitOfWork,
        clock: ObjectProvider<Clock>,
    ): InvoicingMasterLoading =
        InvoicingMasterLoading(
            stores.sellers,
            stores.taxRates,
            stores.catalog,
            companies,
            ids,
            InvoicingUnitOfWork(unit),
            clock.getIfAvailable { Clock.systemUTC() },
        )

    @Bean
    public fun eolentInvoicingLoading(
        stores: InvoicingStores,
        migration: MigrationService,
        sequences: SequenceAdmin,
        unit: UnitOfWork,
        modules: ModuleSet,
    ): InvoicingLoading =
        InvoicingLoading(
            stores.sellers,
            stores.taxRates,
            stores.catalog,
            stores.invoices,
            migration,
            sequences,
            InvoicingUnitOfWork(unit),
            modules.find("payments") != null,
        )

    @Bean
    public fun eolentInvoicingSellerLoadWriter(
        master: InvoicingMasterLoading,
        documents: InvoicingLoading,
    ): LoadWriter<LoadSeller> =
        LoadWriter(
            MODULE,
            "Seller",
            InvoicingRecordTypes.seller,
            LoadSeller::class,
            create = { request, record -> master.createSeller(request, record.legacyId, record.marker) },
            rebuild = documents::raiseSeries,
            mayMark = InvoicingMasterLoading.SELLER_MARKS,
            // What a plan says of the values that a run refuses, with the code the run gives.
            unique = listOf(LoadUniqueRule(listOf("companyId"), "Invoicing.Seller.AlreadyRegistered")),
        )

    @Bean
    public fun eolentInvoicingTaxRateLoadWriter(master: InvoicingMasterLoading): LoadWriter<LoadTaxRate> =
        LoadWriter(
            MODULE,
            "TaxRate",
            InvoicingRecordTypes.taxRate,
            LoadTaxRate::class,
            create = { request, record -> master.createTaxRate(request, record.legacyId) },
            unique = listOf(stored("name", "Invoicing.TaxRate.NameExists")),
        )

    @Bean
    public fun eolentInvoicingUnitLoadWriter(master: InvoicingMasterLoading): LoadWriter<LoadUnit> =
        LoadWriter(
            MODULE,
            "Unit",
            InvoicingRecordTypes.unit,
            LoadUnit::class,
            create = { request, record -> master.createUnit(request, record.legacyId) },
            unique = listOf(stored("name", "Invoicing.Unit.NameExists")),
        )

    @Bean
    public fun eolentInvoicingProductLoadWriter(master: InvoicingMasterLoading): LoadWriter<LoadProduct> =
        LoadWriter(
            MODULE,
            "Product",
            InvoicingRecordTypes.product,
            LoadProduct::class,
            create = { request, record -> master.createProduct(request, record.legacyId, record.marker) },
            mayMark = InvoicingMasterLoading.PRODUCT_MARKS,
            unique = listOf(stored("sku", "Invoicing.Product.SkuExists")),
        )

    @Bean
    public fun eolentInvoicingInvoiceLoadWriter(documents: InvoicingLoading): LoadWriter<LoadInvoice> =
        LoadWriter(
            MODULE,
            "Invoice",
            InvoicingRecordTypes.invoice,
            LoadInvoice::class,
            create = { request, record ->
                if (record.refersToErased("customerCompanyId")) {
                    record.mark("Invoicing.Legacy.CustomerErased", "customerCompanyId")
                }
                documents.createDocument(request, record.legacyId, record.loads("Payments.Payment"), record.marker)
            },
            rebuild = documents::raiseSeries,
            mayMark = InvoicingLoading.INVOICE_MARKS,
            unique = listOf(LoadUniqueRule(listOf("sellerId", "documentNumber"), "Invoicing.Legacy.NumberExists")),
            // An issued document of a customer erased since is loaded as one issued before the erasure exists
            // (hub spec/load.md section 9.3).
            resolvesErased = listOf("customerCompanyId"),
        )
}
