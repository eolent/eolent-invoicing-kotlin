package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoicingMigration
import com.eolentislabs.eolent.invoicing.contracts.LegacyInvoice
import com.eolentislabs.eolent.invoicing.contracts.MigrationDifference
import com.eolentislabs.eolent.invoicing.contracts.MigrationDifferencePage
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.SnapshotSources
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID

/** Says whether the caller may use the migration port: the host holds `Invoicing.Migration.Resolve` (scope `host`). */
public fun interface InvoicingMigrationGuard {
    public fun require()
}

/** The one-way migration of the old invoices (PRD G1 to G4): stored figures are kept exactly, the load can be repeated. */
public class MigrationService(
    private val invoices: InvoiceStore,
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val companies: CompanyLookup,
    private val guard: InvoicingMigrationGuard,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
) : InvoicingMigration {
    override fun resolveInvoice(legacyId: String): UUID? {
        guard.require()
        return invoices.findByLegacyId(check(legacyId))
    }

    override fun importInvoice(invoice: LegacyInvoice): UUID {
        guard.require()
        val legacyId = check(invoice.legacyId)
        invoices.findByLegacyId(legacyId)?.let { return it }
        return try {
            InvoicingTransactions.run(unit) { load(invoice, legacyId) }
        } catch (violation: com.eolentislabs.eolent.kernel.errors.ValidationException) {
            // Two loads of the same old invoice at the same time: the unique index on the legacy id let one commit win; the loser
            // answers with the winner's, the loading being idempotent. Any other refusal goes on as it was.
            invoices.findByLegacyId(legacyId) ?: throw violation
        }
    }

    private fun load(
        invoice: LegacyInvoice,
        legacyId: String,
    ): UUID {
        invoices.findByLegacyId(legacyId)?.let { return it }
        val badNumber = invoice.documentNumber.isBlank() || invoice.documentNumber.length > MAX_NUMBER
        if (badNumber || !InvoicingRules.isCurrency(invoice.currency) || invoice.conversionRate.signum() <= 0) Refusals.invalid("invoice")
        val seller = sellers.find(invoice.sellerId) ?: Refusals.refuse("Invoicing.Legacy.SellerNotLoaded", "sellerId")
        val customer =
            companies.get(invoice.customerCompanyId) ?: Refusals.refuse("Invoicing.Legacy.CustomerNotLoaded", "customerCompanyId")
        val sellerParty = companies.get(seller.companyId) ?: Refusals.refuse("Invoicing.Legacy.SellerNotLoaded", "sellerId")
        if (invoices.documentNumberExists(
                seller.id,
                invoice.documentNumber,
            )
        ) {
            Refusals.refuse("Invoicing.Legacy.NumberExists", "documentNumber")
        }
        for (rateId in invoice.lines.map { it.taxRateId }.distinct()) {
            if (rates.find(rateId) == null) Refusals.refuse("Invoicing.Legacy.TaxRateNotLoaded", "taxRateId")
        }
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
        loaded.snapshot = InvoiceSnapshots.write(InvoiceSnapshots.party(sellerParty), InvoiceSnapshots.party(customer), null)
        loaded.version = newVersion()
        for (line in invoice.lines) {
            val added = InvoiceLine(ids.next(), loaded.id, now)
            added.position = line.position
            added.narration = line.narration.trim().ifBlank { "-" }
            added.quantity = line.quantity
            added.taxRateId = line.taxRateId
            added.taxRatePercent = line.taxRatePercent
            added.lineTotal = line.lineTotal
            loaded.lines.add(added)
        }
        for (row in invoice.vatRows) {
            val added = InvoiceVatRow(ids.next(), loaded.id)
            added.ratePercent = row.ratePercent
            added.base = row.base
            added.vat = row.vat
            added.total = row.base.add(row.vat)
            added.baseAccounting = row.baseAccounting
            added.vatAccounting = row.vatAccounting
            added.totalAccounting = row.baseAccounting.add(row.vatAccounting)
            loaded.vatRows.add(added)
        }
        invoices.add(loaded)
        return loaded.id
    }

    override fun findDifferences(
        limit: Int,
        after: UUID?,
    ): MigrationDifferencePage {
        guard.require()
        require(limit in 1..InvoiceLookup.MAX_ITEMS) { "The limit is 1 to ${InvoiceLookup.MAX_ITEMS}." }
        val scanned = invoices.listLegacy(limit, after)
        return MigrationDifferencePage(scanned.flatMap(::differences), if (scanned.size >= limit) scanned.last().id else null)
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

            fun rate(value: BigDecimal) = "vat:" + value.stripTrailingZeros().toPlainString()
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
