package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.InvoiceInfo
import com.eolentislabs.eolent.invoicing.contracts.InvoiceInstalmentInfo
import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoiceSource
import com.eolentislabs.eolent.invoicing.contracts.InvoiceVatInfo
import com.eolentislabs.eolent.invoicing.contracts.LegacyParty
import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceCalculator
import com.eolentislabs.eolent.invoicing.domain.InvoiceInstalment
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceTotals
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.ResolvedPrice
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.SellerBankAccount
import com.eolentislabs.eolent.invoicing.domain.SnapshotSources
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.parties.contracts.AddressInfo
import com.eolentislabs.eolent.parties.contracts.CompanyInfo
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The data of `invoicing.invoice.confirmed` (PRD K2); the names are the ones of the hub's data schema. */
public data class InvoiceConfirmedData(
    val invoiceId: UUID,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val documentNumber: String,
    val grandTotal: BigDecimal,
    val currency: String,
    val confirmedAt: String,
    val accountingCurrency: String,
    val conversionRate: BigDecimal,
    val accountingGrandTotal: BigDecimal,
    val paymentMethod: String,
    val paidAtConfirmation: Boolean,
)

/** The data of the draft events: identifiers only. */
public data class InvoiceEventData(
    val invoiceId: UUID,
    val sellerId: UUID,
)

/** One instalment as a client gives it (PRD IP1). */
public data class InstalmentRequest(
    val dueDate: LocalDate?,
    val amount: BigDecimal?,
)

/** A customer's credit position (PRD CL3); without a limit everything but the customer is null. */
public data class CreditPosition(
    val customerCompanyId: UUID,
    val creditLimit: BigDecimal?,
    /** The currency of the limit and of the amounts. */
    val currency: String?,
    /** What is outstanding on unpaid and partly paid invoices of all sellers. */
    val openAmount: BigDecimal?,
    /** The confirmed invoices with no payment state, grand total plus credited total. */
    val unknownAmount: BigDecimal?,
    /** Whether there are confirmed invoices in other currencies, which are not counted. */
    val otherCurrencies: Boolean,
    /** Whether the open amount, plus the draft asked about, is above the limit. */
    val exceeded: Boolean,
)

