package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceCalculator
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.ResolvedPrice
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.parties.contracts.CompanyInfo
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * The rules of a draft and its lines (PRD I1, I2, I8, P4), for a draft made over HTTP and one another module asks for
 * (O1). It reads and builds; the use cases save.
 */
internal class InvoiceDrafts(
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val companies: CompanyLookup,
    private val catalog: CatalogService,
    private val ids: IdGenerator,
    private val clock: Clock,
) {
    /** A new draft by the rules of a creation, not yet given to the store. */
    fun build(request: CreateInvoice): Invoice {
        request.validate()
        val seller = requireSeller(request.sellerId!!)
        val customer = request.customerCompanyId!!
        requireCustomer(customer)
        val issue = request.issueDate!!
        // The customer's own term comes before the seller's (PRD CL1).
        val term =
            request.paymentTermDays ?: catalog.getSettings(customer)?.paymentTermDays ?: seller.defaultPaymentTermDays
        val invoice = Invoice(ids.next(), clock.instant())
        invoice.sellerId = seller.id
        invoice.customerCompanyId = customer
        invoice.currency = request.currency ?: seller.defaultCurrency
        invoice.issueDate = issue
        invoice.taxPointDate = request.taxPointDate ?: InvoicingRules.lastDayOfPreviousMonth(issue)
        invoice.dueDate = request.dueDate ?: issue.plusDays(term.toLong())
        invoice.paymentTermDays = term
        invoice.printLanguage = request.printLanguage ?: seller.defaultPrintLanguage
        invoice.isReverseCharge = request.isReverseCharge
        invoice.note = request.note?.trim()?.takeIf { it.isNotEmpty() }
        invoice.discountPercent = request.discountPercent ?: BigDecimal.ZERO
        invoice.paymentMethod = request.paymentMethod ?: seller.defaultPaymentMethod
        invoice.paidAtConfirmation = request.paidAtConfirmation
        requirePayableAtConfirmation(invoice.paymentMethod, invoice.paidAtConfirmation)
        invoice.conversionRate = rate(invoice.currency, seller, request.conversionRate)
        invoice.accountingCurrency = seller.accountingCurrency
        invoice.bankAccountId = checkBankAccount(seller, request.bankAccountId)
        invoice.version = newVersion()
        return invoice
    }

    /**
     * A new line of [invoice] by the rules of an added line, not yet added to it. With [agreed] the unit price is the
     * caller's and no price list is asked for it (PRD O4).
     */
    fun line(
        invoice: Invoice,
        request: CreateLine,
        agreed: Boolean = false,
    ): InvoiceLine {
        request.validate()
        val rate = requireRate(request.taxRateId!!, invoice.taxPointDate)
        val listed = price(invoice, request.productId, true)
        val price = if (agreed) null else listed
        if (price == null && request.unitPrice == null && (agreed || request.lineTotal == null)) {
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
        line.agreedPrice = agreed
        line.discountPercent = request.discountPercent ?: BigDecimal.ZERO
        val unitPrice = line.unitPrice
        requireDiscountable(unitPrice, line.discountPercent)
        line.lineTotal =
            if (unitPrice != null) {
                lineAmount(line.quantity, unitPrice, line.discountPercent)
            } else {
                request.lineTotal!!
            }
        return line
    }

    /**
     * The change of one line of [invoice] by the rules of PRD I2, DC1, P4 and O4, saved by the caller. Nothing of the
     * line is changed when it is refused.
     */
    @Suppress("CyclomaticComplexMethod") // One branch per patchable field of a line, as in the PRD.
    fun change(
        invoice: Invoice,
        line: InvoiceLine,
        patch: Patch,
    ) {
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
            if (patch.has("discountPercent")) requireDiscountable(null, discount)
            discount = BigDecimal.ZERO
        }
        // Clearing the price needs a total to take its place (checked before anything is changed).
        if (patch.has("unitPrice") && unitPrice == null && typedTotal == null && line.unitPrice != null) {
            Refusals.refuse("Invoicing.Line.TotalRequired", "lineTotal")
        }
        val rate = if (rateId == line.taxRateId && !patch.has("taxRateId")) null else requireRate(rateId, invoice.taxPointDate)
        val previousProduct = line.productId
        // A user who changes the price of a line with an agreed price gives up the agreement (PRD O4); another
        // quantity keeps it.
        val agreed =
            line.agreedPrice && !replacedByTotal && sameAmount(unitPrice, line.unitPrice) && product == previousProduct
        // A price of a price list wins over what the client sent (PRD P4): the client cannot override it. It is asked
        // for, and the product of the quantity and the price checked (it may be too large though neither is), before
        // anything is changed.
        if (!replacedByTotal && unitPrice != null) lineAmount(quantity, unitPrice, discount)
        val listed = if (agreed) null else price(invoice, product, patch.has("productId") && product != previousProduct)
        if (listed != null) lineAmount(quantity, listed.unitPrice, discount)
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
            if (unitPrice != null) line.lineTotal = lineAmount(line.quantity, unitPrice, discount)
        }
        if (listed != null) reprice(line, listed.unitPrice)
    }

    private fun sameAmount(
        a: BigDecimal?,
        b: BigDecimal?,
    ): Boolean = if (a == null || b == null) a == null && b == null else a.compareTo(b) == 0

    /** A line whose total is typed has no discount (PRD DC1). */
    fun requireDiscountable(
        unitPrice: BigDecimal?,
        discountPercent: BigDecimal,
    ) {
        if (unitPrice == null && discountPercent.signum() != 0) Refusals.invalid("discountPercent")
    }

    // The price list price of an active product for the invoice's customer on its tax point date (PRD P4); null when the
    // line has no product or no price applies. A product that is deactivated or missing cannot be chosen for a line
    // ([chosen]); a line that already has one keeps working: it is re-priced only while the product is active.
    fun price(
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

    fun priceOf(
        invoice: Invoice,
        productId: UUID,
    ): ResolvedPrice? = catalog.resolve(invoice.customerCompanyId, productId, invoice.taxPointDate, invoice.currency)

    /** The price list price of an active product under another header than the invoice has; null when none applies. */
    fun priceUnder(
        customer: UUID,
        productId: UUID?,
        day: LocalDate,
        currency: String,
    ): ResolvedPrice? =
        productId?.takeIf { catalog.findProduct(it)?.isActive == true }?.let { catalog.resolve(customer, it, day, currency) }

    private fun hasActiveProduct(line: InvoiceLine): Boolean = line.productId?.let { catalog.findProduct(it)?.isActive } == true

    // The lines of the draft with an active product and the price list price each gets under a new header (PRD P4). A line
    // without one keeps its price as a typed one, except that a new currency would change the meaning of a price that came
    // from a list (a price applies under the old header and is the line's), or of an agreed one: that change is refused,
    // before anything is changed. An agreed price is never taken from a list again (O4).
    fun pricesUnder(
        invoice: Invoice,
        customer: UUID,
        taxPoint: LocalDate,
        currency: String,
    ): List<Pair<InvoiceLine, BigDecimal>> {
        if (currency != invoice.currency && invoice.lines.any { it.agreedPrice }) {
            Refusals.refuse("Invoicing.Line.PriceRequired", "currency")
        }
        return invoice.lines.filter { !it.agreedPrice && hasActiveProduct(it) }.mapNotNull { line ->
            val product = line.productId!!
            val resolved = catalog.resolve(customer, product, taxPoint, currency)
            if (resolved == null && currency != invoice.currency && samePrice(line.unitPrice, priceOf(invoice, product)?.unitPrice)) {
                Refusals.refuse("Invoicing.Line.PriceRequired", "currency")
            }
            resolved?.let {
                // The caller changed the header, not a line.
                lineAmount(line.quantity, it.unitPrice, line.discountPercent, "lines")
                line to it.unitPrice
            }
        }
    }

    private fun samePrice(
        a: BigDecimal?,
        b: BigDecimal?,
    ): Boolean = a != null && b != null && a.compareTo(b) == 0

    fun reprice(
        line: InvoiceLine,
        unitPrice: BigDecimal,
    ) {
        line.unitPrice = unitPrice
        line.lineTotal = lineAmount(line.quantity, unitPrice, line.discountPercent)
    }

    /** The line total of a quantity at a price; refused when it is too large to be stored. */
    fun lineAmount(
        quantity: BigDecimal,
        unitPrice: BigDecimal,
        discountPercent: BigDecimal,
        field: String = "lineTotal",
    ): BigDecimal {
        val total = InvoiceCalculator.lineTotal(quantity, unitPrice, discountPercent)
        if (!AmountLimits.holds(total)) Refusals.invalid(field)
        return total
    }

    // Every rate must exist and be valid on the tax point date (PRD I3); one that was only deactivated since does not block.
    fun requireRatesValid(invoice: Invoice) {
        for (id in invoice.lines.map { it.taxRateId }.distinct()) {
            val rate = rates.find(id)
            if (rate == null || !validOn(rate, invoice.taxPointDate)) Refusals.refuse("Invoicing.Line.TaxRateNotValid", "lines")
        }
    }

    // Nobody issues an amount they have not seen (PRD P4).
    fun requirePricesUnchanged(invoice: Invoice) {
        for (line in invoice.lines.filter { !it.agreedPrice && hasActiveProduct(it) }) {
            val now = priceOf(invoice, line.productId!!) ?: continue
            if (!samePrice(line.unitPrice, now.unitPrice)) Refusals.refuse("Invoicing.Line.PriceChanged", "lines")
        }
    }

    private fun validOn(
        rate: TaxRate,
        day: LocalDate,
    ): Boolean = rate.validFrom?.let { !day.isBefore(it) } != false && rate.validTo?.let { !day.isAfter(it) } != false

    fun requireSeller(id: UUID): Seller {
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

    fun requireCustomer(id: UUID): CompanyInfo {
        val customer = companies.get(id)
        if (customer == null) Refusals.refuse("Invoicing.Invoice.CustomerNotFound", "customerCompanyId")
        if (customer.status != "active") Refusals.refuse("Invoicing.Invoice.CustomerNotActive", "customerCompanyId")
        return customer
    }

    fun requireRate(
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
    fun checkRatesValidOn(
        invoice: Invoice,
        day: LocalDate,
    ) {
        for (id in invoice.lines.map { it.taxRateId }.distinct()) requireRate(id, day)
    }

    fun rate(
        currency: String,
        seller: Seller,
        given: BigDecimal?,
    ): BigDecimal {
        if (currency == seller.accountingCurrency) return BigDecimal.ONE
        if (given != null && given > AmountLimits.CONVERSION_RATE) Refusals.invalid("conversionRate")
        if (given == null || given.signum() <= 0 || !InvoicingRules.decimals(given, CONVERSION_DECIMALS)) {
            Refusals.refuse("Invoicing.Invoice.ConversionRateRequired", "conversionRate")
        }
        return given
    }

    fun checkBankAccount(
        seller: Seller,
        id: UUID?,
    ): UUID? {
        if (id != null && seller.bankAccounts.none { it.id == id }) {
            Refusals.refuse("Invoicing.Invoice.BankAccountNotOfSeller", "bankAccountId")
        }
        return id
    }

    fun requirePayableAtConfirmation(
        method: String,
        paidAtConfirmation: Boolean,
    ) {
        if (paidAtConfirmation && !PaymentMethods.canBePaidAtConfirmation(method)) {
            Refusals.refuse("Invoicing.Invoice.NotPayableAtConfirmation", "paidAtConfirmation")
        }
    }

    private companion object {
        const val CONVERSION_DECIMALS = 6
        const val MAX_NARRATION = 1000
    }
}
