package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

public class MeasurementUnit(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var name: String = ""
    public var status: String = MasterStatuses.ACTIVE
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt

    public val isActive: Boolean get() = status == MasterStatuses.ACTIVE
}

public class Product(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var name: String = ""
    public var sku: String? = null
    public var unitId: UUID = UUID(0, 0)
    public var status: String = MasterStatuses.ACTIVE
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt

    public val isActive: Boolean get() = status == MasterStatuses.ACTIVE
}

public class CustomerGroup(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var name: String = ""
    public var status: String = MasterStatuses.ACTIVE
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt

    public val isActive: Boolean get() = status == MasterStatuses.ACTIVE
}

/** What Invoicing keeps about a customer: the group and the e-mail the invoices go to (PRD C1). */
public class CustomerSetting(
    public val id: UUID,
    public val customerCompanyId: UUID,
    public val createdAt: Instant,
) {
    public var customerGroupId: UUID? = null
    public var invoicingEmail: String? = null

    /** The customer's own payment term in days, 0 to 3650 (PRD CL1); null for the seller's. */
    public var paymentTermDays: Int? = null

    /** The credit limit (PRD CL2), not negative; set together with its currency. A warning only. */
    public var creditLimit: BigDecimal? = null

    /** The currency of the credit limit, ISO 4217. */
    public var creditCurrency: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt
}

public class PriceList(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var name: String = ""
    public var customerGroupId: UUID = UUID(0, 0)
    public var validFrom: LocalDate? = null
    public var validTo: LocalDate? = null
    public var status: String = MasterStatuses.ACTIVE
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt

    public val isActive: Boolean get() = status == MasterStatuses.ACTIVE

    public fun isValidOn(day: LocalDate): Boolean =
        (validFrom == null || !validFrom!!.isAfter(day)) && (validTo == null || !day.isAfter(validTo!!))
}

/** The price of one unit of a product in a price list, in one currency or in any (PRD P3). */
public class ProductPrice(
    public val id: UUID,
    public val priceListId: UUID,
    public val productId: UUID,
    public val createdAt: Instant,
) {
    public var currency: String? = null
        private set

    /** The code, or `*` for any currency; the column the unique index is over (a null would not be unique on both databases). */
    public var currencyKey: String = ANY_CURRENCY
        private set
    public var unitPrice: BigDecimal = BigDecimal.ZERO
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt

    public fun setCurrency(currency: String?) {
        this.currency = currency
        currencyKey = currency ?: ANY_CURRENCY
    }

    public companion object {
        public const val ANY_CURRENCY: String = "*"
    }
}

public data class ResolvedPrice(
    val priceId: UUID,
    val priceListId: UUID,
    val unitPrice: BigDecimal,
)

/** Price resolution (PRD P4), with every tie-break. */
public object PriceResolver {
    public fun resolve(
        candidates: Iterable<Pair<ProductPrice, PriceList>>,
        groupId: UUID,
        day: LocalDate,
        currency: String,
    ): ResolvedPrice? {
        val best =
            candidates
                .filter { (price, list) ->
                    list.isActive && list.customerGroupId == groupId && list.isValidOn(day) &&
                        (price.currency == null || price.currency == currency)
                }.sortedWith(
                    compareByDescending<Pair<ProductPrice, PriceList>> { if (it.first.currency == null) 0 else 1 }
                        .thenByDescending { it.second.validFrom ?: LocalDate.MIN }
                        .thenByDescending { it.first.createdAt }
                        .thenByDescending { it.first.id },
                ).firstOrNull() ?: return null
        return ResolvedPrice(best.first.id, best.second.id, best.first.unitPrice)
    }
}
