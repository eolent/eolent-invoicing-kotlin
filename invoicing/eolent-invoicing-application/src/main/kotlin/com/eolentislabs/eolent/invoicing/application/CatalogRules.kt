package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.ProductPrice
import java.math.BigDecimal
import java.util.UUID

// What a value of the catalog must be, for a request alone: the use cases check it, and the import also for a row that it
// then skips.

private const val MAX_SKU = 100
private const val MAX_PRODUCT_NAME = 255

/** The name as it is stored: trimmed, not blank and at most [max] characters. */
internal fun cleanName(
    name: String?,
    max: Int,
): String {
    val text = name?.trim()
    if (text.isNullOrEmpty() || text.length > max) Refusals.invalid("name")
    return text
}

/** The SKU as it is stored: trimmed, or null when blank. */
internal fun storedSku(sku: String?): String? = sku?.trim()?.takeIf { it.isNotEmpty() }

internal fun checkSku(stored: String?) {
    if (stored != null && stored.length > MAX_SKU) Refusals.invalid("sku")
}

/** The checks of an amount and a currency; answers the currency, or null for the price of any currency. */
internal fun checkPrice(
    amount: BigDecimal?,
    currency: String?,
): String? {
    if (amount == null || amount.signum() < 0 || !AmountLimits.holds(amount) || !InvoicingRules.decimals(amount, 2)) {
        Refusals.invalid("unitPrice")
    }
    if (currency.isNullOrBlank()) return null
    if (!InvoicingRules.isCurrency(currency)) Refusals.invalid("currency")
    return currency
}

/** What names a price (PRD P3): its list, product and currency, where no currency is a currency of its own. */
public data class PriceKey(
    val priceListId: UUID,
    val productId: UUID,
    val currency: String,
)

/** What the import of products and prices (PRD IM1) asks about a row before, or instead of, creating it. */
public class CatalogImportRows(
    private val store: CatalogStore,
) {
    /** The checks of a new product that need no data: the name and the SKU. */
    public fun checkProduct(
        name: String?,
        sku: String?,
    ) {
        cleanName(name, MAX_PRODUCT_NAME)
        checkSku(storedSku(sku))
    }

    /** What names a product (PRD P1): the SKU as it is stored, or null. */
    public fun productKey(sku: String?): String? = storedSku(sku)

    public fun productWithSku(sku: String?): UUID? = storedSku(sku)?.let(store::findProductBySku)

    /** The checks of a new price that need no data: a price list, the amount and the currency. */
    public fun checkPriceRow(
        priceListId: UUID?,
        unitPrice: BigDecimal?,
        currency: String?,
    ) {
        if (priceListId == null) Refusals.required("priceListId")
        checkPrice(unitPrice, currency)
    }

    public fun priceKey(
        priceListId: UUID?,
        productId: UUID?,
        currency: String?,
    ): PriceKey? =
        if (priceListId == null || productId == null) {
            null
        } else {
            PriceKey(priceListId, productId, currency?.takeUnless { it.isBlank() } ?: ProductPrice.ANY_CURRENCY)
        }

    public fun priceWith(key: PriceKey): UUID? = store.findPriceKey(key.priceListId, key.productId, key.currency)

    /** The units, products (by SKU) and price lists with one of these names, which come in lower case: name and id. */
    public fun unitsNamed(names: List<String>): List<Pair<String, UUID>> = store.findUnitsByNames(names)

    public fun productsWithSkus(skus: List<String>): List<Pair<String, UUID>> = store.findProductsBySkus(skus)

    public fun priceListsNamed(names: List<String>): List<Pair<String, UUID>> = store.findPriceListsByNames(names)
}
