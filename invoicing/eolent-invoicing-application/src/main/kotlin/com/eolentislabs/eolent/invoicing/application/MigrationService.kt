package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoicingMigration
import com.eolentislabs.eolent.invoicing.contracts.LegacyCreditNote
import com.eolentislabs.eolent.invoicing.contracts.LegacyInstalment
import com.eolentislabs.eolent.invoicing.contracts.LegacyInvoice
import com.eolentislabs.eolent.invoicing.contracts.LegacyLine
import com.eolentislabs.eolent.invoicing.contracts.LegacyVatRow
import com.eolentislabs.eolent.invoicing.contracts.MigrationDifference
import com.eolentislabs.eolent.invoicing.contracts.MigrationDifferencePage
import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceInstalment
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.Rounding
import com.eolentislabs.eolent.invoicing.domain.SnapshotSources
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Says whether the caller may use the migration port: the host holds `Invoicing.Migration.Resolve` (scope `host`). */
public fun interface InvoicingMigrationGuard {
    public fun require()
}

/**
 * The one-way migration of the old invoices and credit notes (PRD G1 to G5): stored figures are kept exactly, the load can be
 * repeated, and the check lists where they differ from the rules of the module.
 */
public class MigrationService(
    private val invoices: InvoiceStore,
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val companies: CompanyLookup,
    private val guard: InvoicingMigrationGuard,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val copies: DocumentCopies,
) : InvoicingMigration {
    override fun resolveInvoice(legacyId: String): UUID? {
        guard.require()
        return invoices.findByLegacyId(check(legacyId), DocumentTypes.INVOICE)
    }

    override fun resolveCreditNote(legacyId: String): UUID? {
        guard.require()
        return invoices.findByLegacyId(check(legacyId), DocumentTypes.CREDIT_NOTE)
    }

    override fun listAwaitingPaymentState(
        limit: Int,
        after: UUID?,
    ): List<UUID> {
        require(limit >= 1) { "The limit is at least 1." }
        guard.require()
        return invoices.listAwaitingPaymentState(limit, after)
    }

    override fun importInvoice(invoice: LegacyInvoice): UUID {
        guard.require()
        val legacyId = check(invoice.legacyId)
        return once(legacyId, DocumentTypes.INVOICE) { load(invoice, legacyId) }
    }

    override fun importCreditNote(creditNote: LegacyCreditNote): UUID {
        guard.require()
        val legacyId = check(creditNote.legacyId)
        return once(legacyId, DocumentTypes.CREDIT_NOTE) { loadCreditNote(creditNote, legacyId) }
    }

    // A load holds the unit of work of its item and writes the document and what belongs to it in that one unit.
    internal fun writeInvoice(invoice: LegacyInvoice): UUID = load(invoice, check(invoice.legacyId))

    internal fun writeCreditNote(creditNote: LegacyCreditNote): UUID = loadCreditNote(creditNote, check(creditNote.legacyId))

    // A document is loaded once: a repeat answers the loaded one.
    private fun once(
        legacyId: String,
        documentType: String,
        load: () -> UUID,
    ): UUID {
        invoices.findByLegacyId(legacyId, documentType)?.let { return it }
        return try {
            InvoicingTransactions.run(unit) { invoices.findByLegacyId(legacyId, documentType) ?: load() }
        } catch (violation: com.eolentislabs.eolent.kernel.errors.ValidationException) {
            // Two loads of the same old document at the same time: the unique index on the legacy id let one commit win; the
            // loser answers with the winner's, the loading being idempotent. Any other refusal goes on as it was.
            invoices.findByLegacyId(legacyId, documentType) ?: throw violation
        }
    }

    // The credit note and the invoice's credited totals are saved together or not at all.
    private fun loadCreditNote(
        old: LegacyCreditNote,
        legacyId: String,
    ): UUID {
        requireFree(legacyId, DocumentTypes.INVOICE)
        val badNumber = old.documentNumber.isBlank() || old.documentNumber.length > MAX_NUMBER
        val badReason = old.reason.isBlank() || old.reason.length > MAX_REASON
        val badTotal = old.grandTotal.signum() >= 0 || old.grandTotalAccounting.signum() > 0
        val totals = listOf(old.totalLines, old.grandTotal, old.totalLinesAccounting, old.grandTotalAccounting)
        val unfit = !fits(totals, old.lines, old.vatRows) || !discounts(old.discountPercent, old.lines)
        if (badNumber || badReason || badTotal || unfit) Refusals.invalid("creditNote")
        val invoice =
            invoices.findByLegacyId(check(old.invoiceLegacyId), DocumentTypes.INVOICE)?.let { invoices.find(it) }
                ?: Refusals.refuse("Invoicing.Legacy.InvoiceNotLoaded", "invoiceLegacyId")
        // The invoice keeps what all its credit notes took off, so that sum has to fit too.
        val credited = invoice.creditedTotal.add(old.grandTotal)
        val creditedAccounting = invoice.creditedTotalAccounting.add(old.grandTotalAccounting)
        if (!AmountLimits.holds(credited) || !AmountLimits.holds(creditedAccounting)) Refusals.invalid("creditNote")
        requireNumberAndRates(invoice.sellerId, old.documentNumber, old.lines)
        val now = clock.instant()
        val note = Invoice(ids.next(), now)
        note.documentType = DocumentTypes.CREDIT_NOTE
        note.correctsInvoiceId = invoice.id
        note.sellerId = invoice.sellerId
        note.customerCompanyId = invoice.customerCompanyId
        note.currency = invoice.currency
        note.issueDate = old.issueDate
        note.taxPointDate = old.taxPointDate
        note.dueDate = old.issueDate
        note.printLanguage = invoice.printLanguage
        note.isReverseCharge = invoice.isReverseCharge
        note.paymentMethod = invoice.paymentMethod
        note.conversionRate = invoice.conversionRate
        note.accountingCurrency =
            invoice.accountingCurrency ?: checkNotNull(sellers.find(invoice.sellerId)).accountingCurrency
        note.reason = old.reason.trim()
        note.discountPercent = old.discountPercent
        note.note = old.note
        note.status = InvoiceStatuses.CONFIRMED
        note.documentNumber = old.documentNumber
        note.confirmedAt = now
        note.totalLines = old.totalLines
        note.grandTotal = old.grandTotal
        note.totalLinesAccounting = old.totalLinesAccounting
        note.grandTotalAccounting = old.grandTotalAccounting
        note.legacyNumber = true
        note.legacyId = legacyId
        note.snapshotSource = invoice.snapshotSource
        note.snapshot =
            InvoiceSnapshots.printed(
                invoice.snapshot!!,
                old.printedSeller,
                old.printedCustomer,
                old.sellerTaxNumber,
                old.customerTaxNumber,
            )
        note.version = newVersion()
        addStored(note, old.lines, old.vatRows, now)
        note.snapshot = copies.complete(note.snapshot!!, note, invoice)
        invoices.add(note)

        invoice.creditedTotal = invoice.creditedTotal.add(old.grandTotal)
        invoice.creditedTotalAccounting = invoice.creditedTotalAccounting.add(old.grandTotalAccounting)
        invoice.updatedAt = now
        invoice.version = newVersion()
        invoices.save(invoice)
        return note.id
    }

    private fun requireFree(
        legacyId: String,
        otherType: String,
    ) {
        if (invoices.findByLegacyId(legacyId, otherType) != null) Refusals.refuse("Invoicing.Legacy.IdUsed", "legacyId")
    }

    private fun requireNumberAndRates(
        sellerId: UUID,
        documentNumber: String,
        lines: List<LegacyLine>,
    ) {
        if (invoices.documentNumberExists(sellerId, documentNumber)) {
            Refusals.refuse("Invoicing.Legacy.NumberExists", "documentNumber")
        }
        for (rateId in lines.map { it.taxRateId }.distinct()) {
            if (rates.find(rateId) == null) Refusals.refuse("Invoicing.Legacy.TaxRateNotLoaded", "taxRateId")
        }
    }

    // Whether every figure of an old document fits where it is stored.
    private fun fits(
        totals: List<BigDecimal>,
        lines: List<LegacyLine>,
        rows: List<LegacyVatRow>,
    ): Boolean =
        totals.all(AmountLimits::holds) &&
            lines.all {
                it.quantity.abs() <= AmountLimits.QUANTITY &&
                    AmountLimits.holds(it.lineTotal) &&
                    it.unitPrice?.let(AmountLimits::holds) != false &&
                    it.taxRatePercent.abs() <= AmountLimits.RATE_PERCENT
            } &&
            rows.all { row ->
                val amounts = listOf(row.base, row.vat, row.base.add(row.vat), row.baseAccounting, row.vatAccounting)
                row.ratePercent.abs() <= AmountLimits.RATE_PERCENT &&
                    amounts.all(AmountLimits::holds) &&
                    AmountLimits.holds(row.baseAccounting.add(row.vatAccounting))
            }

    // The rules of the module for a discount (PRD DC1, DC2); a line with a typed total has none.
    private fun discounts(
        document: BigDecimal,
        lines: List<LegacyLine>,
    ): Boolean =
        InvoicingRules.isDiscount(document) &&
            lines.all {
                InvoicingRules.isDiscount(it.discountPercent) && (it.discountPercent.signum() == 0 || it.unitPrice != null)
            }

    // The lines and VAT rows exactly as the old system stored them (PRD G3).
    private fun addStored(
        document: Invoice,
        lines: List<LegacyLine>,
        rows: List<LegacyVatRow>,
        now: Instant,
    ) {
        for (line in lines) {
            val added = InvoiceLine(ids.next(), document.id, now)
            added.position = line.position
            added.narration = line.narration.trim().ifBlank { "-" }
            added.quantity = line.quantity
            added.taxRateId = line.taxRateId
            added.taxRatePercent = line.taxRatePercent
            added.lineTotal = line.lineTotal
            added.unitPrice = line.unitPrice?.let(Rounding::money)
            added.productId = line.productId
            added.discountPercent = line.discountPercent
            document.lines.add(added)
        }
        // The discount of a rate is what its lines are above its stored base, so that the subtotal less the discount is the
        // base the old system kept.
        val discounted = mutableSetOf<BigDecimal>()
        for (row in rows) {
            val added = InvoiceVatRow(ids.next(), document.id)
            val rate = row.ratePercent.stripTrailingZeros()
            if (document.discountPercent.signum() != 0 && discounted.add(rate)) {
                val ofRate = lines.filter { it.taxRatePercent.compareTo(rate) == 0 }
                added.discount = ofRate.sumOf { it.lineTotal }.subtract(row.base)
            }
            added.ratePercent = row.ratePercent
            added.base = row.base
            added.vat = row.vat
            added.total = row.base.add(row.vat)
            added.baseAccounting = row.baseAccounting
            added.vatAccounting = row.vatAccounting
            added.totalAccounting = row.baseAccounting.add(row.vatAccounting)
            document.vatRows.add(added)
        }
    }

    private fun load(
        invoice: LegacyInvoice,
        legacyId: String,
    ): UUID {
        requireFree(legacyId, DocumentTypes.CREDIT_NOTE)
        val badNumber = invoice.documentNumber.isBlank() || invoice.documentNumber.length > MAX_NUMBER
        val rate = invoice.conversionRate
        val badRate = rate.signum() <= 0 || rate > AmountLimits.CONVERSION_RATE
        val totals = listOf(invoice.totalLines, invoice.grandTotal, invoice.totalLinesAccounting, invoice.grandTotalAccounting)
        val tooLarge =
            !fits(totals, invoice.lines, invoice.vatRows) || !invoice.instalments.all { AmountLimits.holds(it.amount) }
        val badDiscount = !discounts(invoice.discountPercent, invoice.lines)
        if (badNumber || !InvoicingRules.isCurrency(invoice.currency) || badRate || tooLarge || badDiscount) {
            Refusals.invalid("invoice")
        }
        val seller = sellers.find(invoice.sellerId) ?: Refusals.refuse("Invoicing.Legacy.SellerNotLoaded", "sellerId")
        val customer =
            companies.get(invoice.customerCompanyId) ?: Refusals.refuse("Invoicing.Legacy.CustomerNotLoaded", "customerCompanyId")
        val sellerParty = companies.get(seller.companyId) ?: Refusals.refuse("Invoicing.Legacy.SellerNotLoaded", "sellerId")
        requireNumberAndRates(seller.id, invoice.documentNumber, invoice.lines)
        val instalments = storedInstalments(invoice.instalments)
        val now = clock.instant()
        val loaded = Invoice(ids.next(), now)
        loaded.sellerId = seller.id
        loaded.customerCompanyId = customer.id
        loaded.currency = invoice.currency
        loaded.issueDate = invoice.issueDate
        loaded.taxPointDate = invoice.taxPointDate
        loaded.dueDate = invoice.dueDate
        loaded.paymentTermDays = invoice.paymentTermDays
        loaded.printLanguage = invoice.printLanguage
        loaded.isReverseCharge = invoice.isReverseCharge
        loaded.conversionRate = invoice.conversionRate
        loaded.accountingCurrency = seller.accountingCurrency
        loaded.status = InvoiceStatuses.CONFIRMED
        loaded.documentNumber = invoice.documentNumber
        loaded.confirmedAt = now
        loaded.totalLines = invoice.totalLines
        loaded.grandTotal = invoice.grandTotal
        loaded.totalLinesAccounting = invoice.totalLinesAccounting
        loaded.grandTotalAccounting = invoice.grandTotalAccounting
        loaded.legacyNumber = true
        loaded.legacyId = legacyId
        loaded.snapshotSource = SnapshotSources.MIGRATION
        // The account the old system printed, never one of today (PRD IS5).
        val parties =
            InvoiceSnapshots.write(
                InvoiceSnapshots.party(sellerParty, invoice.printedSeller, invoice.sellerTaxNumber),
                InvoiceSnapshots.party(customer, invoice.printedCustomer, invoice.customerTaxNumber),
                InvoiceSnapshots.bank(invoice.bankName, invoice.bankIban, invoice.bankSwift, invoice.bankAccountNumber),
            )
        loaded.paymentMethod = invoice.paymentMethod ?: PaymentMethods.BANK_TRANSFER
        loaded.note = invoice.note
        loaded.discountPercent = invoice.discountPercent
        loaded.version = newVersion()
        addStored(loaded, invoice.lines, invoice.vatRows, now)
        loaded.snapshot = copies.complete(parties, loaded)
        for (instalment in instalments) {
            val added = InvoiceInstalment(ids.next(), loaded.id)
            added.dueDate = instalment.dueDate
            added.amount = instalment.amount
            loaded.instalments.add(added)
        }
        invoices.add(loaded)
        return loaded.id
    }

    // As they are stored: two decimals, one per day, above zero.
    private fun storedInstalments(old: List<LegacyInstalment>): List<LegacyInstalment> {
        val stored = old.map { LegacyInstalment(it.dueDate, Rounding.money(it.amount)) }
        if (stored.any { it.amount.signum() <= 0 } || stored.distinctBy { it.dueDate }.size != stored.size) {
            Refusals.invalid("instalments")
        }
        return stored
    }

    override fun findDifferences(
        limit: Int,
        after: UUID?,
    ): MigrationDifferencePage {
        guard.require()
        require(limit in 1..InvoiceLookup.MAX_ITEMS) { "The limit is 1 to ${InvoiceLookup.MAX_ITEMS}." }
        val scanned = invoices.listLegacy(limit, after)
        val found =
            scanned.flatMap { document ->
                val notes =
                    if (document.isCreditNote || document.creditedTotal.signum() == 0) {
                        emptyList()
                    } else {
                        invoices.listConfirmedCreditNotes(document.id)
                    }
                differences(document) +
                    if (document.isCreditNote) emptyList() else negative(document) + overCredited(document, notes)
            }
        return MigrationDifferencePage(found, if (scanned.size >= limit) scanned.last().id else null)
    }

    private fun check(legacyId: String): String {
        if (legacyId.isBlank() || legacyId.length > MAX_LEGACY_ID) Refusals.invalid("legacyId")
        return legacyId
    }

    public companion object {
        private const val MAX_NUMBER = 255
        private const val MAX_LEGACY_ID = 100
        private val ONE_UNIT = BigDecimal("0.01")

        /** The stored figures of a loaded invoice that differ from the recomputation by more than one smallest unit (PRD G3). */
        public fun differences(invoice: Invoice): List<MigrationDifference> {
            val totals = invoice.calculate()
            val found = mutableListOf<MigrationDifference>()

            fun compare(
                field: String,
                stored: BigDecimal?,
                recomputed: BigDecimal,
            ) {
                if (stored == null || stored.subtract(recomputed).abs() > ONE_UNIT) {
                    found += MigrationDifference(invoice.id, invoice.documentNumber.orEmpty(), field, stored ?: BigDecimal.ZERO, recomputed)
                }
            }

            fun rate(value: BigDecimal) = "vat:" + percent(value)
            compare("totalLines", invoice.totalLines, totals.totalLines)
            compare("grandTotal", invoice.grandTotal, totals.grandTotal)
            for (row in totals.rows) {
                val stored = invoice.vatRows.firstOrNull { it.ratePercent.compareTo(row.ratePercent) == 0 }
                compare(rate(row.ratePercent), stored?.vat ?: BigDecimal.ZERO, row.vat)
            }
            // A stored row of a rate the recomputation does not produce (a stray or wrong row in the old data) is a difference too.
            for (stray in invoice.vatRows.filter { r -> totals.rows.none { it.ratePercent.compareTo(r.ratePercent) == 0 } }) {
                compare(rate(stray.ratePercent), stray.vat, BigDecimal.ZERO)
            }
            return found
        }
    }
}