/** The use cases of invoices and their lines (PRD I1 to I10, K1, X1, X2), and the invoice lookup other modules use. */
@Suppress("TooManyFunctions")
public class InvoiceService(
    private val store: InvoiceStore,
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val companies: CompanyLookup,
    private val sequences: SequenceAdmin,
    private val catalog: CatalogService,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val copies: DocumentCopies,
    audit: AuditTrail? = null,
) : InvoiceLookup {
    private val audit = InvoicingAudit(audit)

    internal val drafts = InvoiceDrafts(sellers, rates, companies, catalog, ids, clock)

    private fun <T> tx(work: (Outbox) -> T): T = InvoicingTransactions.run(unit, work)

    private val today: LocalDate get() = LocalDate.now(clock)

    public fun create(request: CreateInvoice): Invoice =
        tx { outbox ->
            val invoice = drafts.build(request)
            store.add(invoice)
            created(outbox, invoice)
            invoice
        }

    // The event and the audit entries of a new draft.
    internal fun created(
        outbox: Outbox,
        invoice: Invoice,
    ) {
        publish(outbox, CREATED, invoice)
        audit.change(outbox, "Invoice", AuditKind.CREATE, invoice.id, null, InvoiceAuditNodes.invoice(invoice), SENSITIVE)
        invoice.lines.forEach {
            audit.change(outbox, "InvoiceLine", AuditKind.CREATE, it.id, null, InvoiceAuditNodes.line(it))
        }
        invoice.instalments.forEach {
            audit.change(outbox, "InvoiceInstalment", AuditKind.CREATE, it.id, null, InvoiceAuditNodes.instalment(it))
        }
    }

    public fun getRequired(id: UUID): Invoice = store.find(id) ?: notFound()

    /** Changes a draft by a JSON Merge Patch; [precondition] runs on the loaded invoice before the body is looked at (`If-Match`). */
    @Suppress("CyclomaticComplexMethod") // One branch per patchable field of an invoice, as in the PRD.
    public fun update(
        id: UUID,
        body: JsonNode?,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            val patch = Patch.read(body, PATCH_NAMES, PATCH_BOOLEANS, PATCH_NUMBERS)
            patch.throwIfInvalid()
            val seller = sellers.find(invoice.sellerId) ?: notFound()
            val customer =
                if (patch.has(
                        "customerCompanyId",
                    )
                ) {
                    patch.id("customerCompanyId") ?: Refusals.required("customerCompanyId")
                } else {
                    invoice.customerCompanyId
                }
            if (customer != invoice.customerCompanyId) drafts.requireCustomer(customer)
            val currency = patch.apply("currency", invoice.currency)!!
            if (!InvoicingRules.isCurrency(currency)) Refusals.invalid("currency")
            val issue = date(patch, "issueDate", invoice.issueDate)
            val taxPoint = date(patch, "taxPointDate", invoice.taxPointDate)
            val due = date(patch, "dueDate", invoice.dueDate)
            if (invoice.instalments.isNotEmpty()) {
                // The due date of an invoice in instalments is that of the last of them (PRD IP1).
                if (due != invoice.dueDate) Refusals.refuse("Invoicing.Invoice.DueDateFromInstalments", "dueDate")
                if (invoice.instalments.any { it.dueDate.isBefore(issue) }) {
                    Refusals.refuse("Invoicing.Invoice.InstalmentBeforeIssueDate", "issueDate")
                }
            }
            val term = if (patch.has("paymentTermDays")) patch.wholeNumber("paymentTermDays") else invoice.paymentTermDays
            if (term == null || term !in 0..MAX_TERM_DAYS) Refusals.invalid("paymentTermDays")
            val language = patch.apply("printLanguage", invoice.printLanguage)
            if (language != null && language.length > MAX_LANGUAGE) Refusals.invalid("printLanguage")
            val note = patch.apply("note", invoice.note)
            if (note != null && note.length > MAX_NOTE) Refusals.invalid("note")
            val method = patch.apply("paymentMethod", invoice.paymentMethod)
            if (!PaymentMethods.isValid(method)) Refusals.invalid("paymentMethod")
            val paidAtConfirmation = patch.flag("paidAtConfirmation", invoice.paidAtConfirmation)
            drafts.requirePayableAtConfirmation(method!!, paidAtConfirmation)
            val bank =
                if (patch.has("bankAccountId")) drafts.checkBankAccount(seller, patch.id("bankAccountId")) else invoice.bankAccountId
            val discount =
                if (patch.has("discountPercent")) patch.number("discountPercent") ?: BigDecimal.ZERO else invoice.discountPercent
            if (!InvoicingRules.isDiscount(discount)) Refusals.invalid("discountPercent")
            val setsRate = patch.has("conversionRate") || currency != invoice.currency
            val rate =
                if (setsRate) {
                    drafts.rate(currency, seller, if (patch.has("conversionRate")) patch.number("conversionRate") else null)
                } else {
                    invoice.conversionRate
                }
            if (patch.has("taxPointDate") || patch.has("issueDate")) drafts.checkRatesValidOn(invoice, taxPoint)
            val headerChanged = customer != invoice.customerCompanyId || currency != invoice.currency || taxPoint != invoice.taxPointDate
            val prices = if (headerChanged) drafts.pricesUnder(invoice, customer, taxPoint, currency) else emptyList()
            val before = InvoiceAuditNodes.invoice(invoice)
            for ((line, unitPrice) in prices) {
                val lineBefore = InvoiceAuditNodes.line(line)
                drafts.reprice(line, unitPrice)
                audit.change(outbox, "InvoiceLine", AuditKind.UPDATE, line.id, lineBefore, InvoiceAuditNodes.line(line))
            }
            invoice.customerCompanyId = customer
            invoice.currency = currency
            invoice.issueDate = issue
            invoice.taxPointDate = taxPoint
            invoice.dueDate = due
            invoice.paymentTermDays = term
            invoice.printLanguage = language?.takeIf { it.isNotBlank() }
            invoice.isReverseCharge = patch.flag("isReverseCharge", invoice.isReverseCharge)
            invoice.bankAccountId = bank
            invoice.paymentMethod = method
            invoice.paidAtConfirmation = paidAtConfirmation
            invoice.note = note?.trim()?.takeIf { it.isNotEmpty() }
            invoice.discountPercent = discount
            invoice.conversionRate = rate
            if (setsRate) invoice.accountingCurrency = seller.accountingCurrency
            touch(outbox, invoice, before)
            invoice
        }

    /**
     * Sets the instalments of a draft as a whole (PRD IP1); an empty list removes them. While it has them its due date is
     * the date of the last of them. Their sum is checked at confirmation (IP2), not here.
     */
    public fun setInstalments(
        id: UUID,
        instalments: List<InstalmentRequest?>,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            val wanted = checkInstalments(invoice.issueDate, instalments)
            val before = InvoiceAuditNodes.invoice(invoice)
            // A row of a day that stays is kept and takes the new amount.
            val kept = invoice.instalments.associateBy { it.dueDate }
            for (gone in invoice.instalments.filter { it.dueDate !in wanted }) {
                invoice.instalments.remove(gone)
                audit.change(
                    outbox,
                    "InvoiceInstalment",
                    AuditKind.DELETE,
                    gone.id,
                    InvoiceAuditNodes.instalment(gone),
                    null,
                )
            }
            for ((day, amount) in wanted) {
                val row = kept[day]
                if (row == null) {
                    val added = InvoiceInstalment(ids.next(), invoice.id)
                    added.dueDate = day
                    added.amount = amount
                    invoice.instalments.add(added)
                    audit.change(
                        outbox,
                        "InvoiceInstalment",
                        AuditKind.CREATE,
                        added.id,
                        null,
                        InvoiceAuditNodes.instalment(added),
                    )
                } else if (row.amount.compareTo(amount) != 0) {
                    val old = InvoiceAuditNodes.instalment(row)
                    row.amount = amount
                    audit.change(
                        outbox,
                        "InvoiceInstalment",
                        AuditKind.UPDATE,
                        row.id,
                        old,
                        InvoiceAuditNodes.instalment(row),
                    )
                }
            }
            invoice.dueDate =
                if (wanted.isEmpty()) invoice.issueDate.plusDays(invoice.paymentTermDays.toLong()) else wanted.keys.last()
            touch(outbox, invoice, before)
            invoice
        }

    // Two to sixty, or none; positive amounts; rising days, none before the issue date. In the order given.
    private fun checkInstalments(
        issue: LocalDate,
        instalments: List<InstalmentRequest?>,
    ): Map<LocalDate, BigDecimal> {
        val result = LinkedHashMap<LocalDate, BigDecimal>()
        if (instalments.isEmpty()) return result
        if (instalments.size !in MIN_INSTALMENTS..MAX_INSTALMENTS) Refusals.invalid("instalments")
        var previous: LocalDate? = null
        instalments.forEachIndexed { index, instalment ->
            val field = "instalments/$index"
            val day = instalment?.dueDate ?: Refusals.required("$field/dueDate")
            val amount = instalment.amount ?: Refusals.required("$field/amount")
            if (amount.signum() <= 0 || amount > AmountLimits.AMOUNT || !InvoicingRules.decimals(amount, 2)) {
                Refusals.invalid("$field/amount")
            }
            if (day.isBefore(issue) || previous?.let { !day.isAfter(it) } == true) Refusals.invalid("$field/dueDate")
            previous = day
            result[day] = amount
        }
        return result
    }

    /** Deletes a draft with its lines (a draft has no number). */
    public fun deleteDraft(
        id: UUID,
        precondition: (Invoice) -> Unit,
    ) {
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            store.remove(invoice)
            publish(outbox, DELETED, invoice)
            audit.change(outbox, "Invoice", AuditKind.DELETE, invoice.id, InvoiceAuditNodes.invoice(invoice), null, SENSITIVE)
        }
    }

    public fun addLine(
        id: UUID,
        request: CreateLine,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            val line = drafts.line(invoice, request)
            val before = InvoiceAuditNodes.invoice(invoice)
            invoice.lines.add(line)
            audit.change(outbox, "InvoiceLine", AuditKind.CREATE, line.id, null, InvoiceAuditNodes.line(line))
            touch(outbox, invoice, before)
            invoice
        }

    @Suppress("CyclomaticComplexMethod") // One branch per patchable field of a line, as in the PRD.
    public fun updateLine(
        id: UUID,
        lineId: UUID,
        body: JsonNode?,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            val line = invoice.lines.singleOrNull { it.id == lineId } ?: notFound()
            val patch = Patch.read(body, LINE_PATCH_NAMES, numbers = LINE_PATCH_NUMBERS)
            patch.throwIfInvalid()
            val narration = patch.apply("narration", line.narration)
            val quantity = if (patch.has("quantity")) patch.number("quantity") else line.quantity
            val unitPrice = if (patch.has("unitPrice")) patch.number("unitPrice") else line.unitPrice
            val typedTotal = if (patch.has("lineTotal")) patch.number("lineTotal") else null
            val rateId = if (patch.has("taxRateId")) patch.id("taxRateId") ?: Refusals.required("taxRateId") else line.taxRateId
            val product = if (patch.has("productId")) patch.id("productId") else line.productId
            if (narration.isNullOrBlank() || narration.length > MAX_NARRATION) Refusals.invalid("narration")
            if (quantity == null || quantity.signum() == 0 || !isQuantity(quantity)) Refusals.invalid("quantity")
            if (unitPrice != null && !isAmount(unitPrice)) Refusals.invalid("unitPrice")
            if (typedTotal != null && !isAmount(typedTotal)) Refusals.invalid("lineTotal")
            var discount =
                if (patch.has("discountPercent")) patch.number("discountPercent") ?: BigDecimal.ZERO else line.discountPercent
            if (!InvoicingRules.isDiscount(discount)) Refusals.invalid("discountPercent")
            // A typed total replaces the price when the patch gives no price or clears it. Such a line has no discount: a
            // typed total takes an earlier one away, and a discount asked for with it is refused (PRD DC1).
            val replacedByTotal = typedTotal != null && (!patch.has("unitPrice") || unitPrice == null)
            val totalOnly = if (typedTotal != null) replacedByTotal else unitPrice == null
            if (totalOnly) {
                if (patch.has("discountPercent")) drafts.requireDiscountable(null, discount)
                discount = BigDecimal.ZERO
            }
            // Clearing the price needs a total to take its place (checked before anything is changed).
            if (patch.has("unitPrice") && unitPrice == null && typedTotal == null && line.unitPrice != null) {
                Refusals.refuse("Invoicing.Line.TotalRequired", "lineTotal")
            }
            val rate = if (rateId == line.taxRateId && !patch.has("taxRateId")) null else drafts.requireRate(rateId, invoice.taxPointDate)
            val before = InvoiceAuditNodes.line(line)
            val invoiceBefore = InvoiceAuditNodes.invoice(invoice)
            val previousProduct = line.productId
            // A user who changes the price of a line with an agreed price gives up the agreement (PRD O4); another
            // quantity keeps it.
            val agreed =
                line.agreedPrice && !replacedByTotal && sameAmount(unitPrice, line.unitPrice) && product == previousProduct
            // Before anything is changed: the product of the quantity and the price may be too large though neither is.
            if (!replacedByTotal && unitPrice != null) drafts.lineAmount(quantity, unitPrice, discount)
            line.agreedPrice = agreed
            line.discountPercent = discount
            line.narration = narration.trim()
            line.quantity = quantity
            line.productId = product
            if (rate != null) {
                line.taxRateId = rate.id
                line.taxRatePercent = rate.ratePercent
            }
            if (replacedByTotal) {
                // The line has no unit price any more.
                line.unitPrice = null
                line.lineTotal = typedTotal
            } else {
                line.unitPrice = unitPrice
                if (unitPrice != null) line.lineTotal = drafts.lineAmount(line.quantity, unitPrice, discount)
            }
            // A price of a price list wins over what the client sent (PRD P4): the client cannot override it.
            if (!agreed) {
                drafts.price(invoice, line.productId, patch.has("productId") && product != previousProduct)?.let {
                    drafts.reprice(line, it.unitPrice)
                }
            }
            audit.change(outbox, "InvoiceLine", AuditKind.UPDATE, line.id, before, InvoiceAuditNodes.line(line))
            touch(outbox, invoice, invoiceBefore)
            invoice
        }

    public fun removeLine(
        id: UUID,
        lineId: UUID,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            val line = invoice.lines.singleOrNull { it.id == lineId } ?: notFound()
            val before = InvoiceAuditNodes.invoice(invoice)
            invoice.lines.remove(line)
            audit.change(outbox, "InvoiceLine", AuditKind.DELETE, line.id, InvoiceAuditNodes.line(line), null)
            touch(outbox, invoice, before)
            invoice
        }

    /** The totals of a draft or a confirmed invoice by the rules of I3, saving nothing (PRD I7). */
    public fun preview(invoice: Invoice): InvoiceTotals = invoice.calculate()

    /** Confirms a draft: totals, VAT rows, snapshot, the document number from the series, the event (PRD I3, I4, N2, K2). */
    public fun confirm(
        id: UUID,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val invoice = getRequired(id).also(precondition)
            requireDraft(invoice)
            if (invoice.lines.isEmpty()) Refusals.refuse("Invoicing.Invoice.NoLines", "lines")
            drafts.requirePayableAtConfirmation(invoice.paymentMethod, invoice.paidAtConfirmation)
            val seller = drafts.requireSeller(invoice.sellerId)
            val series = seller.activeInvoiceSeries!!
            val customer = drafts.requireCustomer(invoice.customerCompanyId)
            val sellerParty = companies.get(seller.companyId) ?: Refusals.refuse("Invoicing.Invoice.SellerNotFound", "sellerId")
            val bank = invoice.bankAccountId?.let { bankId -> seller.bankAccounts.singleOrNull { it.id == bankId } }
            drafts.requireRatesValid(invoice)
            drafts.requirePricesUnchanged(invoice)
            // The rate was set for another accounting currency: only an invoice in the seller's own needs no new one (PRD I1).
            val rateIsStale = invoice.accountingCurrency != seller.accountingCurrency
            if (rateIsStale && invoice.currency != seller.accountingCurrency) {
                Refusals.refuse("Invoicing.Invoice.ConversionRateRequired", "conversionRate")
            }
            val before = InvoiceAuditNodes.invoice(invoice)
            if (rateIsStale) {
                invoice.conversionRate = BigDecimal.ONE
                invoice.accountingCurrency = seller.accountingCurrency
            }
            val totals = invoice.calculate()
            // No invoice charges less than nothing (PRD I3b): no rate may sum below zero, so the grand total cannot either.
            // Something already invoiced is given back with a credit note. The sum of the lines of a rate counts as well as
            // its base: a discount of 100 percent would hide a negative one (DC3).
            if (totals.rows.any { it.base.signum() < 0 || it.base.add(it.discount).signum() < 0 }) {
                Refusals.refuse("Invoicing.Invoice.NegativeRate", "lines")
            }
            // Each total is stored on its own and can be too large though no line is.
            if (!AmountLimits.holds(totals)) Refusals.invalid("lines")
            requireInstalmentsFit(invoice, totals.grandTotal)
            invoice.vatRows.clear()
            for (row in totals.rows) {
                val vat = InvoiceVatRow(ids.next(), invoice.id)
                vat.ratePercent = row.ratePercent
                vat.discount = row.discount
                vat.base = row.base
                vat.vat = row.vat
                vat.total = row.total
                vat.baseAccounting = row.baseAccounting
                vat.vatAccounting = row.vatAccounting
                vat.totalAccounting = row.totalAccounting
                invoice.vatRows.add(vat)
            }
            invoice.totalLines = totals.totalLines
            invoice.grandTotal = totals.grandTotal
            invoice.totalLinesAccounting = totals.totalLinesAccounting
            invoice.grandTotalAccounting = totals.grandTotalAccounting
            keepCopy(invoice, InvoiceSnapshots.party(sellerParty), InvoiceSnapshots.party(customer), bank)
            invoice.snapshotSource = SnapshotSources.CONFIRMATION
            // The sequence of the series (one per year when the format has {yyyy}) is created when it is first needed, in this
            // unit of work; the data layer takes the number inside the save.
            val year = invoice.issueDate.year
            val key = NumberFormat.sequenceKey(seller.id, series.id, series.format, year)
            sequences.ensure(key, series.firstCounter)
            invoice.requestNumber(key, series.format, year)
            invoice.status = InvoiceStatuses.CONFIRMED
            invoice.confirmedAt = clock.instant()
            invoice.updatedAt = invoice.confirmedAt!!
            invoice.version = newVersion()
            store.save(invoice)
            // The event carries the document number (PRD K2), which exists only once the data layer has taken it inside the save: the
            // event is built then and saved in the same transaction as the invoice, so there is no moment in which the invoice is
            // confirmed and the event lost.
            outbox.publishAfterNumbering(CONFIRMED, invoice.id.toString()) {
                InvoiceConfirmedData(
                    invoice.id,
                    invoice.sellerId,
                    invoice.customerCompanyId,
                    invoice.documentNumber!!,
                    invoice.grandTotal!!,
                    invoice.currency,
                    invoice.confirmedAt!!.toString(),
                    invoice.accountingCurrency!!,
                    invoice.conversionRate,
                    invoice.grandTotalAccounting!!,
                    invoice.paymentMethod,
                    invoice.paidAtConfirmation,
                )
            }
            audit.change(outbox, "Invoice", AuditKind.UPDATE, invoice.id, before, InvoiceAuditNodes.invoice(invoice), SENSITIVE)
            invoice
        }

    // What the document is printed with from now on (PRD IS1).
    private fun keepCopy(
        invoice: Invoice,
        seller: ObjectNode,
        customer: ObjectNode,
        bank: SellerBankAccount?,
    ) {
        val parties = InvoiceSnapshots.write(seller, customer, bank?.let { InvoiceSnapshots.bank(it) })
        invoice.snapshot = copies.complete(parties, invoice)
    }

    // An invoice in instalments asks for all of its total, on the days of the schedule and not on delivery (PRD IP2).
    private fun requireInstalmentsFit(
        invoice: Invoice,
        grandTotal: BigDecimal,
    ) {
        if (invoice.instalments.isEmpty()) return
        if (invoice.paidAtConfirmation || invoice.paymentMethod == PaymentMethods.CASH_ON_DELIVERY) {
            Refusals.refuse("Invoicing.Invoice.InstalmentsNotAllowed", "instalments")
        }
        if (invoice.instalments.fold(BigDecimal.ZERO) { a, i -> a.add(i.amount) }.compareTo(grandTotal) != 0) {
            Refusals.refuse("Invoicing.Invoice.InstalmentsDoNotAddUp", "instalments")
        }
    }

    /** A new draft with the header (today's dates, no number) and the lines of [sourceId] (PRD I6). */
    public fun duplicate(sourceId: UUID): Invoice =
        tx { outbox ->
            val source = getRequired(sourceId)
            val seller = drafts.requireSeller(source.sellerId)
            drafts.requireCustomer(source.customerCompanyId)
            val now = clock.instant()
            val today = today
            val copy = Invoice(ids.next(), now)
            copy.sellerId = source.sellerId
            copy.customerCompanyId = source.customerCompanyId
            copy.currency = source.currency
            copy.issueDate = today
            copy.taxPointDate = InvoicingRules.lastDayOfPreviousMonth(today)
            copy.dueDate = today.plusDays(source.paymentTermDays.toLong())
            copy.paymentTermDays = source.paymentTermDays
            copy.printLanguage = source.printLanguage
            copy.isReverseCharge = source.isReverseCharge
            copy.bankAccountId = source.bankAccountId?.takeIf { bank -> seller.bankAccounts.any { it.id == bank } }
            copy.note = source.note
            copy.discountPercent = source.discountPercent
            copy.paymentMethod = source.paymentMethod
            copy.paidAtConfirmation = source.paidAtConfirmation
            if (copy.currency == seller.accountingCurrency) {
                copy.conversionRate = BigDecimal.ONE
                copy.accountingCurrency = seller.accountingCurrency
            } else {
                // The rate is kept for display; for another tax point date it has to be set again before confirming (PRD I6).
                copy.conversionRate = source.conversionRate
                copy.accountingCurrency = source.accountingCurrency?.takeIf { copy.taxPointDate == source.taxPointDate }
            }
            copy.version = newVersion()
            for (line in source.lines.sortedBy { it.position }) {
                val added = InvoiceLine(ids.next(), copy.id, now)
                added.position = line.position
                added.productId = line.productId
                added.narration = line.narration
                added.quantity = line.quantity
                added.unitPrice = line.unitPrice
                added.discountPercent = line.discountPercent
                added.taxRateId = line.taxRateId
                added.taxRatePercent = line.taxRatePercent
                added.lineTotal = line.lineTotal
                copy.lines.add(added)
            }
            // The copy is a new invoice: the prices that apply to it now (PRD P4). The currency is the same, so none is refused.
            for ((line, unitPrice) in drafts.pricesUnder(copy, copy.customerCompanyId, copy.taxPointDate, copy.currency)) {
                drafts.reprice(line, unitPrice)
            }
            // The amounts as they are, the days moved as far as the issue date moved (PRD IP2).
            val moved = ChronoUnit.DAYS.between(source.issueDate, copy.issueDate)
            for (instalment in source.instalments.sortedBy { it.dueDate }) {
                val added = InvoiceInstalment(ids.next(), copy.id)
                added.dueDate = instalment.dueDate.plusDays(moved)
                added.amount = instalment.amount
                copy.instalments.add(added)
                copy.dueDate = added.dueDate
            }
            store.add(copy)
            created(outbox, copy)
            copy
        }

    /**
     * A customer's credit position (PRD CL3): a warning, never a refusal (CL2). [draftId] names a draft of the customer
     * whose total is added when it is in the currency of the limit. An unknown company, and an invoice that is not the
     * customer's, are not found.
     */
    public fun creditPosition(
        customerCompanyId: UUID,
        draftId: UUID?,
    ): CreditPosition {
        companies.get(customerCompanyId) ?: notFound()
        val draft = draftId?.let { id -> getRequired(id).also { if (it.customerCompanyId != customerCompanyId) notFound() } }
        val settings = catalog.getSettings(customerCompanyId)
        val limit = settings?.creditLimit
        val currency = settings?.creditCurrency
        if (limit == null || currency == null) {
            return CreditPosition(customerCompanyId, null, null, null, null, false, false)
        }
        val figures = store.creditFigures(customerCompanyId, currency)
        val adds =
            draft?.takeIf { it.isDraft && it.currency == currency }?.calculate()?.grandTotal ?: BigDecimal.ZERO
        return CreditPosition(
            customerCompanyId,
            limit,
            currency,
            figures.open,
            figures.unknown,
            figures.otherCurrencies,
            figures.open.add(adds) > limit,
        )
    }

    public fun list(
        limit: Int,
        after: ListPosition?,
        filter: InvoiceFilter,
    ): Page<Invoice> = store.list(limit, after, filter)

    public fun count(filter: InvoiceFilter): Long = store.count(filter)

    /** The price a line of [productId] would get on [invoice], and from which price list (PRD P5), or null. */
    public fun priceOf(
        invoice: Invoice,
        productId: UUID,
    ): ResolvedPrice? = drafts.priceOf(invoice, productId)

    // --- the lookup other modules use (PRD K1) -------------------------------------------------------------------------

    override fun get(id: UUID): InvoiceInfo? = infos(store.findConfirmed(listOf(id), DocumentTypes.INVOICE)).firstOrNull()

    override fun getMany(ids: Collection<UUID>): List<InvoiceInfo> {
        require(ids.size <= InvoiceLookup.MAX_ITEMS) { "At most ${InvoiceLookup.MAX_ITEMS} ids." }
        return infos(store.findConfirmed(ids, DocumentTypes.INVOICE))
    }

    override fun search(
        documentNumber: String,
        limit: Int,
    ): List<InvoiceInfo> {
        require(limit in 1..InvoiceLookup.MAX_ITEMS) { "The limit is 1 to ${InvoiceLookup.MAX_ITEMS}." }
        return infos(store.searchConfirmed(documentNumber, limit, DocumentTypes.INVOICE))
    }

    override fun listByTaxPoint(
        firstDay: LocalDate,
        lastDay: LocalDate,
        limit: Int,
        after: UUID?,
    ): List<InvoiceInfo> {
        require(limit in 1..InvoiceLookup.MAX_ITEMS) { "The limit is 1 to ${InvoiceLookup.MAX_ITEMS}." }
        require(!lastDay.isBefore(firstDay)) { "The range ends before it starts." }
        return infos(store.listConfirmedByTaxPoint(firstDay, lastDay, limit, after, DocumentTypes.INVOICE))
    }

    private fun infos(invoices: List<Invoice>): List<InvoiceInfo> {
        val accounting = invoices.map { it.sellerId }.distinct().associateWith { sellers.find(it)?.accountingCurrency.orEmpty() }
        return invoices.map { i ->
            InvoiceInfo(
                i.id,
                i.documentNumber!!,
                i.sellerId,
                i.customerCompanyId,
                i.currency,
                i.accountingCurrency ?: accounting.getValue(i.sellerId),
                i.issueDate,
                i.taxPointDate,
                i.dueDate,
                i.isReverseCharge,
                i.conversionRate,
                i.totalLines ?: BigDecimal.ZERO,
                i.grandTotal ?: BigDecimal.ZERO,
                i.totalLinesAccounting ?: BigDecimal.ZERO,
                i.grandTotalAccounting ?: BigDecimal.ZERO,
                i.vatRows.sortedBy { it.ratePercent }.map {
                    InvoiceVatInfo(it.ratePercent, it.base, it.vat, it.total, it.baseAccounting, it.vatAccounting, it.totalAccounting)
                },
                i.snapshot.orEmpty(),
                i.paymentMethod,
                i.paidAtConfirmation,
                i.creditedTotal,
                i.creditedTotalAccounting,
                i.sourceModule?.let { InvoiceSource(it, i.sourceType!!, i.sourceId!!, i.sourceLabel) },
                i.instalments.sortedBy { it.dueDate }.map { InvoiceInstalmentInfo(it.dueDate, it.amount) },
            )
        }
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    private fun date(
        patch: Patch,
        name: String,
        current: LocalDate,
    ): LocalDate = if (patch.has(name)) patch.date(name) ?: Refusals.required(name) else current

    private fun sameAmount(
        a: BigDecimal?,
        b: BigDecimal?,
    ): Boolean = if (a == null || b == null) a == null && b == null else a.compareTo(b) == 0

    private fun requireDraft(invoice: Invoice) {
        if (!invoice.isDraft) conflict("Invoicing.Invoice.NotDraft")
    }

    private fun touch(
        outbox: Outbox,
        invoice: Invoice,
        before: ObjectNode,
    ) {
        invoice.updatedAt = clock.instant()
        invoice.version = newVersion()
        store.save(invoice)
        publish(outbox, UPDATED, invoice)
        audit.change(outbox, "Invoice", AuditKind.UPDATE, invoice.id, before, InvoiceAuditNodes.invoice(invoice), SENSITIVE)
    }

    private fun publish(
        outbox: Outbox,
        type: String,
        invoice: Invoice,
    ) {
        outbox.publish(type, InvoiceEventData(invoice.id, invoice.sellerId), invoice.id.toString())
    }

    public companion object {
        public const val CREATED: String = "invoicing.invoice.created"
        public const val UPDATED: String = "invoicing.invoice.updated"
        public const val CONFIRMED: String = "invoicing.invoice.confirmed"
        public const val DELETED: String = "invoicing.invoice.deleted"

        private const val MAX_TERM_DAYS = 3650
        private const val MAX_LANGUAGE = 10
        private const val MAX_NOTE = 2000
        private const val MAX_NARRATION = 1000
        private const val MIN_INSTALMENTS = 2
        private const val MAX_INSTALMENTS = 60
        private val SENSITIVE = InvoiceAuditNodes.SENSITIVE

        /** The properties a PATCH of an invoice may name, which of them are booleans and which are numbers. */
        public val PATCH_NAMES: List<String> =
            listOf(
                "customerCompanyId",
                "currency",
                "issueDate",
                "taxPointDate",
                "dueDate",
                "paymentTermDays",
                "printLanguage",
                "isReverseCharge",
                "bankAccountId",
                "note",
                "conversionRate",
                "paymentMethod",
                "paidAtConfirmation",
                "discountPercent",
            )
        public val PATCH_BOOLEANS: List<String> = listOf("isReverseCharge", "paidAtConfirmation")
        public val PATCH_NUMBERS: List<String> = listOf("paymentTermDays", "conversionRate", "discountPercent")
        public val LINE_PATCH_NAMES: List<String> =
            listOf("narration", "quantity", "unitPrice", "lineTotal", "taxRateId", "productId", "discountPercent")
        public val LINE_PATCH_NUMBERS: List<String> = listOf("quantity", "unitPrice", "lineTotal", "discountPercent")
    }
}

