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
)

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

/** The migration port of the module (PRD G2, G3), for the host that holds the permission `Invoicing.Migration.Resolve`. */
public interface InvoicingMigration {
    /** Loads or updates (by legacy id) one invoice; answers with its id. */
    public fun importInvoice(invoice: LegacyInvoice): UUID

    public fun resolveInvoice(legacyId: String): UUID?

    /** The loaded invoices whose stored totals differ from the recomputation by more than one smallest unit. */
    public fun findDifferences(
        limit: Int,
        after: UUID?,
    ): MigrationDifferencePage
}