private fun percent(rate: BigDecimal): String = rate.stripTrailingZeros().toPlainString()

private fun difference(
    invoice: Invoice,
    field: String,
    stored: BigDecimal,
    recomputed: BigDecimal,
) = MigrationDifference(invoice.id, invoice.documentNumber.orEmpty(), field, stored, recomputed)

// An invoice from before PRD I3b: it charges less than nothing in all or at a rate.
private fun negative(invoice: Invoice): List<MigrationDifference> {
    val total =
        listOfNotNull(
            invoice.grandTotal?.takeIf { it.signum() < 0 }?.let { difference(invoice, "negativeTotal", it, BigDecimal.ZERO) },
        )
    return total +
        invoice.vatRows.filter { it.base.signum() < 0 || it.vat.signum() < 0 }.sortedBy { it.ratePercent }.map {
            val stored = if (it.vat.signum() < 0) it.vat else it.base
            difference(invoice, "negativeVat:" + percent(it.ratePercent), stored, BigDecimal.ZERO)
        }
}

// The limit of PRD CN5: what remains of each VAT row stays between nothing and the row, in base and VAT and in both
// currencies. One entry per rate: the first figure that is over says where to look.
private fun overCredited(
    invoice: Invoice,
    creditNotes: List<Invoice>,
): List<MigrationDifference> =
    creditNotes
        .flatMap { it.vatRows }
        .groupBy { it.ratePercent.stripTrailingZeros() }
        .toSortedMap()
        .mapNotNull { (rate, rows) ->
            val row = invoice.vatRows.firstOrNull { it.ratePercent.compareTo(rate) == 0 }
            val figures: List<Pair<BigDecimal, BigDecimal>> =
                listOf(
                    (row?.base ?: BigDecimal.ZERO) to rows.sumOf { it.base },
                    (row?.vat ?: BigDecimal.ZERO) to rows.sumOf { it.vat },
                    (row?.baseAccounting ?: BigDecimal.ZERO) to rows.sumOf { it.baseAccounting },
                    (row?.vatAccounting ?: BigDecimal.ZERO) to rows.sumOf { it.vatAccounting },
                )
            figures
                .firstOrNull { (invoiced, credited) ->
                    val left = invoiced.add(credited)
                    left < invoiced.min(BigDecimal.ZERO) || left > invoiced.max(BigDecimal.ZERO)
                }?.let { (invoiced, credited) ->
                    difference(invoice, "creditLimit:" + percent(rate), credited, invoiced.negate())
                }
        }
