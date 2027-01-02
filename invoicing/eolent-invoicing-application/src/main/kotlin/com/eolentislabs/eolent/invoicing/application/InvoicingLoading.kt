package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.LegacyCreditNote
import com.eolentislabs.eolent.invoicing.contracts.LegacyInstalment
import com.eolentislabs.eolent.invoicing.contracts.LegacyInvoice
import com.eolentislabs.eolent.invoicing.contracts.LegacyLine
import com.eolentislabs.eolent.invoicing.contracts.LegacyParty
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceCalculator
import com.eolentislabs.eolent.invoicing.domain.LegacyNumbers
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.Rounding
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val PAGE = 200
private const val MAX_NARRATION = 500
private const val MAX_NOTE = 2000
private const val MIN_INSTALMENTS = 2
private const val MAX_INSTALMENTS = 60

/** The total of loaded documents of one seller, year and currency. */
public data class LoadedTotal(
    val sellerLegacyId: String,
    val year: Int,
    val currency: String,
    val grandTotal: BigDecimal,
)

/**
 * The loading operations of invoices and credit notes (hub `spec/load.md` section 5): the documents of an old system are
 * written as they are. A rule that the database does not enforce is marked instead of refused; old figures are never
 * recalculated. They run only inside a load.
 *
 * [keepsPayments] says that the application has the payments module, which tells what an invoice still owes.
 */