/** The snapshot of the parties of a confirmed invoice (PRD I4), written as JSON with the property names the .NET module writes. */
internal object InvoiceSnapshots {
    private val factory = JsonNodeFactory.instance

    /**
     * The parties of a corrected invoice as its credit note keeps them: without the bank account, and without what the
     * invoice keeps of itself.
     */
    fun withoutBank(snapshot: String): String {
        val invoiced = JsonMapper.builder().build().readTree(snapshot)
        return factory
            .objectNode()
            .also {
                it.set("seller", invoiced.get("seller"))
                it.set("customer", invoiced.get("customer"))
                it.putNull("bank")
            }.toString()
    }

    /**
     * The parties of a loaded credit note: those of the invoice it corrects, without the bank account, each replaced by
     * what the old system printed where it says so.
     */
    fun printed(
        snapshot: String,
        seller: LegacyParty?,
        customer: LegacyParty?,
        sellerTaxNumber: String?,
        customerTaxNumber: String?,
    ): String {
        val parties = JsonMapper.builder().build().readTree(withoutBank(snapshot)) as ObjectNode
        val replacements = listOf(Triple("seller", seller, sellerTaxNumber), Triple("customer", customer, customerTaxNumber))
        for ((name, party, taxNumber) in replacements) {
            if (party != null) {
                parties.set(name, printedParty(parties.get(name).get("companyId").asString(), party))
            } else {
                numbered(parties.get(name) as ObjectNode, taxNumber)
            }
        }
        return parties.toString()
    }

