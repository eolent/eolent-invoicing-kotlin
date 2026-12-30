package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceInstalment
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import tools.jackson.databind.node.ObjectNode

/** What the audit log holds of an invoice, its lines and its instalments. */
internal object InvoiceAuditNodes {
    /** The properties of which the audit log says only that they changed: they may name a person. */
    val SENSITIVE = listOf("snapshot", "reason", "sourceLabel")

    fun invoice(i: Invoice): ObjectNode =
        InvoicingAudit.node(
            "id" to i.id,
            "documentType" to i.documentType,
            "correctsInvoiceId" to i.correctsInvoiceId,
            "reason" to i.reason,
            "creditedTotal" to i.creditedTotal.toPlainString(),
            "creditedTotalAccounting" to i.creditedTotalAccounting.toPlainString(),
            "sellerId" to i.sellerId,
            "customerCompanyId" to i.customerCompanyId,
            "currency" to i.currency,
            "issueDate" to i.issueDate,
            "taxPointDate" to i.taxPointDate,
            "dueDate" to i.dueDate,
            "paymentTermDays" to i.paymentTermDays,
            "printLanguage" to i.printLanguage,
            "isReverseCharge" to i.isReverseCharge,
            "bankAccountId" to i.bankAccountId,
            "paymentMethod" to i.paymentMethod,
            "paidAtConfirmation" to i.paidAtConfirmation,
            "note" to i.note,
            "discountPercent" to i.discountPercent.toPlainString(),
            "sourceModule" to i.sourceModule,
            "sourceType" to i.sourceType,
            "sourceId" to i.sourceId,
            "sourceLabel" to i.sourceLabel,
            "sourceKey" to i.sourceKey,
            "conversionRate" to i.conversionRate.toPlainString(),
            "accountingCurrency" to i.accountingCurrency,
            "status" to i.status,
            "documentNumber" to i.documentNumber,
            "confirmedAt" to i.confirmedAt,
            "totalLines" to i.totalLines?.toPlainString(),
            "grandTotal" to i.grandTotal?.toPlainString(),
            "totalLinesAccounting" to i.totalLinesAccounting?.toPlainString(),
            "grandTotalAccounting" to i.grandTotalAccounting?.toPlainString(),
            "snapshot" to i.snapshot,
            "snapshotSource" to i.snapshotSource,
            "createdAt" to i.createdAt,
        )

    fun line(l: InvoiceLine): ObjectNode =
        InvoicingAudit.node(
            "id" to l.id,
            "invoiceId" to l.invoiceId,
            "position" to l.position,
            "correctsLineId" to l.correctsLineId,
            "productId" to l.productId,
            "narration" to l.narration,
            "quantity" to l.quantity.toPlainString(),
            "unitPrice" to l.unitPrice?.toPlainString(),
            "discountPercent" to l.discountPercent.toPlainString(),
            "agreedPrice" to l.agreedPrice,
            "taxRateId" to l.taxRateId,
            "taxRatePercent" to l.taxRatePercent.toPlainString(),
            "lineTotal" to l.lineTotal.toPlainString(),
            "createdAt" to l.createdAt,
        )

    fun instalment(i: InvoiceInstalment): ObjectNode =
        InvoicingAudit.node(
            "id" to i.id,
            "invoiceId" to i.invoiceId,
            "dueDate" to i.dueDate,
            "amount" to i.amount.toPlainString(),
        )
}
