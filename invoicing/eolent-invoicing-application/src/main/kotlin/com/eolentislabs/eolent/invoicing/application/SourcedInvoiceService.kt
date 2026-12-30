package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.InvoiceSource
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoice
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoiceLine
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoiceRequest
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoices
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.outbox.Outbox
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset

/** What the host grants: another module may create draft invoices (PRD O1). */
public data class SourcedInvoiceGrant(
    val allowed: Boolean,
)

/** The draft invoice of a record of another module (PRD O1 to O6). It writes in the caller's unit of work and never commits. */
public class SourcedInvoiceService(
    private val invoices: InvoiceService,
    private val store: InvoiceStore,
    private val clock: Clock,
    private val grant: SourcedInvoiceGrant,
) : SourcedInvoices {
    override fun createDraft(
        request: SourcedInvoiceRequest,
        outbox: Outbox,
    ): SourcedInvoice {
        check(grant.allowed) {
            "The host has not granted the creation of invoices for other modules: set eolent.invoicing.accepts-sourced-invoices=true."
        }
        val source = checked(request.source)
        val key = key(source.module, source.type, source.id)
        store.findBySource(key)?.let { return show(it) }
        if (request.lines.isEmpty()) Refusals.refuse("Invoicing.Invoice.NoLines", "lines")

        val invoice = invoices.drafts.build(header(request))
        invoice.sourceModule = source.module
        invoice.sourceType = source.type
        invoice.sourceId = source.id
        invoice.sourceLabel = source.label?.takeIf { it.isNotBlank() }
        invoice.sourceKey = key
        // Every line is checked before anything is given to the caller's unit of work, so that a refusal leaves nothing in it.
        request.lines.forEachIndexed { index, given -> invoice.lines.add(line(invoice, given, index)) }
        store.add(invoice)
        invoices.created(outbox, invoice)
        return show(invoice)
    }

    override fun findBySource(
        module: String,
        type: String,
        id: String,
    ): SourcedInvoice? {
        require(module.isNotBlank() && type.isNotBlank() && id.isNotBlank()) { "A source has a module, a type and an id." }
        return store.findBySource(key(module, type, id))?.let(::show)
    }

    private fun header(request: SourcedInvoiceRequest) =
        CreateInvoice(
            sellerId = request.sellerId,
            customerCompanyId = request.customerCompanyId,
            issueDate = request.issueDate ?: LocalDate.now(clock.withZone(ZoneOffset.UTC)),
            currency = request.currency,
            taxPointDate = request.taxPointDate,
            dueDate = request.dueDate,
            paymentTermDays = request.paymentTermDays,
            isReverseCharge = request.isReverseCharge,
            bankAccountId = request.bankAccountId,
            note = request.note,
            conversionRate = request.conversionRate,
            paymentMethod = request.paymentMethod,
        )

    private fun line(
        invoice: Invoice,
        given: SourcedInvoiceLine,
        index: Int,
    ): InvoiceLine =
        runCatching {
            val request =
                CreateLine(
                    given.taxRateId,
                    given.narration,
                    given.quantity,
                    given.unitPrice,
                    given.lineTotal,
                    given.productId,
                    given.discountPercent,
                )
            invoices.drafts.line(invoice, request, given.agreedPrice).also { requireAsGiven(invoice, given, it) }
        }.getOrElse { failure ->
            // The refusal of a line says which line of the request it is.
            throw if (failure is ValidationException) ValidationException(failure.items.map { at("/lines/$index", it) }) else failure
        }

    // Nothing the caller gave is silently replaced (PRD O4): the price of the price list, or the total it gives, or a refusal.
    private fun requireAsGiven(
        invoice: Invoice,
        given: SourcedInvoiceLine,
        line: InvoiceLine,
    ) {
        val priceAsGiven = given.unitPrice == null || same(given.unitPrice!!, line.unitPrice)
        if (priceAsGiven && (given.lineTotal == null || same(given.lineTotal!!, line.lineTotal))) return
        val listed = !given.agreedPrice && invoices.drafts.price(invoice, given.productId, false) != null
        if (!listed) Refusals.invalid("lineTotal")
        Refusals.refuse("Invoicing.Line.PriceDiffers", if (given.unitPrice == null) "lineTotal" else "unitPrice")
    }

    private fun same(
        a: BigDecimal,
        b: BigDecimal?,
    ): Boolean = b != null && a.compareTo(b) == 0

    private fun at(
        prefix: String,
        item: ValidationItem,
    ): ValidationItem {
        val pointer = (item.location as? ProblemLocation.Pointer)?.pointer.orEmpty()
        return ValidationItem(item.code, ProblemLocation.Pointer(prefix + pointer), item.detail)
    }

    private fun checked(source: InvoiceSource): InvoiceSource {
        val parts = listOf("source/module" to source.module, "source/type" to source.type, "source/id" to source.id)
        for ((field, value) in parts) {
            if (value.isBlank() || value.length > MAX_PART) Refusals.invalid(field)
        }
        if ((source.label?.length ?: 0) > MAX_LABEL) Refusals.invalid("source/label")
        return source
    }

    private fun show(invoice: Invoice) = SourcedInvoice(invoice.id, invoice.status, invoice.documentNumber)

    // The lengths of the parts are part of the hashed text, so that no two sources give the same one. The same as .NET's.
    private fun key(
        module: String,
        type: String,
        id: String,
    ): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest("${module.length}:$module${type.length}:$type$id".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val MAX_PART = 100
        const val MAX_LABEL = 255
    }
}
