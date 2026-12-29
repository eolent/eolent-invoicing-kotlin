package com.eolentislabs.eolent.invoicing.contracts

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A confirmed credit note as another module sees it (PRD K5). Every amount is a signed difference: what reduces the corrected
 * invoice is negative (CN8), so adding an invoice and its credit notes gives what remains. The parties are those of the
 * invoice's snapshot.
 */
public data class CreditNoteInfo(
    val id: UUID,
    val documentNumber: String,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val currency: String,
    /** The accounting currency of the corrected invoice. */
    val accountingCurrency: String,
    val issueDate: LocalDate,
    /** The day the reason for the correction arose. */
    val taxPointDate: LocalDate,
    val isReverseCharge: Boolean,
    val conversionRate: BigDecimal,
    val totalLines: BigDecimal,
    /** Below zero. */
    val grandTotal: BigDecimal,
    val totalLinesAccounting: BigDecimal,
    val grandTotalAccounting: BigDecimal,
    val vatRows: List<InvoiceVatInfo>,
    /** The seller and the customer as the corrected invoice named them, as JSON text. */
    val snapshot: String,
    val correctedInvoiceId: UUID,
    val correctedDocumentNumber: String,
    /** Why the invoice was corrected; it may name a person. */
    val reason: String,
)

/** What other modules may ask Invoicing about issued credit notes (PRD K5): never a draft, and never an invoice. */
public interface CreditNoteLookup {
    public fun get(id: UUID): CreditNoteInfo?

    /** At most [MAX_ITEMS] ids; the confirmed credit notes that exist. */
    public fun getMany(ids: Collection<UUID>): List<CreditNoteInfo>

    /** Confirmed credit notes whose document number contains [documentNumber], at most [limit]. */
    public fun search(
        documentNumber: String,
        limit: Int,
    ): List<CreditNoteInfo>

    /** Confirmed credit notes with a tax point date from [firstDay] to [lastDay], by id, after [after] when given. */
    public fun listByTaxPoint(
        firstDay: LocalDate,
        lastDay: LocalDate,
        limit: Int,
        after: UUID?,
    ): List<CreditNoteInfo>

    /** Every confirmed credit note of an invoice, the first confirmed first. */
    public fun listByInvoice(invoiceId: UUID): List<CreditNoteInfo>

    public companion object {
        public const val MAX_ITEMS: Int = 200
    }
}
