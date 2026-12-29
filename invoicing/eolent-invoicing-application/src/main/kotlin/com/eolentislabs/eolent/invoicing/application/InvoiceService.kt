package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.InvoiceInfo
import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoiceVatInfo
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceCalculator
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceTotals
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.ResolvedPrice
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.SnapshotSources
import com.eolentislabs.eolent.invoicing.domain.TaxRate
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
    audit: AuditTrail? = null,
) : InvoiceLookup {
    private val audit = InvoicingAudit(audit)

    private fun <T> tx(work: (Outbox) -> T): T = InvoicingTransactions.run(unit, work)

    private val today: LocalDate get() = LocalDate.now(clock)

    public fun create(request: CreateInvoice): Invoice =
        tx { outbox ->
            request.validate()
            val seller = requireSeller(request.sellerId!!)
            requireCustomer(request.customerCompanyId!!)
            val issue = request.issueDate!!
            val term = request.paymentTermDays ?: seller.defaultPaymentTermDays
            val now = clock.instant()
            val invoice = Invoice(ids.next(), now)
            invoice.sellerId = seller.id
            invoice.customerCompanyId = request.customerCompanyId
            invoice.currency = request.currency ?: seller.defaultCurrency
            invoice.issueDate = issue
            invoice.taxPointDate = request.taxPointDate ?: InvoicingRules.lastDayOfPreviousMonth(issue)
            invoice.dueDate = request.dueDate ?: issue.plusDays(term.toLong())
            invoice.paymentTermDays = term
            invoice.printLanguage = request.printLanguage ?: seller.defaultPrintLanguage
            invoice.isReverseCharge = request.isReverseCharge
            invoice.note = request.note?.trim()?.takeIf { it.isNotEmpty() }
            invoice.paymentMethod = request.paymentMethod ?: seller.defaultPaymentMethod
            invoice.paidAtConfirmation = request.paidAtConfirmation
            requirePayableAtConfirmation(invoice.paymentMethod, invoice.paidAtConfirmation)
            invoice.conversionRate = rate(invoice.currency, seller, request.conversionRate)
            invoice.accountingCurrency = seller.accountingCurrency
            invoice.bankAccountId = checkBankAccount(seller, request.bankAccountId)
            invoice.version = newVersion()
            store.add(invoice)
            publish(outbox, CREATED, invoice)
            audit.change(outbox, "Invoice", AuditKind.CREATE, invoice.id, null, snapshot(invoice), SENSITIVE)
            invoice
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
            if (customer != invoice.customerCompanyId) requireCustomer(customer)
            val currency = patch.apply("currency", invoice.currency)!!
            if (!InvoicingRules.isCurrency(currency)) Refusals.invalid("currency")
            val issue = date(patch, "issueDate", invoice.issueDate)
            val taxPoint = date(patch, "taxPointDate", invoice.taxPointDate)
            val due = date(patch, "dueDate", invoice.dueDate)
            val term = if (patch.has("paymentTermDays")) patch.wholeNumber("paymentTermDays") else invoice.paymentTermDays
            if (term == null || term !in 0..MAX_TERM_DAYS) Refusals.invalid("paymentTermDays")
            val language = patch.apply("printLanguage", invoice.printLanguage)
            if (language != null && language.length > MAX_LANGUAGE) Refusals.invalid("printLanguage")
            val note = patch.apply("note", invoice.note)
            if (note != null && note.length > MAX_NOTE) Refusals.invalid("note")
            val method = patch.apply("paymentMethod", invoice.paymentMethod)
            if (!PaymentMethods.isValid(method)) Refusals.invalid("paymentMethod")
            val paidAtConfirmation = patch.flag("paidAtConfirmation", invoice.paidAtConfirmation)
            requirePayableAtConfirmation(method!!, paidAtConfirmation)
            val bank = if (patch.has("bankAccountId")) checkBankAccount(seller, patch.id("bankAccountId")) else invoice.bankAccountId
            val setsRate = patch.has("conversionRate") || currency != invoice.currency
            val rate =
                if (setsRate) {
                    rate(currency, seller, if (patch.has("conversionRate")) patch.number("conversionRate") else null)
                } else {
                    invoice.conversionRate
                }
            if (patch.has("taxPointDate") || patch.has("issueDate")) checkRatesValidOn(invoice, taxPoint)
            val headerChanged = customer != invoice.customerCompanyId || currency != invoice.currency || taxPoint != invoice.taxPointDate
            val prices = if (headerChanged) pricesUnder(invoice, customer, taxPoint, currency) else emptyList()
            val before = snapshot(invoice)
            for ((line, unitPrice) in prices) {
                val lineBefore = snapshot(line)
                reprice(line, unitPrice)
                audit.change(outbox, "InvoiceLine", AuditKind.UPDATE, line.id, lineBefore, snapshot(line))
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
            invoice.conversionRate = rate
            if (setsRate) invoice.accountingCurrency = seller.accountingCurrency
            touch(outbox, invoice, before)
            invoice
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
            audit.change(outbox, "Invoice", AuditKind.DELETE, invoice.id, snapshot(invoice), null, SENSITIVE)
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
            request.validate()
            val rate = requireRate(request.taxRateId!!, invoice.taxPointDate)
            val price = price(invoice, request.productId, true)
            if (price == null && request.unitPrice == null && request.lineTotal == null) {
                Refusals.refuse("Invoicing.Line.PriceRequired", "unitPrice")
            }
            val line = InvoiceLine(ids.next(), invoice.id, clock.instant())
            line.position = (invoice.lines.maxOfOrNull { it.position } ?: 0) + 1
            line.productId = request.productId
            line.narration = request.narration!!.trim()
            line.quantity = request.quantity ?: BigDecimal.ONE
            line.unitPrice = price?.unitPrice ?: request.unitPrice
            line.taxRateId = rate.id
            line.taxRatePercent = rate.ratePercent
            val unitPrice = line.unitPrice
            line.lineTotal = if (unitPrice != null) InvoiceCalculator.lineTotal(line.quantity, unitPrice) else request.lineTotal!!
            val before = snapshot(invoice)
            invoice.lines.add(line)
            audit.change(outbox, "InvoiceLine", AuditKind.CREATE, line.id, null, snapshot(line))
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
            if (quantity == null || quantity.signum() == 0 || !InvoicingRules.decimals(quantity, 4)) Refusals.invalid("quantity")
            if (unitPrice != null && !InvoicingRules.decimals(unitPrice, 2)) Refusals.invalid("unitPrice")
            if (typedTotal != null && !InvoicingRules.decimals(typedTotal, 2)) Refusals.invalid("lineTotal")
            // Clearing the price needs a total to take its place (checked before anything is changed).
            if (patch.has("unitPrice") && unitPrice == null && typedTotal == null && line.unitPrice != null) {
                Refusals.refuse("Invoicing.Line.TotalRequired", "lineTotal")
            }
            val rate = if (rateId == line.taxRateId && !patch.has("taxRateId")) null else requireRate(rateId, invoice.taxPointDate)
            val before = snapshot(line)
            val invoiceBefore = snapshot(invoice)
            val previousProduct = line.productId
            line.narration = narration.trim()
            line.quantity = quantity
            line.productId = product
            if (rate != null) {
                line.taxRateId = rate.id
                line.taxRatePercent = rate.ratePercent
            }
            if (typedTotal != null && (!patch.has("unitPrice") || unitPrice == null)) {
                // A typed total replaces the price when the patch gives no price or clears it: the line has no unit price any more.
                line.unitPrice = null
                line.lineTotal = typedTotal
            } else {
                line.unitPrice = unitPrice
                if (unitPrice != null) line.lineTotal = InvoiceCalculator.lineTotal(line.quantity, unitPrice)
            }
            // A price of a price list wins over what the client sent (PRD P4): the client cannot override it.
            price(invoice, line.productId, patch.has("productId") && product != previousProduct)?.let { resolved ->
                line.unitPrice = resolved.unitPrice
                line.lineTotal = InvoiceCalculator.lineTotal(line.quantity, resolved.unitPrice)
            }
            audit.change(outbox, "InvoiceLine", AuditKind.UPDATE, line.id, before, snapshot(line))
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
            val before = snapshot(invoice)
            invoice.lines.remove(line)
            audit.change(outbox, "InvoiceLine", AuditKind.DELETE, line.id, snapshot(line), null)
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
            requirePayableAtConfirmation(invoice.paymentMethod, invoice.paidAtConfirmation)
            val seller = requireSeller(invoice.sellerId)
            val series = seller.activeInvoiceSeries!!
            val customer = requireCustomer(invoice.customerCompanyId)
            val sellerParty = companies.get(seller.companyId) ?: Refusals.refuse("Invoicing.Invoice.SellerNotFound", "sellerId")
            val bank = invoice.bankAccountId?.let { bankId -> seller.bankAccounts.singleOrNull { it.id == bankId } }
            requireRatesValid(invoice)
            requirePricesUnchanged(invoice)
            // The rate was set for another accounting currency: only an invoice in the seller's own needs no new one (PRD I1).
            val rateIsStale = invoice.accountingCurrency != seller.accountingCurrency
            if (rateIsStale && invoice.currency != seller.accountingCurrency) {
                Refusals.refuse("Invoicing.Invoice.ConversionRateRequired", "conversionRate")
            }
            val before = snapshot(invoice)
            if (rateIsStale) {
                invoice.conversionRate = BigDecimal.ONE
                invoice.accountingCurrency = seller.accountingCurrency
            }
            val totals = invoice.calculate()
            // No invoice charges less than nothing (PRD I3b): no rate may sum below zero, so the grand total cannot either.
            // Something already invoiced is given back with a credit note.
            if (totals.rows.any { it.base.signum() < 0 }) Refusals.refuse("Invoicing.Invoice.NegativeRate", "lines")
            invoice.vatRows.clear()
            for (row in totals.rows) {
                val vat = InvoiceVatRow(ids.next(), invoice.id)
                vat.ratePercent = row.ratePercent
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
            invoice.snapshot =
                InvoiceSnapshots.write(
                    InvoiceSnapshots.party(sellerParty),
                    InvoiceSnapshots.party(customer),
                    bank?.let { InvoiceSnapshots.bank(it) },
                )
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
            audit.change(outbox, "Invoice", AuditKind.UPDATE, invoice.id, before, snapshot(invoice), SENSITIVE)
            invoice
        }

    /** A new draft with the header (today's dates, no number) and the lines of [sourceId] (PRD I6). */
    public fun duplicate(sourceId: UUID): Invoice =
        tx { outbox ->
            val source = getRequired(sourceId)
            val seller = requireSeller(source.sellerId)
            requireCustomer(source.customerCompanyId)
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
                added.taxRateId = line.taxRateId
                added.taxRatePercent = line.taxRatePercent
                added.lineTotal = line.lineTotal
                copy.lines.add(added)
            }
            // The copy is a new invoice: the prices that apply to it now (PRD P4). The currency is the same, so none is refused.
            for ((line, unitPrice) in pricesUnder(copy, copy.customerCompanyId, copy.taxPointDate, copy.currency)) reprice(line, unitPrice)
            store.add(copy)
            publish(outbox, CREATED, copy)
            audit.change(outbox, "Invoice", AuditKind.CREATE, copy.id, null, snapshot(copy), SENSITIVE)
            copy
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
    ): ResolvedPrice? = catalog.resolve(invoice.customerCompanyId, productId, invoice.taxPointDate, invoice.currency)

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
            )
        }
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    // The price list price of an active product for the invoice's customer on its tax point date (PRD P4); null when the line has no
    // product or no price applies. A product that is deactivated or missing cannot be chosen for a line ([chosen]); a line that already
    // has one keeps working: it is re-priced only while the product is active.
    private fun price(
        invoice: Invoice,
        productId: UUID?,
        chosen: Boolean,
    ): ResolvedPrice? {
        if (productId == null) return null
        val product = catalog.findProduct(productId)
        if (product != null && product.isActive) return priceOf(invoice, productId)
        if (chosen) {
            Refusals.refuse(if (product == null) "Invoicing.Line.ProductNotFound" else "Invoicing.Line.ProductNotActive", "productId")
        }
        return null
    }

    private fun hasActiveProduct(line: InvoiceLine): Boolean = line.productId?.let { catalog.findProduct(it)?.isActive } == true

    // The lines of the draft with an active product and the price list price each gets under a new header (PRD P4). A line without
    // one keeps its price as a typed one, except that a new currency would change the meaning of a price that came from a list (a
    // price applies under the old header and is the line's): that change is refused, before anything is changed.
    private fun pricesUnder(
        invoice: Invoice,
        customer: UUID,
        taxPoint: LocalDate,
        currency: String,
    ): List<Pair<InvoiceLine, BigDecimal>> =
        invoice.lines.filter(::hasActiveProduct).mapNotNull { line ->
            val product = line.productId!!
            val resolved = catalog.resolve(customer, product, taxPoint, currency)
            if (resolved == null && currency != invoice.currency && samePrice(line.unitPrice, priceOf(invoice, product)?.unitPrice)) {
                Refusals.refuse("Invoicing.Line.PriceRequired", "currency")
            }
            resolved?.let { line to it.unitPrice }
        }

    private fun samePrice(
        a: BigDecimal?,
        b: BigDecimal?,
    ): Boolean = a != null && b != null && a.compareTo(b) == 0

    private fun reprice(
        line: InvoiceLine,
        unitPrice: BigDecimal,
    ) {
        line.unitPrice = unitPrice
        line.lineTotal = InvoiceCalculator.lineTotal(line.quantity, unitPrice)
    }

    // Every rate must exist and be valid on the tax point date (PRD I3); one that was only deactivated since does not block.
    private fun requireRatesValid(invoice: Invoice) {
        for (id in invoice.lines.map { it.taxRateId }.distinct()) {
            val rate = rates.find(id)
            if (rate == null || !validOn(rate, invoice.taxPointDate)) Refusals.refuse("Invoicing.Line.TaxRateNotValid", "lines")
        }
    }

    // Nobody issues an amount they have not seen (PRD P4).
    private fun requirePricesUnchanged(invoice: Invoice) {
        for (line in invoice.lines.filter(::hasActiveProduct)) {
            val now = priceOf(invoice, line.productId!!) ?: continue
            if (!samePrice(line.unitPrice, now.unitPrice)) Refusals.refuse("Invoicing.Line.PriceChanged", "lines")
        }
    }

    private fun validOn(
        rate: TaxRate,
        day: LocalDate,
    ): Boolean = rate.validFrom?.let { !day.isBefore(it) } != false && rate.validTo?.let { !day.isAfter(it) } != false

    private fun date(
        patch: Patch,
        name: String,
        current: LocalDate,
    ): LocalDate = if (patch.has(name)) patch.date(name) ?: Refusals.required(name) else current

    private fun requireSeller(id: UUID): Seller {
        val seller = sellers.find(id)
        if (seller == null) Refusals.refuse("Invoicing.Invoice.SellerNotFound", "sellerId")
        // The seller's company in Parties counts too: a deactivated or erased one issues nothing (PRD S1).
        val company = companies.get(seller.companyId)
        if (!seller.isActive || company == null || company.status != "active" || company.isErased) {
            Refusals.refuse("Invoicing.Invoice.SellerNotActive", "sellerId")
        }
        if (seller.activeInvoiceSeries == null) Refusals.refuse("Invoicing.Invoice.SellerHasNoSeries", "sellerId")
        return seller
    }

    private fun requireCustomer(id: UUID): CompanyInfo {
        val customer = companies.get(id)
        if (customer == null) Refusals.refuse("Invoicing.Invoice.CustomerNotFound", "customerCompanyId")
        if (customer.status != "active") Refusals.refuse("Invoicing.Invoice.CustomerNotActive", "customerCompanyId")
        return customer
    }

    private fun requireRate(
        id: UUID,
        taxPointDate: LocalDate,
    ): TaxRate {
        val rate = rates.find(id)
        if (rate == null) Refusals.refuse("Invoicing.Line.TaxRateNotFound", "taxRateId")
        if (!rate.isActive) Refusals.refuse("Invoicing.Line.TaxRateNotActive", "taxRateId")
        if (!validOn(rate, taxPointDate)) Refusals.refuse("Invoicing.Line.TaxRateNotValid", "taxRateId")
        return rate
    }

    // A change of the tax point date must keep every line's rate valid on the new day.
    private fun checkRatesValidOn(
        invoice: Invoice,
        day: LocalDate,
    ) {
        for (id in invoice.lines.map { it.taxRateId }.distinct()) requireRate(id, day)
    }

    private fun rate(
        currency: String,
        seller: Seller,
        given: BigDecimal?,
    ): BigDecimal {
        if (currency == seller.accountingCurrency) return BigDecimal.ONE
        if (given == null || given.signum() <= 0 || !InvoicingRules.decimals(given, CONVERSION_DECIMALS)) {
            Refusals.refuse("Invoicing.Invoice.ConversionRateRequired", "conversionRate")
        }
        return given
    }

    private fun checkBankAccount(
        seller: Seller,
        id: UUID?,
    ): UUID? {
        if (id != null &&
            seller.bankAccounts.none { it.id == id }
        ) {
            Refusals.refuse("Invoicing.Invoice.BankAccountNotOfSeller", "bankAccountId")
        }
        return id
    }

    private fun requirePayableAtConfirmation(
        method: String,
        paidAtConfirmation: Boolean,
    ) {
        if (paidAtConfirmation && !PaymentMethods.canBePaidAtConfirmation(method)) {
            Refusals.refuse("Invoicing.Invoice.NotPayableAtConfirmation", "paidAtConfirmation")
        }
    }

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
        audit.change(outbox, "Invoice", AuditKind.UPDATE, invoice.id, before, snapshot(invoice), SENSITIVE)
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
        private const val CONVERSION_DECIMALS = 6
        private val SENSITIVE = listOf("snapshot", "reason")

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
            )
        public val PATCH_BOOLEANS: List<String> = listOf("isReverseCharge", "paidAtConfirmation")
        public val PATCH_NUMBERS: List<String> = listOf("paymentTermDays", "conversionRate")
        public val LINE_PATCH_NAMES: List<String> = listOf("narration", "quantity", "unitPrice", "lineTotal", "taxRateId", "productId")
        public val LINE_PATCH_NUMBERS: List<String> = listOf("quantity", "unitPrice", "lineTotal")

        internal fun snapshot(i: Invoice): ObjectNode =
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

        internal fun snapshot(l: InvoiceLine): ObjectNode =
            InvoicingAudit.node(
                "id" to l.id,
                "invoiceId" to l.invoiceId,
                "position" to l.position,
                "correctsLineId" to l.correctsLineId,
                "productId" to l.productId,
                "narration" to l.narration,
                "quantity" to l.quantity.toPlainString(),
                "unitPrice" to l.unitPrice?.toPlainString(),
                "taxRateId" to l.taxRateId,
                "taxRatePercent" to l.taxRatePercent.toPlainString(),
                "lineTotal" to l.lineTotal.toPlainString(),
                "createdAt" to l.createdAt,
            )
    }
}

/** The snapshot of the parties of a confirmed invoice (PRD I4), written as JSON with the property names the .NET module writes. */
internal object InvoiceSnapshots {
    private val factory = JsonNodeFactory.instance

    /** The parties of a corrected invoice as its credit note keeps them: without the bank account. */
    fun withoutBank(snapshot: String): String {
        val parties = JsonMapper.builder().build().readTree(snapshot)
        (parties as ObjectNode).putNull("bank")
        return parties.toString()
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
