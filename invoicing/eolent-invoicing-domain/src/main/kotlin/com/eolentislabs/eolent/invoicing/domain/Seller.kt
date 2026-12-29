package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A selling organisation of the tenant: a Parties company plus the invoicing settings (PRD S1). */
public class Seller(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var companyId: UUID = UUID(0, 0)
    public var defaultCurrency: String = ""
    public var accountingCurrency: String = ""
    public var defaultPaymentTermDays: Int = 0
    public var defaultPrintLanguage: String? = null
    public var defaultPaymentMethod: String = PaymentMethods.BANK_TRANSFER
    public var status: String = MasterStatuses.ACTIVE
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt
    public val bankAccounts: MutableList<SellerBankAccount> = mutableListOf()
    public val series: MutableList<NumberSeries> = mutableListOf()

    public val isActive: Boolean get() = status == MasterStatuses.ACTIVE
    public val activeInvoiceSeries: NumberSeries?
        get() = activeSeries(DocumentTypes.INVOICE)

    /** The active credit note series, or null (PRD N1, CN7). */
    public val activeCreditNoteSeries: NumberSeries?
        get() = activeSeries(DocumentTypes.CREDIT_NOTE)

    /** The active series of a document type, or null. */
    public fun activeSeries(documentType: String): NumberSeries? = series.firstOrNull { it.isActive && it.documentType == documentType }
}

public class SellerBankAccount(
    public val id: UUID,
    public val sellerId: UUID,
    public val createdAt: Instant,
) {
    public var name: String = ""
    public var iban: String? = null
    public var swift: String? = null
    public var accountNumber: String? = null
    public var isDefault: Boolean = false
        private set

    /** `true` for the default account and null for every other: a unique index over this column allows at most one default. */
    public var defaultMarker: Boolean? = null
        private set

    public fun setDefault(value: Boolean) {
        isDefault = value
        defaultMarker = if (value) true else null
    }
}

public class NumberSeries(
    public val id: UUID,
    public val sellerId: UUID,
    public val createdAt: Instant,
) {
    public var documentType: String = DocumentTypes.INVOICE
    public var format: String = ""
    public var firstCounter: Long = 1
    public var status: String = SeriesStatuses.ACTIVE
        private set
    public var activeMarker: Boolean? = true
        private set

    public val isActive: Boolean get() = status == SeriesStatuses.ACTIVE

    public fun retire() {
        status = SeriesStatuses.RETIRED
        activeMarker = null
    }
}

public class TaxRate(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var name: String = ""
    public var ratePercent: BigDecimal = BigDecimal.ZERO
    public var validFrom: LocalDate? = null
    public var validTo: LocalDate? = null
    public var isStandard: Boolean = false
    public var status: String = MasterStatuses.ACTIVE
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt

    public val isActive: Boolean get() = status == MasterStatuses.ACTIVE
}