@Suppress("TooManyFunctions")
public class InvoicingLoading(
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val catalog: CatalogStore,
    private val invoices: InvoiceStore,
    private val migration: MigrationService,
    private val sequences: SequenceAdmin,
    private val unit: UnitOfWork,
    private val keepsPayments: Boolean,
) {
    // What a request says about its document, read and checked once.
    private class Old(
        val request: LoadInvoice,
        val legacyId: String,
        val issued: LocalDate,
        val total: BigDecimal,
        val totalLines: BigDecimal,
        val seller: LegacyParty?,
        val customer: LegacyParty?,
        val instalments: List<LegacyInstalment>,
    )

    /** Loads a confirmed invoice or credit note. */
    public fun createDocument(
        request: LoadInvoice,
        legacyId: String,
        loadsPayments: Boolean,
        mark: LoadMarker,
    ): UUID {
        requireLoad(legacyId)
        return InvoicingTransactions.run(unit) {
            if (invoices.findByLegacyId(legacyId, DocumentTypes.INVOICE) != null ||
                invoices.findByLegacyId(legacyId, DocumentTypes.CREDIT_NOTE) != null
            ) {
                Refusals.refuse("Invoicing.Legacy.IdUsed", "legacyId")
            }
            val creditNote =
                when (request.documentType) {
                    null, "", DocumentTypes.INVOICE -> false
                    DocumentTypes.CREDIT_NOTE -> true
                    else -> Refusals.invalid("documentType")
                }
            val old = read(request, legacyId, creditNote)
            val id = if (creditNote) creditNote(old) else invoice(old)
            val type = if (creditNote) DocumentTypes.CREDIT_NOTE else DocumentTypes.INVOICE
            val document = invoices.find(id, type) ?: notFound()
            markDocument(old, document, mark)
            if (!creditNote) paymentState(old, document, loadsPayments, mark)
            raiseSeriesOf(document.sellerId, listOf(document))
            id
        }
    }

    /**
     * Raises the number series of every seller above the highest loaded number that its format gives, per year where the
     * format has one (PRD N4). A series is never lowered, so running it again changes nothing.
     */
    public fun raiseSeries() {
        requireLoad()
        InvoicingTransactions.run(unit) {
            loaded().groupBy { it.sellerId }.forEach { (seller, documents) -> raiseSeriesOf(seller, documents) }
        }
    }

    /**
     * The totals of the loaded invoices, or credit notes, by seller, year of issue and currency; what the check of a
     * load compares with the old tables.
     */
    public fun totals(documentType: String): List<LoadedTotal> {
        val names = mutableMapOf<UUID, String>()
        return loaded()
            .filter { it.documentType == documentType }
            .groupBy { document ->
                val seller =
                    names.getOrPut(document.sellerId) {
                        sellers.find(document.sellerId)?.legacyId ?: document.sellerId.toString()
                    }
                Triple(seller, document.issueDate.year, document.currency)
            }.map { (key, documents) ->
                LoadedTotal(key.first, key.second, key.third, documents.sumOf { it.grandTotal ?: BigDecimal.ZERO })
            }
    }

    private fun loaded(): List<Invoice> {
        val all = mutableListOf<Invoice>()
        var after: UUID? = null
        do {
            val page = invoices.listLegacy(PAGE, after)
            all += page
            after = page.lastOrNull()?.id
        } while (page.size >= PAGE)
        return all
    }

    private fun read(
        request: LoadInvoice,
        legacyId: String,
        creditNote: Boolean,
    ): Old {
        val issued = request.issueDate ?: missing("issueDate")
        val total = request.grandTotal ?: missing("grandTotal")
        val totalLines = request.totalLines ?: missing("totalLines")
        val method = request.paymentMethod?.takeIf { it.isNotBlank() }
        if (method != null && !PaymentMethods.isValid(method)) Refusals.invalid("paymentMethod")
        if ((request.note?.length ?: 0) > MAX_NOTE) tooLong("note")
        // A credit note has no instalments (PRD IP3).
        val instalments =
            when {
                request.instalments.isNullOrBlank() -> emptyList()
                creditNote -> Refusals.invalid("instalments")
                else -> LegacyJson.instalments(request.instalments)
            }
        return Old(request, legacyId, issued, total, totalLines, printedSeller(request), printedCustomer(request), instalments)
    }

    private fun invoice(old: Old): UUID {
        val request = old.request
        val sellerId = request.sellerId ?: missing("sellerId")
        val customerId = request.customerCompanyId ?: missing("customerCompanyId")
        val owner = sellers.find(sellerId) ?: Refusals.refuse("Invoicing.Legacy.SellerNotLoaded", "sellerId")
        val currency = request.currency ?: owner.defaultCurrency
        val home = currency == owner.accountingCurrency
        val conversion = request.conversionRate ?: if (home) BigDecimal.ONE else missing("conversionRate")
        val accounting = accounting(old, home)
        return migration.writeInvoice(
            LegacyInvoice(
                old.legacyId,
                sellerId,
                customerId,
                request.documentNumber.orEmpty(),
                currency,
                old.issued,
                request.taxPointDate ?: old.issued,
                dueDate(old),
                termDays(old),
                conversion,
                request.isReverseCharge == true,
                request.printLanguage,
                old.totalLines,
                old.total,
                accounting.first,
                accounting.second,
                lines(request.lines),
                LegacyJson.vatRows(request.vatRows, home),
                old.seller,
                old.customer,
                request.note,
                request.paymentMethod?.takeIf { it.isNotBlank() } ?: owner.defaultPaymentMethod,
                old.instalments,
                request.discountPercent ?: BigDecimal.ZERO,
                request.bankName,
                request.bankIban,
                request.bankSwift,
                request.bankAccountNumber,
                request.sellerTaxNumber,
                request.customerTaxNumber,
            ),
        )
    }

    private fun dueDate(old: Old): LocalDate =
        old.instalments.maxOfOrNull { it.dueDate }
            ?: old.request.dueDate
            ?: old.issued.plusDays((old.request.paymentTermDays ?: 0).toLong())

    private fun termDays(old: Old): Int =
        old.request.paymentTermDays
            ?: old.request.dueDate?.let { maxOf(0, ChronoUnit.DAYS.between(old.issued, it).toInt()) }
            ?: 0

    private fun creditNote(old: Old): UUID {
        val request = old.request
        val corrected =
            request.correctsInvoiceId?.let { invoices.find(it) }
        val invoiceLegacyId =
            corrected?.legacyId ?: Refusals.refuse("Invoicing.Legacy.InvoiceNotLoaded", "correctsInvoiceId")
        val home = corrected.conversionRate.compareTo(BigDecimal.ONE) == 0
        val accounting = accounting(old, home)
        return migration.writeCreditNote(
            LegacyCreditNote(
                old.legacyId,
                invoiceLegacyId,
                request.documentNumber.orEmpty(),
                request.reason.orEmpty(),
                old.issued,
                request.taxPointDate ?: old.issued,
                old.totalLines,
                old.total,
                accounting.first,
                accounting.second,
                lines(request.lines),
                LegacyJson.vatRows(request.vatRows, home),
                old.seller,
                old.customer,
                request.note,
                request.discountPercent ?: BigDecimal.ZERO,
                request.sellerTaxNumber,
                request.customerTaxNumber,
            ),
        )
    }

    // The amounts in the accounting currency are the same when the currency is; otherwise the old system has to give them.
    private fun accounting(
        old: Old,
        home: Boolean,
    ): Pair<BigDecimal, BigDecimal> =
        (old.request.totalLinesAccounting ?: if (home) old.totalLines else missing("totalLinesAccounting")) to
            (old.request.grandTotalAccounting ?: if (home) old.total else missing("grandTotalAccounting"))

    private fun lines(json: String?): List<LegacyLine> {
        val taxRates = mutableMapOf<String, TaxRate>()
        val products = mutableMapOf<String, UUID>()
        return LegacyJson.lines(json).mapIndexed { index, line ->
            val name = line.taxRate ?: missing("lines")
            val total = line.lineTotal ?: missing("lines")
            if ((line.narration?.length ?: 0) > MAX_NARRATION) tooLong("lines")
            val rate =
                taxRates.getOrPut(name) {
                    rates.findByLegacyId(name) ?: Refusals.refuse("Invoicing.Legacy.TaxRateNotLoaded", "lines")
                }
            val product =
                line.product?.takeIf { it.isNotBlank() }?.let { legacy ->
                    products.getOrPut(legacy) {
                        catalog.findProductByLegacyId(legacy)
                            ?: Refusals.refuse("Invoicing.Legacy.ProductNotLoaded", "lines")
                    }
                }
            LegacyLine(
                line.position ?: (index + 1),
                line.narration.orEmpty(),
                line.quantity ?: BigDecimal.ONE,
                total,
                rate.id,
                line.taxRatePercent ?: rate.ratePercent,
                line.unitPrice,
                product,
                line.discountPercent ?: BigDecimal.ZERO,
            )
        }
    }

    private fun markDocument(
        old: Old,
        document: Invoice,
        mark: LoadMarker,
    ) {
        if (!document.isCreditNote) {
            if (old.seller == null) mark("Invoicing.Legacy.SnapshotOfToday", "sellerName")
            if (old.customer == null) mark("Invoicing.Legacy.SnapshotOfToday", "customerName")
        }
        MigrationService.differences(document).forEach { mark("Invoicing.Legacy.TotalsDiffer", it.field) }
        val priceDiffers =
            document.lines.any { line ->
                val price = line.unitPrice
                price != null && InvoiceCalculator.lineTotal(line.quantity, price, line.discountPercent).compareTo(line.lineTotal) != 0
            }
        if (priceDiffers) mark("Invoicing.Legacy.UnitPriceDiffers", "lines")
        if (old.instalments.isNotEmpty()) markInstalments(old, document, mark)
        val corrected = document.correctsInvoiceId?.let { invoices.find(it) }
        if (corrected != null && corrected.creditedTotal.negate() > (corrected.grandTotal ?: BigDecimal.ZERO)) {
            mark("Invoicing.Legacy.CreditExceedsInvoice", "grandTotal")
        }
    }

    // What confirming would refuse (PRD IP1, IP2), and a due date of the old document that the invoice does not keep.
    private fun markInstalments(
        old: Old,
        document: Invoice,
        mark: LoadMarker,
    ) {
        val sum = document.instalments.sumOf { it.amount }
        if (old.instalments.size !in MIN_INSTALMENTS..MAX_INSTALMENTS ||
            sum.compareTo(Rounding.money(old.total)) != 0 ||
            old.instalments.any { it.dueDate < old.issued }
        ) {
            mark("Invoicing.Legacy.InstalmentsDiffer", "instalments")
        }
        // The invoice takes the last instalment's date as its due date; an old document that said another date is marked.
        val oldDue = old.request.dueDate
        if (oldDue != null && oldDue != document.dueDate) mark("Invoicing.Legacy.DueDateDiffers", "dueDate")
    }

    // What an invoice still owes is only known where the old system says what was paid. There Payments tells it at the
    // end of the load that loads its payments; until then, and elsewhere, the state stays unknown, and the load says so.
    // Such an invoice waits, so that a later load of the payments settles it; one the old system says nothing about never does.
    private fun paymentState(
        old: Old,
        document: Invoice,
        loadsPayments: Boolean,
        mark: LoadMarker,
    ) {
        if (!keepsPayments) return
        if (old.request.paymentsKnown != false) {
            document.paymentStateVersion = 0
            invoices.save(document)
        }
        if (!(old.request.paymentsKnown ?: loadsPayments)) mark("Invoicing.Legacy.PaymentUnknown", "paymentState")
    }

    // Raises the series of one seller above the numbers of these documents. Each loaded document raises its own, so that
    // nobody gets a number that a loaded document holds, also when a load stops half way.
    private fun raiseSeriesOf(
        sellerId: UUID,
        documents: List<Invoice>,
    ) {
        val seller = sellers.find(sellerId) ?: notFound()
        for (series in seller.series) {
            val yearly = NumberFormat.restartsEveryYear(series.format)
            documents
                .filter { it.documentType == series.documentType }
                .groupBy { if (yearly) it.issueDate.year else 1 }
                .toSortedMap()
                .forEach { (year, ofYear) ->
                    val numbers = ofYear.map { it.documentNumber.orEmpty() }
                    val next = LegacyNumbers.firstFreeCounter(series.format, year, numbers)
                    if (next > series.firstCounter) {
                        val key = NumberFormat.sequenceKey(sellerId, series.id, series.format, year, series.documentType)
                        sequences.raise(key, next - 1)
                    }
                }
        }
    }

    private fun printedSeller(r: LoadInvoice): LegacyParty? =
        printedParty(
            "sellerName",
            LegacyParty(
                r.sellerName.orEmpty(),
                r.sellerRegistrationNumber,
                r.sellerTaxNumber,
                r.sellerCountry,
                r.sellerEmail,
                r.sellerAddressLine1,
                r.sellerAddressLine2,
                r.sellerCity,
                r.sellerPostalCode,
            ),
        )

    private fun printedCustomer(r: LoadInvoice): LegacyParty? =
        printedParty(
            "customerName",
            LegacyParty(
                r.customerName.orEmpty(),
                r.customerRegistrationNumber,
                r.customerTaxNumber,
                r.customerCountry,
                r.customerEmail,
                r.customerAddressLine1,
                r.customerAddressLine2,
                r.customerCity,
                r.customerPostalCode,
            ),
        )

    // Parts of a printed party without its name would be lost in silence. A tax number alone is used in the copy of the party of today.
    private fun printedParty(
        nameField: String,
        party: LegacyParty,
    ): LegacyParty? {
        if (party.name.isNotBlank()) return party
        val parts =
            with(party) {
                listOf(registrationNumber, country, email, addressLine1, addressLine2, city, postalCode)
            }
        if (parts.any { !it.isNullOrBlank() }) missing(nameField)
        return null
    }

    public companion object {
        /** The rules an invoice or a credit note may be loaded against. */
        public val INVOICE_MARKS: List<String> =
            listOf(
                "Invoicing.Legacy.SnapshotOfToday",
                "Invoicing.Legacy.TotalsDiffer",
                "Invoicing.Legacy.CreditExceedsInvoice",
                "Invoicing.Legacy.PaymentUnknown",
                "Invoicing.Legacy.UnitPriceDiffers",
                "Invoicing.Legacy.InstalmentsDiffer",
                "Invoicing.Legacy.DueDateDiffers",
                "Invoicing.Legacy.CustomerErased",
            )
    }
}