    /**
     * The party of a loaded invoice: as the old system printed it, or as [company] is today with the tax number the old
     * system held; an erased company gets nothing of the old data back.
     */
    fun party(
        company: CompanyInfo,
        printed: LegacyParty?,
        taxNumber: String?,
    ): ObjectNode =
        if (printed != null) {
            printedParty(company.id.toString(), printed)
        } else {
            party(company).also { if (!company.isErased) numbered(it, taxNumber) }
        }

    private fun numbered(
        party: ObjectNode,
        taxNumber: String?,
    ) {
        if (!taxNumber.isNullOrBlank()) party.put("taxNumber", taxNumber.trim())
    }

    // What the old system printed, and nothing of today.
    private fun printedParty(
        companyId: String,
        party: LegacyParty,
    ): ObjectNode =
        factory.objectNode().also { node ->
            node.put("companyId", companyId)
            node.put("name", party.name)
            node.put("registrationNumber", party.registrationNumber)
            node.put("taxNumber", party.taxNumber)
            node.put("country", party.country)
            node.put("email", party.email)
            if (party.addressLine1 == null && party.city == null && party.postalCode == null) {
                node.putNull("address")
            } else {
                node.set(
                    "address",
                    address(
                        AddressInfo(
                            UUID(0, 0),
                            "registeredOffice",
                            party.addressLine1.orEmpty(),
                            party.addressLine2,
                            party.city.orEmpty(),
                            party.postalCode,
                            party.region,
                            party.country.orEmpty(),
                            true,
                        ),
                    ),
                )
            }
        }

