package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.CreditCalculation
import com.eolentislabs.eolent.invoicing.domain.CustomerGroup
import com.eolentislabs.eolent.invoicing.domain.CustomerSetting
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceCalculator
import com.eolentislabs.eolent.invoicing.domain.InvoiceTotals
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.MeasurementUnit
import com.eolentislabs.eolent.invoicing.domain.PriceList
import com.eolentislabs.eolent.invoicing.domain.Product
import com.eolentislabs.eolent.invoicing.domain.ProductPrice
import com.eolentislabs.eolent.invoicing.domain.Rounding
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The list of a small master record: a tenant has a handful, so it is one page. */
public data class MasterList<T>(
    val items: List<T>,
)

/** A unit or a customer group, as the API shows it. */
public data class NamedResponse(
    val id: UUID,
    val name: String,
    val status: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A product, as the API shows it. */
public data class ProductResponse(
    val id: UUID,
    val name: String,
    val sku: String?,
    val unitId: UUID,
    val status: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A price list, as the API shows it. */
public data class PriceListResponse(
    val id: UUID,
    val name: String,
    val customerGroupId: UUID,
    val validFrom: LocalDate?,
    val validTo: LocalDate?,
    val status: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A price, as the API shows it. */
public data class PriceResponse(
    val id: UUID,
    val priceListId: UUID,
    val productId: UUID,
    val currency: String?,
    val unitPrice: BigDecimal,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The invoicing settings of a customer. */
public data class CustomerSettingsResponse(
    val customerCompanyId: UUID,
    val customerGroupId: UUID?,
    val invoicingEmail: String?,
    val version: String,
    val updatedAt: Instant,
    val paymentTermDays: Int?,
    val creditLimit: BigDecimal?,
    val creditCurrency: String?,
)

/** What `invoicingInvoicePrice` answers. */
public data class PriceQueryResponse(
    val found: Boolean,
    val unitPrice: BigDecimal?,
    val priceListId: UUID?,
    val priceId: UUID?,
)

/** A line of an invoice, as the API shows it. */
public data class InvoiceLineResponse(
    val id: UUID,
    val position: Int,
    val productId: UUID?,
    val narration: String,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal?,
    val taxRateId: UUID,
    val taxRatePercent: BigDecimal,
    val lineTotal: BigDecimal,
    /** True when the price came from the module the invoice was made for, not from a price list (PRD O4). */
    val agreedPrice: Boolean,
    val discountPercent: BigDecimal,
    /** What the discount took off the quantity times the unit price; zero for a line with a typed total. */
    val discountAmount: BigDecimal,
)

/** A VAT row, as the API shows it. */
public data class VatRowResponse(
    val ratePercent: BigDecimal,
    val base: BigDecimal,
    val vat: BigDecimal,
    val total: BigDecimal,
    val baseAccounting: BigDecimal,
    val vatAccounting: BigDecimal,
    val totalAccounting: BigDecimal,
    /** The document discount of the rate: the base plus this is the sum of the line totals of the rate. */
    val discount: BigDecimal,
)

/** One instalment (PRD IP1). */
public data class InstalmentResponse(
    val dueDate: LocalDate,
    val amount: BigDecimal,
)

/** Where an invoice came from (PRD O5). */
public data class InvoiceSourceResponse(
    val module: String,
    val type: String,
    val id: String,
    val label: String?,
)

/**
 * An invoice, as the API shows it. The totals and the VAT rows are empty for a draft; the legacy identifier is never shown.
 * `creditedTotal` is what confirmed credit notes took off (zero or negative, PRD CN9), null for a draft.
 */
public data class InvoiceResponse(
    val id: UUID,
    val status: String,
    val documentNumber: String?,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val currency: String,
    val issueDate: LocalDate,
    val taxPointDate: LocalDate,
    val dueDate: LocalDate,
    val paymentTermDays: Int,
    val printLanguage: String?,
    @get:JsonProperty("isReverseCharge")
    @param:JsonProperty("isReverseCharge")
    val isReverseCharge: Boolean,
    val bankAccountId: UUID?,
    val note: String?,
    val conversionRate: BigDecimal,
    val totalLines: BigDecimal?,
    val grandTotal: BigDecimal?,
    val totalLinesAccounting: BigDecimal?,
    val grandTotalAccounting: BigDecimal?,
    val lines: List<InvoiceLineResponse>,
    val vatRows: List<VatRowResponse>,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val confirmedAt: Instant?,
    val paymentMethod: String,
    val paidAtConfirmation: Boolean,
    val paymentState: String?,
    val paidAmount: BigDecimal?,
    val paymentStateVersion: Long?,
    val paymentStateAsOf: Instant?,
    val creditedTotal: BigDecimal?,
    val creditedTotalAccounting: BigDecimal?,
    /** What is left to pay: the grand total with the credit notes less the paid amount; null when not known. */
    val outstanding: BigDecimal?,
    val source: InvoiceSourceResponse?,
    val discountPercent: BigDecimal,
    /** The sum of the line totals before the document discount; null for a draft. */
    val subtotal: BigDecimal?,
    val instalments: List<InstalmentResponse>,
    /** Of an invoice in instalments: what is due on the day `asOf` or earlier and not paid. */
    val amountDue: BigDecimal?,
    val nextDueDate: LocalDate?,
    /** What a confirmed invoice keeps of its own (PRD IS2); null for a draft. */
    val snapshot: SnapshotResponse?,
)

/** A line of a credit note: quantity and total are signed differences; `invoiceLineId` is set when it was credited by line. */
public data class CreditNoteLineResponse(
    val id: UUID,
    val position: Int,
    val invoiceLineId: UUID?,
    val productId: UUID?,
    val narration: String,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal?,
    val taxRateId: UUID,
    val taxRatePercent: BigDecimal,
    val lineTotal: BigDecimal,
    val discountPercent: BigDecimal,
)

/**
 * A credit note as the API shows it. Every amount and quantity is a signed difference: what reduces the invoice is negative
 * (PRD CN8). A draft shows the totals and VAT rows a confirmation now would store; the list shows neither them nor lines
 * for a draft.
 */
public data class CreditNoteResponse(
    val id: UUID,
    val status: String,
    val documentNumber: String?,
    val correctedInvoiceId: UUID,
    val correctedDocumentNumber: String?,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val currency: String,
    val issueDate: LocalDate,
    val taxPointDate: LocalDate,
    val printLanguage: String?,
    @get:JsonProperty("isReverseCharge")
    @param:JsonProperty("isReverseCharge")
    val isReverseCharge: Boolean,
    val paymentMethod: String,
    val reason: String?,
    val note: String?,
    val conversionRate: BigDecimal,
    val totalLines: BigDecimal?,
    val grandTotal: BigDecimal?,
    val totalLinesAccounting: BigDecimal?,
    val grandTotalAccounting: BigDecimal?,
    val lines: List<CreditNoteLineResponse>,
    val vatRows: List<VatRowResponse>,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val confirmedAt: Instant?,
    val discountPercent: BigDecimal,
    /** What a confirmed credit note keeps of its own (PRD IS2); null for a draft. */
    val snapshot: SnapshotResponse?,
)

/** What a preview answers: the totals and the VAT rows, saved nowhere. */
public data class InvoicePreviewResponse(
    val totalLines: BigDecimal,
    val grandTotal: BigDecimal,
    val totalLinesAccounting: BigDecimal,
    val grandTotalAccounting: BigDecimal,
    val vatRows: List<VatRowResponse>,
    val subtotal: BigDecimal,
)

/** A print link: the URL to open and when it stops being valid. */
public data class PrintLinkResponse(
    val url: String,
    val expiresAt: Instant,
)

/** A bank account of a seller, as the API shows it. */
public data class BankAccountResponse(
    val id: UUID,
    val name: String,
    val iban: String?,
    val swift: String?,
    val accountNumber: String?,
    @get:JsonProperty("isDefault")
    @param:JsonProperty("isDefault")
    val isDefault: Boolean,
)

/** A number series of a seller, as the API shows it. */
public data class SeriesResponse(
    val id: UUID,
    val documentType: String,
    val format: String,
    val firstCounter: Long,
    val status: String,
)

/** A seller, as the API shows it. */
public data class SellerResponse(
    val id: UUID,
    val companyId: UUID,
    val defaultCurrency: String,
    val accountingCurrency: String,
    val defaultPaymentTermDays: Int,
    val defaultPrintLanguage: String?,
    val status: String,
    val bankAccounts: List<BankAccountResponse>,
    val series: List<SeriesResponse>,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val defaultPaymentMethod: String,
)

/** A tax rate, as the API shows it. */
public data class TaxRateResponse(
    val id: UUID,
    val name: String,
    val ratePercent: BigDecimal,
    val validFrom: LocalDate?,
    val validTo: LocalDate?,
    @get:JsonProperty("isStandard")
    @param:JsonProperty("isStandard")
    val isStandard: Boolean,
    val status: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

internal fun show(u: MeasurementUnit) = NamedResponse(u.id, u.name, u.status, u.version, u.createdAt, u.updatedAt)

internal fun show(g: CustomerGroup) = NamedResponse(g.id, g.name, g.status, g.version, g.createdAt, g.updatedAt)

internal fun show(p: Product) = ProductResponse(p.id, p.name, p.sku, p.unitId, p.status, p.version, p.createdAt, p.updatedAt)

internal fun show(l: PriceList) =
    PriceListResponse(l.id, l.name, l.customerGroupId, l.validFrom, l.validTo, l.status, l.version, l.createdAt, l.updatedAt)

internal fun show(p: ProductPrice) =
    PriceResponse(p.id, p.priceListId, p.productId, p.currency, p.unitPrice, p.version, p.createdAt, p.updatedAt)

internal fun show(s: CustomerSetting) =
    CustomerSettingsResponse(
        s.customerCompanyId,
        s.customerGroupId,
        s.invoicingEmail,
        s.version,
        s.updatedAt,
        s.paymentTermDays,
        s.creditLimit,
        s.creditCurrency,
    )

internal fun show(r: InvoiceVatRow) =
    VatRowResponse(r.ratePercent, r.base, r.vat, r.total, r.baseAccounting, r.vatAccounting, r.totalAccounting, r.discount)

internal fun show(r: TaxRate) =
    TaxRateResponse(r.id, r.name, r.ratePercent, r.validFrom, r.validTo, r.isStandard, r.status, r.version, r.createdAt, r.updatedAt)

internal fun show(s: Seller) =
    SellerResponse(
        s.id,
        s.companyId,
        s.defaultCurrency,
        s.accountingCurrency,
        s.defaultPaymentTermDays,
        s.defaultPrintLanguage,
        s.status,
        s.bankAccounts.sortedWith(compareBy({ it.createdAt }, { it.id })).map {
            BankAccountResponse(it.id, it.name, it.iban, it.swift, it.accountNumber, it.isDefault)
        },
        s.series.sortedWith(compareBy({ it.createdAt }, { it.id })).map {
            SeriesResponse(it.id, it.documentType, it.format, it.firstCounter, it.status)
        },
        s.version,
        s.createdAt,
        s.updatedAt,
        s.defaultPaymentMethod,
    )

internal fun show(
    i: Invoice,
    asOf: LocalDate,
    withLines: Boolean = true,
) = InvoiceResponse(
    i.id,
    i.status,
    i.documentNumber,
    i.sellerId,
    i.customerCompanyId,
    i.currency,
    i.issueDate,
    i.taxPointDate,
    i.dueDate,
    i.paymentTermDays,
    i.printLanguage,
    i.isReverseCharge,
    i.bankAccountId,
    i.note,
    i.conversionRate,
    i.totalLines,
    i.grandTotal,
    i.totalLinesAccounting,
    i.grandTotalAccounting,
    if (withLines) {
        i.lines.sortedBy { it.position }.map {
            InvoiceLineResponse(
                it.id,
                it.position,
                it.productId,
                it.narration,
                it.quantity,
                it.unitPrice,
                it.taxRateId,
                it.taxRatePercent,
                it.lineTotal,
                it.agreedPrice,
                it.discountPercent,
                it.unitPrice?.let { unit -> InvoiceCalculator.lineTotal(it.quantity, unit) - it.lineTotal }
                    ?: Rounding.money(BigDecimal.ZERO),
            )
        }
    } else {
        emptyList()
    },
    if (withLines) i.vatRows.sortedBy { it.ratePercent }.map(::show) else emptyList(),
    i.version,
    i.createdAt,
    i.updatedAt,
    i.confirmedAt,
    i.paymentMethod,
    i.paidAtConfirmation,
    i.paymentState,
    i.paidAmount,
    i.paymentStateVersion,
    i.paymentStateAsOf,
    i.creditedTotal.takeUnless { i.isDraft },
    i.creditedTotalAccounting.takeUnless { i.isDraft },
    i.outstanding,
    i.sourceModule?.let { InvoiceSourceResponse(it, i.sourceType!!, i.sourceId!!, i.sourceLabel) },
    i.discountPercent,
    i.totalLines?.let { sum -> sum + i.vatRows.sumOf { it.discount } },
    i.instalments.sortedBy { it.dueDate }.map { InstalmentResponse(it.dueDate, it.amount) },
    i.amountDue(asOf),
    i.nextDueDate(asOf),
    snapshotResponse(i.snapshot, withLines),
)

internal fun show(t: InvoiceTotals) =
    InvoicePreviewResponse(
        t.totalLines,
        t.grandTotal,
        t.totalLinesAccounting,
        t.grandTotalAccounting,
        t.rows.map {
            VatRowResponse(
                it.ratePercent,
                it.base,
                it.vat,
                it.total,
                it.baseAccounting,
                it.vatAccounting,
                it.totalAccounting,
                it.discount,
            )
        },
        t.totalLines + t.rows.sumOf { it.discount },
    )

internal fun show(
    n: Invoice,
    draft: CreditCalculation?,
    withLines: Boolean = true,
): CreditNoteResponse {
    val lines = if (withLines) n.lines.sortedBy { it.position } else emptyList()
    val rows =
        when {
            !withLines -> emptyList()
            draft == null -> n.vatRows.sortedBy { it.ratePercent }.map(::show)
            else -> show(draft.totals).vatRows
        }
    return CreditNoteResponse(
        n.id,
        n.status,
        n.documentNumber,
        n.correctsInvoiceId!!,
        n.correctedDocumentNumber,
        n.sellerId,
        n.customerCompanyId,
        n.currency,
        n.issueDate,
        n.taxPointDate,
        n.printLanguage,
        n.isReverseCharge,
        n.paymentMethod,
        n.reason,
        n.note,
        n.conversionRate,
        draft?.totals?.totalLines ?: n.totalLines,
        draft?.totals?.grandTotal ?: n.grandTotal,
        draft?.totals?.totalLinesAccounting ?: n.totalLinesAccounting,
        draft?.totals?.grandTotalAccounting ?: n.grandTotalAccounting,
        lines.mapIndexed { index, line ->
            CreditNoteLineResponse(
                line.id,
                line.position,
                line.correctsLineId,
                line.productId,
                line.narration,
                line.quantity,
                line.unitPrice,
                line.taxRateId,
                line.taxRatePercent,
                draft?.lineTotals?.get(index) ?: line.lineTotal,
                line.discountPercent,
            )
        },
        rows,
        n.version,
        n.createdAt,
        n.updatedAt,
        n.confirmedAt,
        n.discountPercent,
        snapshotResponse(n.snapshot, withLines),
    )
}
