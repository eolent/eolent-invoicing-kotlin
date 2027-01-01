package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.web.api.ImportAction
import com.eolentislabs.eolent.web.api.ImportEndpoints
import com.eolentislabs.eolent.web.api.ImportResponse
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The import of products and of prices (hub spec/import.md, PRD IM1). The kernel does the work; [CatalogImports] says
 * what a row is.
 */
@RestController
public class ImportsController(
    private val imports: ImportEndpoints,
    private val products: ImportAction<CreateProductBody>,
    private val prices: ImportAction<PriceRow>,
) {
    @PostMapping("/api/v1/products/actions/import")
    @EolentOperation(
        "invoicingProductsImport",
        idempotent = true,
        alsoRequires = ["Invoicing.Catalog.Manage"],
        dryRunUnkeyed = true,
    )
    public fun importProducts(request: HttpServletRequest): ImportResponse = imports.run(products, request)

    @PostMapping("/api/v1/prices/actions/import")
    @EolentOperation(
        "invoicingProductPricesImport",
        idempotent = true,
        alsoRequires = ["Invoicing.Catalog.Manage"],
        dryRunUnkeyed = true,
    )
    public fun importPrices(request: HttpServletRequest): ImportResponse = imports.run(prices, request)
}
