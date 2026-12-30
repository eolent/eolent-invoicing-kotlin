package com.eolentislabs.eolent.invoicing.contracts

import com.eolentislabs.eolent.kernel.outbox.Outbox
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Where an invoice came from (PRD O1, O5): a record of another module. */
public data class InvoiceSource(
    /** The name of the calling module, at most 100 characters. */
    val module: String,
    /** The kind of the record, for example `order`, at most 100 characters. */
    val type: String,
    /** The identifier of the record in that module, at most 100 characters. */
    val id: String,
    /** What a user reads, for example the order number, at most 255 characters. It must not name a person. */
    val label: String? = null,
)

/** One line of a draft another module asks for (PRD O1): a unit price, or a typed total. */
public data class SourcedInvoiceLine(
    /** What is sold, in words. */
    val narration: String,
    /** Not zero, up to four decimals. */
    val quantity: BigDecimal,
    val taxRateId: UUID,
    val unitPrice: BigDecimal? = null,
    /** A typed total, used only when there is no unit price. */
    val lineTotal: BigDecimal? = null,
    val productId: UUID? = null,
    /**
     * The unit price is agreed in the source (PRD O4): it is required, the price lists do not replace it, and it is kept
     * until a user changes it.
     */
    val agreedPrice: Boolean = false,
    /** The line discount, 0 to 100 with up to two decimals; only on a line with a unit price (PRD DC1, DC6). */
    val discountPercent: BigDecimal? = null,
)

/** A draft invoice another module asks for (PRD O1). What is left out is defaulted as for a draft made in Invoicing. */
public data class SourcedInvoiceRequest(
    val source: InvoiceSource,
    val sellerId: UUID,
    /** The Parties company that is the customer. */
    val customerCompanyId: UUID,
    /** At least one line. */
    val lines: List<SourcedInvoiceLine>,
    /** The seller's default when null. */
    val currency: String? = null,
    /** The rate to the accounting currency; required in another currency than the seller's accounting currency. */
    val conversionRate: BigDecimal? = null,
    /** Today in UTC when null. */
    val issueDate: LocalDate? = null,
    /** The last day of the month before the issue date when null. */
    val taxPointDate: LocalDate? = null,
    /** The issue date plus the term when null. */
    val dueDate: LocalDate? = null,
    val paymentTermDays: Int? = null,
    val paymentMethod: String? = null,
    /** Whether the customer accounts for the VAT. */
    val isReverseCharge: Boolean = false,
    /** A bank account of the seller. */
    val bankAccountId: UUID? = null,
    val note: String? = null,
)

/** The invoice of a source. */
public data class SourcedInvoice(
    val id: UUID,
    /** `draft` or `confirmed`. */
    val status: String,
    /** Null for a draft. */
    val documentNumber: String?,
)

/**
 * The draft invoice another module asks for in its own unit of work (PRD O1 to O6, hub ADR 0009 decision 8). The host
 * grants the creation with `eolent.invoicing.accepts-sourced-invoices=true`, and the calling module checks its own
 * permission for the current principal first. There is no HTTP operation.
 */
public interface SourcedInvoices {
    /**
     * Creates a draft for a source in the current tenant, or returns the invoice the source already has, changing and
     * publishing nothing whatever the other values are. Call it inside your own unit of work, with the [outbox] that the
     * unit of work gives: it never commits, so the draft, its event and the audit entries are saved together with your own
     * changes, or nothing is. Of two calls at once one unit of work fails or is repeated by it; the repeat finds the
     * winner's invoice. A refusal by a rule of Invoicing is the validation error of the same rule over HTTP: let it end
     * your unit of work.
     *
     * @throws IllegalStateException the host has not granted the write.
     */
    public fun createDraft(
        request: SourcedInvoiceRequest,
        outbox: Outbox,
    ): SourcedInvoice

    /** The invoice of a source in the current tenant, a draft included, or null. */
    public fun findBySource(
        module: String,
        type: String,
        id: String,
    ): SourcedInvoice?
}
