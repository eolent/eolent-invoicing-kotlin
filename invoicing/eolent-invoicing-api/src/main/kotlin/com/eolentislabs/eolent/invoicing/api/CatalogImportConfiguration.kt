package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CatalogImportRows
import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingStores
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.ImportAction
import org.springframework.context.annotation.Bean

/** What a row of the import is (PRD IM1), as beans: the kernel checks each against the manifest at startup. */
public class CatalogImportConfiguration {
    @Bean
    public fun eolentInvoicingProductImport(
        catalog: CatalogService,
        stores: InvoicingStores,
        access: AccessEvaluator,
    ): ImportAction<CreateProductBody> = imports(catalog, stores, access).products()

    @Bean
    public fun eolentInvoicingPriceImport(
        catalog: CatalogService,
        stores: InvoicingStores,
        access: AccessEvaluator,
    ): ImportAction<PriceRow> = imports(catalog, stores, access).prices()

    private fun imports(
        catalog: CatalogService,
        stores: InvoicingStores,
        access: AccessEvaluator,
    ) = CatalogImports(catalog, CatalogImportRows(stores.catalog)) {
        val caller = TenantContext.currentCaller
        caller != null && access.holds(caller, TenantContext.currentTenantId, PermissionName("Invoicing.Catalog.Read"))
    }
}
