package com.eolentislabs.eolent.invoicing.application

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A seller of the old system, with its two number formats and one bank account. */
public data class LoadSeller(
    val companyId: UUID?,
    val defaultCurrency: String?,
    val accountingCurrency: String? = null,
    val defaultPaymentTermDays: Int? = null,
    val defaultPrintLanguage: String? = null,
    val defaultPaymentMethod: String? = null,
    val invoiceNumberFormat: String? = null,
    val creditNoteNumberFormat: String? = null,
    val bankAccountName: String? = null,
    val iban: String? = null,
    val accountNumber: String? = null,
    val swift: String? = null,
    val deactivated: Boolean? = null,
    val createdAt: Instant? = null,
)

/** A tax rate of the old system. */
public data class LoadTaxRate(
    val name: String?,
    val ratePercent: BigDecimal?,
    val validFrom: LocalDate? = null,
    val validTo: LocalDate? = null,
    val isStandard: Boolean? = null,
    val deactivated: Boolean? = null,
    val createdAt: Instant? = null,
)

/** A unit of measurement of the old system. */
public data class LoadUnit(
    val name: String?,
    val deactivated: Boolean? = null,
    val createdAt: Instant? = null,
)

/** A product of the old system; its unit is a loaded one. */
public data class LoadProduct(
    val name: String?,
    val unitId: UUID?,
    val sku: String? = null,
    val deactivated: Boolean? = null,
    val createdAt: Instant? = null,
)

/**
 * A confirmed invoice or credit note of the old system, with the figures it holds; nothing is recalculated. [lines] and
 * [vatRows] are JSON arrays in text, as one query of the old database gives them (`json_agg`, `JSON_ARRAYAGG`).
 *
 * [discountPercent] is the discount of the whole document, and a line with a `unitPrice` may have its own
 * `discountPercent`; the stored figures are checked against them by the rules of the module.
 *
 * A line has `position`, `narration`, `quantity`, `lineTotal` and `taxRate` (the legacy identifier of a loaded tax rate,
 * `source:entry:key`), and may have `taxRatePercent`, `product` (the legacy identifier of a loaded product) and
 * `unitPrice` (kept to two decimals; where quantity times price less the discount does not give `lineTotal`, the total stays and the
 * document is marked). [instalments], of an invoice only, is such an array too, each with `dueDate` and `amount`. A VAT
 * row has `ratePercent`, `base`, `vat` and may have `baseAccounting` and `vatAccounting`.
 *
 * `bankName`, `bankIban`, `bankSwift` and `bankAccountNumber` are the account an invoice asked to be paid to; without
 * them it has none, and no account of today is taken.
 *
 * The `seller…` and `customer…` fields are the party as the old system printed it: with a name they are shown exactly,
 * without one the party of today is taken and an invoice is marked. A tax number given without a name
 * (`sellerTaxNumber`, `customerTaxNumber`) goes into that copy of the party of today, also when the party record has none
 * or another, as for a number that repeats another party's. [paymentsKnown] says whether the old system says
 * what was paid of this invoice; without it the mapping says so by having payments or not. An invoice that nothing is
 * known of has no payment state and is marked where payments are installed; it is never taken for unpaid.
 */
public data class LoadInvoice(
    val documentNumber: String?,
    val issueDate: LocalDate?,
    val totalLines: BigDecimal?,
    val grandTotal: BigDecimal?,
    val lines: String?,
    val vatRows: String?,
    val sellerId: UUID? = null,
    val customerCompanyId: UUID? = null,
    val currency: String? = null,
    val documentType: String? = null,
    val correctsInvoiceId: UUID? = null,
    val reason: String? = null,
    val taxPointDate: LocalDate? = null,
    val dueDate: LocalDate? = null,
    val paymentTermDays: Int? = null,
    val printLanguage: String? = null,
    val isReverseCharge: Boolean? = null,
    val conversionRate: BigDecimal? = null,
    val totalLinesAccounting: BigDecimal? = null,
    val grandTotalAccounting: BigDecimal? = null,
    val paymentMethod: String? = null,
    val note: String? = null,
    val paymentsKnown: Boolean? = null,
    val sellerName: String? = null,
    val sellerRegistrationNumber: String? = null,
    val sellerTaxNumber: String? = null,
    val sellerCountry: String? = null,
    val sellerEmail: String? = null,
    val sellerAddressLine1: String? = null,
    val sellerAddressLine2: String? = null,
    val sellerCity: String? = null,
    val sellerPostalCode: String? = null,
    val customerName: String? = null,
    val customerRegistrationNumber: String? = null,
    val customerTaxNumber: String? = null,
    val customerCountry: String? = null,
    val customerEmail: String? = null,
    val customerAddressLine1: String? = null,
    val customerAddressLine2: String? = null,
    val customerCity: String? = null,
    val customerPostalCode: String? = null,
    val instalments: String? = null,
    val discountPercent: BigDecimal? = null,
    val bankName: String? = null,
    val bankIban: String? = null,
    val bankSwift: String? = null,
    val bankAccountNumber: String? = null,
)
