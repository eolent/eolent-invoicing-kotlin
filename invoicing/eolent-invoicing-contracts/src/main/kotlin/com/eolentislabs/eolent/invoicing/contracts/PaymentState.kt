package com.eolentislabs.eolent.invoicing.contracts

import java.util.UUID

public object InvoicePaymentStates {
    public const val UNPAID: String = "unpaid"
    public const val PARTLY_PAID: String = "partlyPaid"
    public const val PAID: String = "paid"
}

/** The one write other modules may make (PRD K3): set the payment state of a confirmed invoice. */
public interface InvoicePaymentState {
    /** True when the update was applied; false when [version] is not newer than the stored one (it is then ignored). */
    public fun update(
        invoiceId: UUID,
        state: String,
        paidAmount: java.math.BigDecimal,
        version: Long,
    ): Boolean
}

public data class SellerInfo(
    val id: UUID,
    val accountingCurrency: String,
    val isActive: Boolean,
)

/** The seller lookup (PRD K4). */
public interface SellerLookup {
    public fun get(id: UUID): SellerInfo?
}
