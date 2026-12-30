package com.eolentislabs.eolent.invoicing.contracts

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One VAT row of an issued invoice, in the invoice currency and in the accounting currency. */
public data class InvoiceVatInfo(
    val ratePercent: BigDecimal,
    val base: BigDecimal,
    val vat: BigDecimal,
    val total: BigDecimal,
    val baseAccounting: BigDecimal,
    val vatAccounting: BigDecimal,
    val totalAccounting: BigDecimal,
)

/** One instalment of an issued invoice. */
public data class InvoiceInstalmentInfo(
    val dueDate: LocalDate,
    /** In the invoice currency. */
    val amount: BigDecimal,
)

/** A confirmed invoice, as other modules see it (PRD K1): never the legacy identifier, and never a draft. */
public data class InvoiceInfo(
    val id: UUID,
    val documentNumber: String,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val currency: String,
    val accountingCurrency: String,
    val issueDate: LocalDate,
    val taxPointDate: LocalDate,
    val dueDate: LocalDate,
    val isReverseCharge: Boolean,
    val conversionRate: BigDecimal,
    val totalLines: BigDecimal,
    val grandTotal: BigDecimal,
    val totalLinesAccounting: BigDecimal,
    val grandTotalAccounting: BigDecimal,
    val vatRows: List<InvoiceVatInfo>,
    /** The seller and the customer as they were at confirmation (PRD I4), as JSON text. */
    val snapshot: String,
    val paymentMethod: String,
    val paidAtConfirmation: Boolean,
    /** The sum of the grand totals of the invoice's confirmed credit notes: zero or negative (PRD CN9). */
    val creditedTotal: BigDecimal = BigDecimal.ZERO,
    /** That sum in the accounting currency. */
    val creditedTotalAccounting: BigDecimal = BigDecimal.ZERO,
    /** Where the invoice came from (PRD O5); null for one made in Invoicing. */
    val source: InvoiceSource? = null,
    /** The instalments the invoice is paid in, by date (PRD IP2); empty for one paid at once. Credit notes do not change them. */
    val instalments: List<InvoiceInstalmentInfo> = emptyList(),
)

/** What other modules may ask Invoicing about confirmed invoices, in the current tenant (PRD K1). */
public interface InvoiceLookup {
    public fun get(id: UUID): InvoiceInfo?

    /** At most [MAX_ITEMS] ids; the confirmed invoices that exist. */
    public fun getMany(ids: Collection<UUID>): List<InvoiceInfo>

    /** Confirmed invoices whose document number is [documentNumber], at most [limit]. */
    public fun search(
        documentNumber: String,
        limit: Int,
    ): List<InvoiceInfo>

    /** Confirmed invoices with a tax point date from [firstDay] to [lastDay], by id, after [after] when given. */
    public fun listByTaxPoint(
        firstDay: LocalDate,
        lastDay: LocalDate,
        limit: Int,
        after: UUID?,
    ): List<InvoiceInfo>

    public companion object {
        public const val MAX_ITEMS: Int = 200
    }
}
