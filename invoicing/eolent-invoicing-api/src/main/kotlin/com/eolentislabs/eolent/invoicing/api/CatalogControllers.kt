package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.invoicing.application.CustomerTerms
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.domain.CustomerSetting
import com.eolentislabs.eolent.invoicing.domain.PriceList
import com.eolentislabs.eolent.invoicing.domain.Product
import com.eolentislabs.eolent.invoicing.domain.ProductPrice
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** The product operations of the manifest (`invoicingProducts*`). */
@RestController
public class ProductsController(
    private val catalog: CatalogService,
) {
    @GetMapping("/api/v1/products")
    @EolentOperation("invoicingProductsList")
    public fun list(
        @RequestParam(required = false) includeDeactivated: Boolean?,
        request: HttpServletRequest,
    ): MasterList<ProductResponse> =
        MasterList(catalog.listProducts(includeDeactivated == true, request.getParameter("q"), LIST_LIMIT).map(::show))

    @PostMapping("/api/v1/products")
    @EolentOperation("invoicingProductsCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateProductBody,
        response: HttpServletResponse,
    ): ProductResponse {
        val product = catalog.createProduct(body.name, body.sku, body.unitId)
        response.setHeader("Location", "/api/v1/products/${product.id}")
        return shown(product, response)
    }

    @GetMapping("/api/v1/products/{productId}")
    @EolentOperation("invoicingProductsGet")
    public fun get(
        @PathVariable productId: String,
        response: HttpServletResponse,
    ): ProductResponse = shown(catalog.getProduct(id(productId)), response)

    @PatchMapping("/api/v1/products/{productId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingProductsUpdate", ifMatch = true)
    public fun update(
        @PathVariable productId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = ProductPatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ProductResponse = shown(catalog.updateProduct(id(productId), patch) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/products/{productId}/deactivate")
    @EolentOperation("invoicingProductsDeactivate", ifMatch = true)
    public fun deactivate(
        @PathVariable productId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ProductResponse = shown(catalog.setProductActive(id(productId), false) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/products/{productId}/reactivate")
    @EolentOperation("invoicingProductsReactivate", ifMatch = true)
    public fun reactivate(
        @PathVariable productId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ProductResponse = shown(catalog.setProductActive(id(productId), true) { request.requireIfMatch(it.version) }, response)

    private fun shown(
        product: Product,
        response: HttpServletResponse,
    ): ProductResponse {
        response.version(product.version)
        return show(product)
    }

    private companion object {
        const val LIST_LIMIT = 200
    }
}

/** The price list and price operations of the manifest (`invoicingPriceLists*`, `invoicingProductPrices*`). */
@RestController
public class PriceListsController(
    private val catalog: CatalogService,
) {
    @GetMapping("/api/v1/price-lists")
    @EolentOperation("invoicingPriceListsList")
    public fun list(
        @RequestParam(required = false) includeDeactivated: Boolean?,
    ): MasterList<PriceListResponse> = MasterList(catalog.listPriceLists(includeDeactivated == true).map(::show))

    @PostMapping("/api/v1/price-lists")
    @EolentOperation("invoicingPriceListsCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreatePriceListBody,
        response: HttpServletResponse,
    ): PriceListResponse {
        val list = catalog.createPriceList(body.name, body.customerGroupId, body.validFrom, body.validTo)
        response.setHeader("Location", "/api/v1/price-lists/${list.id}")
        return shown(list, response)
    }

    @GetMapping("/api/v1/price-lists/{priceListId}")
    @EolentOperation("invoicingPriceListsGet")
    public fun get(
        @PathVariable priceListId: String,
        response: HttpServletResponse,
    ): PriceListResponse = shown(catalog.getPriceList(id(priceListId)), response)

    @PatchMapping("/api/v1/price-lists/{priceListId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingPriceListsUpdate", ifMatch = true)
    public fun update(
        @PathVariable priceListId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = PriceListPatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PriceListResponse = shown(catalog.updatePriceList(id(priceListId), patch) { request.requireIfMatch(it.version) }, response)

    @DeleteMapping("/api/v1/price-lists/{priceListId}")
    @EolentOperation("invoicingPriceListsDelete", ifMatch = true)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun delete(
        @PathVariable priceListId: String,
        request: HttpServletRequest,
    ) {
        catalog.deletePriceList(id(priceListId)) { request.requireIfMatch(it.version) }
    }

    @PostMapping("/api/v1/price-lists/{priceListId}/deactivate")
    @EolentOperation("invoicingPriceListsDeactivate", ifMatch = true)
    public fun deactivate(
        @PathVariable priceListId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PriceListResponse = shown(catalog.setPriceListActive(id(priceListId), false) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/price-lists/{priceListId}/reactivate")
    @EolentOperation("invoicingPriceListsReactivate", ifMatch = true)
    public fun reactivate(
        @PathVariable priceListId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PriceListResponse = shown(catalog.setPriceListActive(id(priceListId), true) { request.requireIfMatch(it.version) }, response)

    @GetMapping("/api/v1/price-lists/{priceListId}/prices")
    @EolentOperation("invoicingProductPricesList")
    public fun listPrices(
        @PathVariable priceListId: String,
    ): MasterList<PriceResponse> {
        val list = id(priceListId).also { catalog.getPriceList(it) }
        return MasterList(catalog.listPrices(list).map(::show))
    }

    @PostMapping("/api/v1/price-lists/{priceListId}/prices")
    @EolentOperation("invoicingProductPricesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun createPrice(
        @PathVariable priceListId: String,
        @RequestBody body: CreatePriceBody,
        response: HttpServletResponse,
    ): PriceResponse {
        val price = catalog.createPrice(id(priceListId), body.productId, body.currency, body.unitPrice)
        response.setHeader("Location", "/api/v1/prices/${price.id}")
        return shownPrice(price, response)
    }

    @PatchMapping("/api/v1/prices/{priceId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingProductPricesUpdate", ifMatch = true)
    public fun updatePrice(
        @PathVariable priceId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = PricePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PriceResponse = shownPrice(catalog.updatePrice(id(priceId), patch) { request.requireIfMatch(it.version) }, response)

    @DeleteMapping("/api/v1/prices/{priceId}")
    @EolentOperation("invoicingProductPricesDelete", ifMatch = true)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun deletePrice(
        @PathVariable priceId: String,
        request: HttpServletRequest,
    ) {
        catalog.deletePrice(id(priceId)) { request.requireIfMatch(it.version) }
    }

    private fun shown(
        list: PriceList,
        response: HttpServletResponse,
    ): PriceListResponse {
        response.version(list.version)
        return show(list)
    }

    private fun shownPrice(
        price: ProductPrice,
        response: HttpServletResponse,
    ): PriceResponse {
        response.version(price.version)
        return show(price)
    }
}

/** The invoicing settings of a customer and the price an invoice would get for a product. */
@RestController
public class CustomerSettingsController(
    private val catalog: CatalogService,
    private val invoices: InvoiceService,
    private val json: JsonMapper,
) {
    @GetMapping("/api/v1/customers/{customerCompanyId}/invoicing-settings")
    @EolentOperation("invoicingCustomerSettingsGet")
    public fun get(
        @PathVariable customerCompanyId: String,
        response: HttpServletResponse,
    ): CustomerSettingsResponse {
        val settings =
            catalog.getSettings(id(customerCompanyId)) ?: throw com.eolentislabs.eolent.kernel.errors
                .NotFoundException()
        response.version(settings.version)
        return show(settings)
    }

    @PutMapping("/api/v1/customers/{customerCompanyId}/invoicing-settings")
    @EolentOperation("invoicingCustomerSettingsPut")
    public fun put(
        @PathVariable customerCompanyId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = SettingsBody::class))])
        @RequestBody json: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): CustomerSettingsResponse {
        val body = settingsBody(json)

        // The term and the limit change only when the body names them, so that a client from before them does not clear
        // what another one set; null clears.
        fun terms(existing: CustomerSetting?) =
            CustomerTerms(
                if (json.has("paymentTermDays")) body.paymentTermDays else existing?.paymentTermDays,
                if (json.has("creditLimit")) body.creditLimit else existing?.creditLimit,
                if (json.has("creditCurrency")) body.creditCurrency else existing?.creditCurrency,
            )

        // Settings that exist are changed under If-Match; a customer without settings gets them without one.
        val settings =
            catalog.setSettings(id(customerCompanyId), body.customerGroupId, body.invoicingEmail, ::terms) { existing ->
                existing?.let { request.requireIfMatch(it.version) }
            }
        response.version(settings.version)
        return show(settings)
    }

    private fun settingsBody(node: JsonNode): SettingsBody {
        val days = node.get("paymentTermDays")
        val body =
            if (node.isObject && days?.isFloatingPointNumber != true) {
                runCatching { json.treeToValue(node, SettingsBody::class.java) }.getOrNull()
            } else {
                null
            }
        return body ?: throw ValidationException.of(PlatformErrors.Items.MALFORMED, ProblemLocation.Pointer(""))
    }

    @GetMapping("/api/v1/invoices/{invoiceId}/price")
    @EolentOperation("invoicingInvoicePrice")
    public fun price(
        @PathVariable invoiceId: String,
        @RequestParam(required = true) productId: String,
    ): PriceQueryResponse {
        val invoice = invoices.getRequired(id(invoiceId))
        val product = runCatching { java.util.UUID.fromString(productId) }.getOrNull() ?: throw invalidParameter("productId")
        val price = catalog.findProduct(product)?.takeIf { it.isActive }?.let { invoices.priceOf(invoice, product) }
        return PriceQueryResponse(price != null, price?.unitPrice, price?.priceListId, price?.priceId)
    }
}