    fun party(company: CompanyInfo): ObjectNode =
        factory.objectNode().also { node ->
            node.put("companyId", company.id.toString())
            node.put("name", company.name)
            node.put("registrationNumber", company.registrationNumber)
            node.put("taxNumber", company.taxNumber)
            node.put("country", company.country)
            node.put("email", company.email)
            val address = company.primaryAddress
            if (address == null) node.putNull("address") else node.set("address", address(address))
        }

    private fun address(a: AddressInfo): ObjectNode =
        factory.objectNode().also {
            it.put("id", a.id.toString())
            it.put("type", a.type)
            it.put("line1", a.line1)
            it.put("line2", a.line2)
            it.put("city", a.city)
            it.put("postalCode", a.postalCode)
            it.put("region", a.region)
            it.put("country", a.country)
            it.put("isPrimary", a.isPrimary)
        }

    fun bank(account: com.eolentislabs.eolent.invoicing.domain.SellerBankAccount): ObjectNode =
        factory.objectNode().also {
            it.put("name", account.name)
            it.put("iban", account.iban)
            it.put("swift", account.swift)
            it.put("accountNumber", account.accountNumber)
        }

    /** The bank account an old system printed, or null when it printed none. */
    fun bank(
        name: String?,
        iban: String?,
        swift: String?,
        accountNumber: String?,
    ): ObjectNode? {
        if (listOf(name, iban, swift, accountNumber).all { it.isNullOrBlank() }) return null
        return factory.objectNode().also {
            it.put("name", name.orEmpty())
            it.put("iban", iban)
            it.put("swift", swift)
            it.put("accountNumber", accountNumber)
        }
    }

    fun write(
        seller: ObjectNode,
        customer: ObjectNode,
        bank: ObjectNode?,
    ): String =
        factory
            .objectNode()
            .also {
                it.set("seller", seller)
                it.set("customer", customer)
                if (bank == null) it.putNull("bank") else it.set("bank", bank)
            }.toString()
}
