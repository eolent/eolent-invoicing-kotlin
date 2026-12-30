package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CatalogImportRows
import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.web.api.ImportAction
import com.eolentislabs.eolent.web.api.ImportKey
import com.eolentislabs.eolent.web.api.ImportMatch
import com.eolentislabs.eolent.web.api.ImportReference
import java.math.BigDecimal
import java.util.UUID

private const val MODULE = "invoicing"
private const val MANAGE = "Invoicing.Catalog.Manage"

/** A row of the import of prices: the body of a new price, and the list that the address of an ordinary create names. */
public data class PriceRow(
    val priceListId: UUID?,
    val productId: UUID?,
    val currency: String?,
    val unitPrice: BigDecimal?,
)

/**
 * What a row of an imported product or price is (PRD IM1), made by the ordinary use case of a create, so every rule of a
 * create holds for every row, also between two rows of one request. Units, customer groups and price lists are not
 * imported: a row names them, and they exist before.
 */
internal class CatalogImports(
    private val catalog: CatalogService,
    private val rows: CatalogImportRows,
    /** Only records the caller can see are matched (spec/import.md section 4): without reading the catalog nothing is. */
    private val mayReadCatalog: () -> Boolean,
) {
    // A product is named by its SKU, unique in the tenant when given: a row without one has no key.
    fun products(): ImportAction<CreateProductBody> =
        ImportAction(
            module = MODULE,
            entity = "Product",
            collectionPath = "/api/v1/products",
            operationPrefix = "invoicingProducts",
            importPermission = "Invoicing.Products.Import",
            createPermission = MANAGE,
            properties = setOf("name", "sku", "unitId"),
            read = ::product,
            validate = { rows.checkProduct(it.name, it.sku) },
            create = { catalog.createProduct(it.name, it.sku, it.unitId).id },
            key = ImportKey("sku", of = { rows.productKey(it.sku) }, find = { rows.productWithSku(it.sku) }),
            references = listOf(reference("unitId", rows::unitsNamed)),
        )

    // A price is the one of its list, product and currency (PRD P3). A row whose price exists is skipped, also when it says
    // another amount: an import changes nothing.
    fun prices(): ImportAction<PriceRow> =
        ImportAction(
            module = MODULE,
            entity = "ProductPrice",
            collectionPath = "/api/v1/prices",
            operationPrefix = "invoicingProductPrices",
            importPermission = "Invoicing.ProductPrices.Import",
            createPermission = MANAGE,
            properties = setOf("priceListId", "productId", "currency", "unitPrice"),
            read = ::price,
            validate = { rows.checkPriceRow(it.priceListId, it.unitPrice, it.currency) },
            // The check above has refused a row without a list.
            create = { catalog.createPrice(it.priceListId!!, it.productId, it.currency, it.unitPrice).id },
            key =
                ImportKey(
                    "productId",
                    of = { rows.priceKey(it.priceListId, it.productId, it.currency) },
                    find = { rows.priceKey(it.priceListId, it.productId, it.currency)?.let(rows::priceWith) },
                ),
            // The list by its name, the product by its SKU.
            references = listOf(reference("priceListId", rows::priceListsNamed), reference("productId", rows::productsWithSkus)),
        )

    private fun reference(
        property: String,
        find: (List<String>) -> List<Pair<String, UUID>>,
    ) = ImportReference(
        property,
        find = { names -> if (mayReadCatalog()) find(names).map { ImportMatch(it.first, it.second) } else emptyList() },
    )

    private fun product(values: Map<String, Any?>): CreateProductBody {
        val row = RowValues(values)
        val product = CreateProductBody(row.text("name"), row.text("sku"), row.id("unitId"))
        row.throwIfAny()
        return product
    }

    private fun price(values: Map<String, Any?>): PriceRow {
        val row = RowValues(values)
        val price = PriceRow(row.id("priceListId"), row.id("productId"), row.text("currency"), row.number("unitPrice"))
        row.throwIfAny()
        return price
    }
}

// The values of a row in the types of the create request: a value of another type is Eolent.Validation.Invalid, never
// converted.
private class RowValues(
    private val values: Map<String, Any?>,
) {
    private val problems = mutableListOf<ValidationItem>()

    fun text(name: String): String? {
        val value = values[name]
        if (value != null && value !is String) invalid(name)
        return value as? String
    }

    fun number(name: String): BigDecimal? {
        val value = values[name] ?: return null
        val number = (value as? Number)?.let { it.toString().toBigDecimalOrNull() }
        if (number == null) invalid(name)
        return number
    }

    fun id(name: String): UUID? {
        val text = text(name) ?: return null
        val id = runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() }
        if (id == null) invalid(name)
        return id
    }

    fun throwIfAny() {
        if (problems.isNotEmpty()) throw ValidationException(problems.toList())
    }

    private fun invalid(name: String) {
        problems += ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/$name"))
    }
}
