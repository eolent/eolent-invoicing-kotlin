package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What a draft asked the platform for when it was confirmed: the sequence to take the counter from, and how to write it. */
public data class NumberRequest(
    val sequenceKey: String,
    val format: String,
    val year: Int,
)

/** An invoice: a draft until it is confirmed, then final (PRD I3 to I5). [version] is what the API shows as its ETag. */
public class Invoice(
    public val id: UUID,
    public val createdAt: Instant,
) {
    public var documentType: String = DocumentTypes.INVOICE
    public var correctsInvoiceId: UUID? = null
    public var sellerId: UUID = UUID(0, 0)
    public var customerCompanyId: UUID = UUID(0, 0)
    public var currency: String = ""
    public var issueDate: LocalDate = LocalDate.EPOCH
    public var taxPointDate: LocalDate = LocalDate.EPOCH
    public var dueDate: LocalDate = LocalDate.EPOCH
    public var paymentTermDays: Int = 0
    public var printLanguage: String? = null
    public var isReverseCharge: Boolean = false
    public var bankAccountId: UUID? = null
    public var paymentMethod: String = PaymentMethods.BANK_TRANSFER
    public var paidAtConfirmation: Boolean = false
    public var paymentState: String? = null
    public var paidAmount: BigDecimal? = null
    public var paymentStateVersion: Long? = null
    public var paymentStateAsOf: Instant? = null
    public var note: String? = null
    public var conversionRate: BigDecimal = BigDecimal.ONE

    /**
     * The seller's accounting currency when [conversionRate] was set (PRD I1); null in a duplicate whose rate must be set
     * again, and in rows older than this property, which take the seller's.
     */
    public var accountingCurrency: String? = null
    public var status: String = InvoiceStatuses.DRAFT
    public var documentNumber: String? = null
    public var confirmedAt: Instant? = null
    public var totalLines: BigDecimal? = null
    public var grandTotal: BigDecimal? = null
    public var totalLinesAccounting: BigDecimal? = null
    public var grandTotalAccounting: BigDecimal? = null

    /** The seller and the customer as they were at confirmation (PRD I4), as JSON text. Never in an audit entry. */
    public var snapshot: String? = null
    public var snapshotSource: String? = null

    /** True for an invoice loaded with its old number (PRD N4). */
    public var legacyNumber: Boolean = false

    /** Internal (PRD G1): never in the API and never in a lookup result. */
    public var legacyId: String? = null
    public var version: String = ""
    public var updatedAt: Instant = createdAt
    public val lines: MutableList<InvoiceLine> = mutableListOf()
    public val vatRows: MutableList<InvoiceVatRow> = mutableListOf()

    /** Set while the invoice waits for its number; the store hands it to the platform's sequence service. */
    public var numberRequest: NumberRequest? = null

    public val isDraft: Boolean get() = status == InvoiceStatuses.DRAFT

    public fun calculate(): InvoiceTotals = InvoiceCalculator.calculate(lines.map { it.lineTotal to it.taxRatePercent }, conversionRate)

    /** Asks for a number from the series; the number comes with the save. */
    public fun requestNumber(
        sequenceKey: String,
        format: String,
        year: Int,
    ) {
        numberRequest = NumberRequest(sequenceKey, format, year)
    }

    /** Takes the counter the platform handed out. */
    public fun assignNumber(counter: Long) {
        val request = checkNotNull(numberRequest) { "No number was requested." }
        documentNumber = NumberFormat.render(request.format, request.year, counter)
        numberRequest = null
    }
}

public class InvoiceLine(
    public val id: UUID,
    public val invoiceId: UUID,
    public val createdAt: Instant,
) {
    public var position: Int = 0
    public var productId: UUID? = null
    public var narration: String = ""
    public var quantity: BigDecimal = BigDecimal.ONE
    public var unitPrice: BigDecimal? = null
    public var taxRateId: UUID = UUID(0, 0)
    public var taxRatePercent: BigDecimal = BigDecimal.ZERO
    public var lineTotal: BigDecimal = BigDecimal.ZERO
}

public class InvoiceVatRow(
    public val id: UUID,
    public val invoiceId: UUID,
) {
    public var ratePercent: BigDecimal = BigDecimal.ZERO
    public var base: BigDecimal = BigDecimal.ZERO
    public var vat: BigDecimal = BigDecimal.ZERO
    public var total: BigDecimal = BigDecimal.ZERO
    public var baseAccounting: BigDecimal = BigDecimal.ZERO
    public var vatAccounting: BigDecimal = BigDecimal.ZERO
    public var totalAccounting: BigDecimal = BigDecimal.ZERO
}

/** The print link of a confirmed invoice (PRD I12). The secret is never stored, only [tokenHash]. */
public class PrintLink(
    public val id: UUID,
    public val invoiceId: UUID,
    public val tokenHash: ByteArray,
    public val createdAt: Instant,
    public val expiresAt: Instant,
) {
    public var usedAt: Instant? = null

    public companion object {
        public val LIFETIME: java.time.Duration = java.time.Duration.ofMinutes(1)
    }
}
