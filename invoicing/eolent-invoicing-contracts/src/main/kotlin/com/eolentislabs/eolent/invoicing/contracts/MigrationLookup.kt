package com.eolentislabs.eolent.invoicing.contracts

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

public data class LegacyLine(
    val position: Int,
    val narration: String,
    val quantity: BigDecimal,
    val lineTotal: BigDecimal,
    val taxRateId: UUID,
    val taxRatePercent: BigDecimal,
    /** The price of one unit as the old system held it, kept to two decimals; null when it holds none. */
    val unitPrice: BigDecimal? = null,
    /** The product of the line, which is loaded before the document. */
    val productId: UUID? = null,
    /** The line discount in percent (PRD DC1): 0 to 100, two decimals, only with a unit price. The total stays. */
    val discountPercent: BigDecimal = BigDecimal.ZERO,
)

/** One instalment of a loaded invoice: one per day, an amount above zero. */
public data class LegacyInstalment(
    val dueDate: LocalDate,
    val amount: BigDecimal,
)

/** A party of a loaded document as the old system printed it: its snapshot shows exactly this and nothing of today. */
public data class LegacyParty(
    val name: String,
    val registrationNumber: String? = null,
    val taxNumber: String? = null,
    val country: String? = null,
    val email: String? = null,
    val addressLine1: String? = null,
    val addressLine2: String? = null,
    val city: String? = null,
    val postalCode: String? = null,
    val region: String? = null,
)

public data class LegacyVatRow(
    val ratePercent: BigDecimal,
    val base: BigDecimal,
    val vat: BigDecimal,
    val baseAccounting: BigDecimal,
    val vatAccounting: BigDecimal,
)

/** An invoice of the old system, as the migration loads it (PRD G1 to G4): the stored figures are kept exactly. */
public data class LegacyInvoice(
    val legacyId: String,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val documentNumber: String,
    val currency: String,
    val issueDate: LocalDate,
    val taxPointDate: LocalDate,
    val dueDate: LocalDate,
    val paymentTermDays: Int,
    /**
     * The rate the old system converted with. A loaded invoice keeps the seller's accounting currency at the time of the
     * load (PRD I1): load the invoices whose rates are to another one before the seller's currency is changed.
     */
    val conversionRate: BigDecimal,
    val isReverseCharge: Boolean,
    val printLanguage: String?,
    val totalLines: BigDecimal,
    val grandTotal: BigDecimal,
    val totalLinesAccounting: BigDecimal,
    val grandTotalAccounting: BigDecimal,
    val lines: List<LegacyLine>,
    val vatRows: List<LegacyVatRow>,
    /** Without one the party as it is today is shown. */
    val printedSeller: LegacyParty? = null,
    val printedCustomer: LegacyParty? = null,
    val note: String? = null,
    /** Without one: bank transfer. */
    val paymentMethod: String? = null,
    val instalments: List<LegacyInstalment> = emptyList(),
    /** The document discount in percent (PRD DC2). The discount of a rate is its lines less its stored base. */
    val discountPercent: BigDecimal = BigDecimal.ZERO,
    /** The account the old system printed (PRD IS5); without any of the four the invoice has none. */
    val bankName: String? = null,
    val bankIban: String? = null,
    val bankSwift: String? = null,
    val bankAccountNumber: String? = null,
    /**
     * The seller's tax number the old system held, used in the document's copy when no printed seller is given; the rest
     * of that copy is the company of today.
     */
    val sellerTaxNumber: String? = null,
    /**
     * The customer's tax number the old system held, used in the document's copy when no printed customer is given, for a
     * number the party record does not carry (a repeat of another party's).
     */
    val customerTaxNumber: String? = null,
)

/**
 * A confirmed credit note of the old system, loaded after its invoice (PRD G5). Every quantity, total and VAT figure is
 * already a signed difference (CN8): what reduces the invoice is negative; a source with other signs is converted by the
 * migration run. The seller, the customer, the currency, the conversion rate and the snapshot are the invoice's.
 */
public data class LegacyCreditNote(
    /** The identifier in the old system, prefixed with the system; never that of an invoice. */
    val legacyId: String,
    /** The legacy identifier of the corrected invoice, which is loaded already. */
    val invoiceLegacyId: String,
    val documentNumber: String,
    val reason: String,
    val issueDate: LocalDate,
    /** The day the reason for the correction arose. */
    val taxPointDate: LocalDate,
    val totalLines: BigDecimal,
    /** Below zero. */
    val grandTotal: BigDecimal,
    val totalLinesAccounting: BigDecimal,
    val grandTotalAccounting: BigDecimal,
    val lines: List<LegacyLine>,
    val vatRows: List<LegacyVatRow>,
    /** Without one the party as the corrected invoice shows it stays. */
    val printedSeller: LegacyParty? = null,
    val printedCustomer: LegacyParty? = null,
    val note: String? = null,
    /** The document discount in percent (PRD DC2). The discount of a rate is its lines less its stored base. */
    val discountPercent: BigDecimal = BigDecimal.ZERO,
    /** As on a loaded invoice: used in the copy taken over from the corrected invoice. */
    val sellerTaxNumber: String? = null,
    val customerTaxNumber: String? = null,
)

/**
 * Something of the loaded documents to look at (PRD G3, G5): a stored figure that differs from the recomputation by the
 * rules of PRD I3 by more than one smallest unit, an invoice whose credit notes exceed CN5, or an invoice with a negative
 * total or VAT row (I3b).
 *
 * [field] is `totalLines`, `grandTotal` or `vat:<rate>`; `creditLimit:<rate>`: the credit notes of the invoice took
 * [stored] of a rate whose row allows [recomputed] (base, or VAT); `negativeTotal` and `negativeVat:<rate>`: the invoice
 * has the negative figure [stored].
 */
public data class MigrationDifference(
    val invoiceId: UUID,
    val documentNumber: String,
    val field: String,
    val stored: BigDecimal,
    val recomputed: BigDecimal,
)

public data class MigrationDifferencePage(
    val items: List<MigrationDifference>,
    val nextAfter: UUID?,
)

/** The migration port of the module (PRD G2, G3, G5), for the host that holds the permission `Invoicing.Migration.Resolve`. */
public interface InvoicingMigration {
    /** Loads or updates (by legacy id) one invoice; answers with its id. */
    public fun importInvoice(invoice: LegacyInvoice): UUID

    public fun resolveInvoice(legacyId: String): UUID?

    /**
     * Loads a confirmed credit note of the old system after its invoice and adds it to the invoice's credited totals,
     * whether or not it is within the limit of CN5 (the check lists those that are not). Loading it again (the same legacy
     * identifier) answers the credit note that was loaded and changes nothing. One whose invoice is not loaded is refused.
     */
    public fun importCreditNote(creditNote: LegacyCreditNote): UUID

    /** The loaded credit note that has this legacy identifier, or null. */
    public fun resolveCreditNote(legacyId: String): UUID?

    /**
     * The loaded invoices that wait for their first payment state: nothing has said it yet, and the old system does not
     * say it knows no payments of them. One loaded before the payments of its old system waits until they are loaded.
     * In the order of their ids, at most [limit], after [after].
     */
    public fun listAwaitingPaymentState(
        limit: Int,
        after: UUID? = null,
    ): List<UUID>

    /** The loaded invoices whose stored totals differ from the recomputation by more than one smallest unit. */
    public fun findDifferences(
        limit: Int,
        after: UUID?,
    ): MigrationDifferencePage
}
