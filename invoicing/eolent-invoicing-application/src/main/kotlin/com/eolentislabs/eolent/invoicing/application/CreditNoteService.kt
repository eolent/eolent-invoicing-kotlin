package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.CreditNoteInfo
import com.eolentislabs.eolent.invoicing.contracts.CreditNoteLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoiceVatInfo
import com.eolentislabs.eolent.invoicing.domain.CreditCalculation
import com.eolentislabs.eolent.invoicing.domain.CreditNoteCalculator
import com.eolentislabs.eolent.invoicing.domain.CreditProblem
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** The data of the created, updated and deleted events of a credit note (PRD K5): identifiers. */
public data class CreditNoteEventData(
    val creditNoteId: UUID,
    val correctedInvoiceId: UUID,
    val sellerId: UUID,
)

/**
 * The data of `invoicing.credit-note.confirmed` (PRD K5): the facts, amounts as signed differences. The names are the ones of
 * the hub's data schema. The reason is not in it: it may name a person.
 */
public data class CreditNoteConfirmedData(
    val creditNoteId: UUID,
    val correctedInvoiceId: UUID,
    val correctedDocumentNumber: String,
    val documentNumber: String,
    val sellerId: UUID,
    val customerCompanyId: UUID,
    val taxPointDate: String,
    val grandTotal: BigDecimal,
    val currency: String,
    val confirmedAt: String,
    val accountingCurrency: String,
    val conversionRate: BigDecimal,
    val accountingGrandTotal: BigDecimal,
)

/**
 * The use cases of credit notes (PRD CN1 to CN11). A credit note repeats its invoice: it reads no company, price, tax rate
 * or conversion rate of today, so that it can always be issued and always cancels exactly what was charged (CN2, CN4). It
 * never publishes an event of an invoice (K5).
 */
@Suppress("TooManyFunctions") // One service per document, as for invoices.
public class CreditNoteService(
    private val store: InvoiceStore,
    private val sellers: SellerStore,
    private val sequences: SequenceAdmin,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val copies: DocumentCopies,
    audit: AuditTrail? = null,
) : CreditNoteLookup {
    private val audit = InvoicingAudit(audit)

    private fun <T> tx(work: (Outbox) -> T): T = InvoicingTransactions.run(unit, work)

    /** A draft credit note for one confirmed invoice (PRD CN1 to CN4). Without lines it takes everything that remains. */
    public fun create(
        invoiceId: UUID,
        request: CreateCreditNote,
    ): Invoice =
        tx { outbox ->
            request.validate()
            val invoice = store.find(invoiceId) ?: notFound()
            if (invoice.isDraft) conflict("Invoicing.CreditNote.InvoiceNotConfirmed")
            if (invoice.grandTotal?.let { it.signum() > 0 } != true) conflict("Invoicing.CreditNote.InvoiceNotCreditable")
            val now = clock.instant()
            val issue = request.issueDate ?: LocalDate.now(clock.withZone(java.time.ZoneOffset.UTC))
            requireNotBefore(issue, invoice)
            val note = Invoice(ids.next(), now)
            note.documentType = DocumentTypes.CREDIT_NOTE
            note.correctsInvoiceId = invoice.id
            note.correctedDocumentNumber = invoice.documentNumber
            note.sellerId = invoice.sellerId
            note.customerCompanyId = invoice.customerCompanyId
            note.currency = invoice.currency
            note.conversionRate = invoice.conversionRate
            note.accountingCurrency = accountingCurrency(invoice)
            note.isReverseCharge = invoice.isReverseCharge
            note.printLanguage = invoice.printLanguage
            note.discountPercent = invoice.discountPercent
            note.paymentMethod = invoice.paymentMethod
            note.issueDate = issue
            note.dueDate = issue
            note.taxPointDate = request.taxPointDate!!
            note.reason = text(request.reason)
            note.note = text(request.note)
            note.version = newVersion()
            val confirmed = store.listConfirmedCreditNotes(invoice.id)
            val asked = request.lines?.filterNotNull().orEmpty()
            val lines =
                if (asked.isEmpty()) {
                    CreditNoteCalculator.everything(invoice, confirmed, newLine(note.id))
                } else {
                    build(invoice, confirmed, asked, note.id)
                }
            // Everything was credited already: such a draft could never be confirmed.
            if (lines.isEmpty()) Refusals.refuse("Invoicing.CreditNote.NothingCredited", "lines")
            writeTotals(lines, calculated(invoice, confirmed, lines))
            addLines(note, lines)
            store.add(note)
            publish(outbox, CREATED, note)
            audit.change(outbox, "Invoice", AuditKind.CREATE, note.id, null, InvoiceAuditNodes.invoice(note), SENSITIVE)
            note.lines.forEach { audit.change(outbox, "InvoiceLine", AuditKind.CREATE, it.id, null, InvoiceAuditNodes.line(it)) }
            note
        }

    /** One credit note with its lines, VAT rows and the number of the invoice it corrects. */
    public fun getRequired(id: UUID): Invoice = (store.find(id, DocumentTypes.CREDIT_NOTE) ?: notFound()).also { nameCorrected(listOf(it)) }

    /**
     * The line totals, VAT rows and totals of a draft as a confirmation now would compute them (PRD CN10), saved nowhere. The
     * lines are taken in their order. A draft that breaks a limit of CN5 by now is shown as it is: confirming it says what
     * is wrong.
     */
    public fun calculate(note: Invoice): CreditCalculation {
        val invoice = corrected(note)
        return CreditNoteCalculator.calculate(invoice, store.listConfirmedCreditNotes(invoice.id), note.lines.sortedBy { it.position })
    }

    /** Changes a draft (PRD CN10): the header fields by JSON Merge Patch, and the lines as a whole when they are given. */
    @Suppress("CyclomaticComplexMethod") // One branch per patchable field, as in the PRD.
    public fun update(
        id: UUID,
        body: JsonNode?,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val note = getRequired(id).also(precondition)
            val patch = Patch.read(body, PATCH_NAMES)
            val asked = patchedLines(body!!)
            requireDraft(note)
            patch.throwIfInvalid()
            val invoice = corrected(note)
            val issue = if (patch.has("issueDate")) patch.date("issueDate") ?: Refusals.required("issueDate") else note.issueDate
            requireNotBefore(issue, invoice)
            val taxPoint =
                if (patch.has("taxPointDate")) patch.date("taxPointDate") ?: Refusals.required("taxPointDate") else note.taxPointDate
            val reason = patch.apply("reason", note.reason)
            if (reason != null && reason.length > MAX_REASON) Refusals.invalid("reason")
            val remark = patch.apply("note", note.note)
            if (remark != null && remark.length > MAX_CREDIT_NOTE_NOTE) Refusals.invalid("note")
            // The new lines are checked before anything is changed, so that a refusal leaves the draft as it was.
            val lines =
                asked?.let {
                    val confirmed = store.listConfirmedCreditNotes(invoice.id)
                    build(invoice, confirmed, it, note.id).also { built ->
                        writeTotals(built, calculated(invoice, confirmed, built))
                    }
                }
            val before = InvoiceAuditNodes.invoice(note)
            note.issueDate = issue
            note.dueDate = issue
            note.taxPointDate = taxPoint
            note.reason = text(reason)
            note.note = text(remark)
            if (lines != null) {
                note.lines.forEach { audit.change(outbox, "InvoiceLine", AuditKind.DELETE, it.id, InvoiceAuditNodes.line(it), null) }
                note.lines.clear()
                addLines(note, lines)
                lines.forEach { audit.change(outbox, "InvoiceLine", AuditKind.CREATE, it.id, null, InvoiceAuditNodes.line(it)) }
            }
            note.updatedAt = clock.instant()
            note.version = newVersion()
            store.save(note)
            publish(outbox, UPDATED, note)
            audit.change(outbox, "Invoice", AuditKind.UPDATE, note.id, before, InvoiceAuditNodes.invoice(note), SENSITIVE)
            note
        }

    /** Deletes a draft with its lines. A confirmed credit note is never deleted (PRD I5). */
    public fun deleteDraft(
        id: UUID,
        precondition: (Invoice) -> Unit,
    ) {
        tx { outbox ->
            val note = (store.find(id, DocumentTypes.CREDIT_NOTE) ?: notFound()).also(precondition)
            requireDraft(note)
            store.remove(note)
            publish(outbox, DELETED, note)
            audit.change(outbox, "Invoice", AuditKind.DELETE, note.id, InvoiceAuditNodes.invoice(note), null, SENSITIVE)
        }
    }

    /**
     * Confirms a draft (PRD CN7): computes the totals and VAT rows within the limits (CN5, CN6), takes the number of the
     * seller's credit note series and the snapshot of the invoice without the bank account, and lowers the invoice's
     * credited totals, all in one transaction. The invoice is read before the confirmed credit notes and written with them:
     * of two confirmations that both counted without the other, the second finds the invoice changed and is refused (CN5),
     * or is repeated by the unit of work and then finds nothing left.
     */
    public fun confirm(
        id: UUID,
        precondition: (Invoice) -> Unit,
    ): Invoice =
        tx { outbox ->
            val note = getRequired(id).also(precondition)
            requireDraft(note)
            if (note.lines.isEmpty()) Refusals.refuse("Invoicing.CreditNote.NoLines", "lines")
            if (note.reason == null) Refusals.refuse("Invoicing.CreditNote.ReasonRequired", "reason")
            val invoice = corrected(note)
            val confirmed = store.listConfirmedCreditNotes(invoice.id)
            val lines = note.lines.sortedBy { it.position }
            val calculation = calculated(invoice, confirmed, lines)
            val totals = calculation.totals
            if (totals.grandTotal.signum() >= 0) Refusals.refuse("Invoicing.CreditNote.NothingCredited", "lines")
            val seller = sellers.find(note.sellerId) ?: notFound()
            val series =
                seller.activeCreditNoteSeries
                    ?: Refusals.refuse("Invoicing.CreditNote.SellerHasNoCreditNoteSeries", "sellerId")
            val before = InvoiceAuditNodes.invoice(note)
            val invoiceBefore = InvoiceAuditNodes.invoice(invoice)
            writeTotals(lines, calculation)
            for (row in totals.rows) {
                val vat = InvoiceVatRow(ids.next(), note.id)
                vat.ratePercent = row.ratePercent
                vat.discount = row.discount
                vat.base = row.base
                vat.vat = row.vat
                vat.total = row.total
                vat.baseAccounting = row.baseAccounting
                vat.vatAccounting = row.vatAccounting
                vat.totalAccounting = row.totalAccounting
                note.vatRows.add(vat)
            }
            note.totalLines = totals.totalLines
            note.grandTotal = totals.grandTotal
            note.totalLinesAccounting = totals.totalLinesAccounting
            note.grandTotalAccounting = totals.grandTotalAccounting
            note.snapshot = copies.complete(InvoiceSnapshots.withoutBank(invoice.snapshot!!), note, invoice)
            note.snapshotSource = invoice.snapshotSource
            val year = note.issueDate.year
            val key = NumberFormat.sequenceKey(seller.id, series.id, series.format, year, DocumentTypes.CREDIT_NOTE)
            sequences.ensure(key, series.firstCounter)
            note.requestNumber(key, series.format, year)
            note.status = InvoiceStatuses.CONFIRMED
            val now = clock.instant()
            note.confirmedAt = now
            note.updatedAt = now
            note.version = newVersion()

            invoice.creditedTotal = invoice.creditedTotal.add(totals.grandTotal)
            invoice.creditedTotalAccounting = invoice.creditedTotalAccounting.add(totals.grandTotalAccounting)
            invoice.updatedAt = now
            invoice.version = newVersion()

            // The invoice first: once the confirmed credit note is written, no query may run before the number is taken.
            store.save(invoice)
            store.save(note)
            outbox.publishAfterNumbering(CONFIRMED, note.id.toString()) {
                CreditNoteConfirmedData(
                    note.id,
                    invoice.id,
                    invoice.documentNumber!!,
                    note.documentNumber!!,
                    note.sellerId,
                    note.customerCompanyId,
                    note.taxPointDate.toString(),
                    note.grandTotal!!,
                    note.currency,
                    note.confirmedAt!!.toString(),
                    note.accountingCurrency!!,
                    note.conversionRate,
                    note.grandTotalAccounting!!,
                )
            }
            audit.change(outbox, "Invoice", AuditKind.UPDATE, note.id, before, InvoiceAuditNodes.invoice(note), SENSITIVE)
            audit.change(outbox, "Invoice", AuditKind.UPDATE, invoice.id, invoiceBefore, InvoiceAuditNodes.invoice(invoice), SENSITIVE)
            note
        }

    /** A page of credit notes, newest first (PRD CN11). */
    public fun list(
        limit: Int,
        after: ListPosition?,
        filter: InvoiceFilter,
    ): Page<Invoice> = store.list(limit, after, filter.copy(documentType = DocumentTypes.CREDIT_NOTE)).also { nameCorrected(it.items) }

    public fun count(filter: InvoiceFilter): Long = store.count(filter.copy(documentType = DocumentTypes.CREDIT_NOTE))

    // --- the lookup other modules use (PRD K5) -------------------------------------------------------------------------

    override fun get(id: UUID): CreditNoteInfo? = getMany(listOf(id)).firstOrNull()

    override fun getMany(ids: Collection<UUID>): List<CreditNoteInfo> {
        require(ids.size <= CreditNoteLookup.MAX_ITEMS) { "At most ${CreditNoteLookup.MAX_ITEMS} ids." }
        return infos(store.findConfirmed(ids, DocumentTypes.CREDIT_NOTE))
    }

    override fun search(
        documentNumber: String,
        limit: Int,
    ): List<CreditNoteInfo> {
        requireLimit(limit)
        return infos(store.searchConfirmed(documentNumber, limit, DocumentTypes.CREDIT_NOTE))
    }

    override fun listByTaxPoint(
        firstDay: LocalDate,
        lastDay: LocalDate,
        limit: Int,
        after: UUID?,
    ): List<CreditNoteInfo> {
        requireLimit(limit)
        require(!lastDay.isBefore(firstDay)) { "The range ends before it starts." }
        return infos(store.listConfirmedByTaxPoint(firstDay, lastDay, limit, after, DocumentTypes.CREDIT_NOTE))
    }

    override fun listByInvoice(invoiceId: UUID): List<CreditNoteInfo> = infos(store.listConfirmedCreditNotes(invoiceId))

    private fun requireLimit(limit: Int) {
        require(limit in 1..CreditNoteLookup.MAX_ITEMS) { "The limit is 1 to ${CreditNoteLookup.MAX_ITEMS}." }
    }

    private fun infos(notes: List<Invoice>): List<CreditNoteInfo> {
        nameCorrected(notes)
        return notes.map { n ->
            CreditNoteInfo(
                n.id,
                n.documentNumber!!,
                n.sellerId,
                n.customerCompanyId,
                n.currency,
                n.accountingCurrency!!,
                n.issueDate,
                n.taxPointDate,
                n.isReverseCharge,
                n.conversionRate,
                n.totalLines ?: BigDecimal.ZERO,
                n.grandTotal ?: BigDecimal.ZERO,
                n.totalLinesAccounting ?: BigDecimal.ZERO,
                n.grandTotalAccounting ?: BigDecimal.ZERO,
                n.vatRows.sortedBy { it.ratePercent }.map {
                    InvoiceVatInfo(it.ratePercent, it.base, it.vat, it.total, it.baseAccounting, it.vatAccounting, it.totalAccounting)
                },
                n.snapshot.orEmpty(),
                n.correctsInvoiceId!!,
                n.correctedDocumentNumber.orEmpty(),
                n.reason.orEmpty(),
            )
        }
    }

    // The number of the corrected invoice is shown with a credit note and stored only on the invoice.
    private fun nameCorrected(notes: List<Invoice>) {
        if (notes.isEmpty()) return
        val numbers = store.documentNumbers(notes.map { it.correctsInvoiceId!! }.distinct())
        notes.forEach { it.correctedDocumentNumber = numbers[it.correctsInvoiceId] }
    }

    private fun corrected(note: Invoice): Invoice = store.find(note.correctsInvoiceId!!) ?: notFound()

    // An invoice from before the accounting currency was kept on it shows the seller's of today. A rate other than 1 on an
    // invoice in that very currency says it was converted to another one, which is not known.
    private fun accountingCurrency(invoice: Invoice): String {
        invoice.accountingCurrency?.let { return it }
        val seller = sellers.find(invoice.sellerId) ?: notFound()
        if (invoice.currency == seller.accountingCurrency && invoice.conversionRate.compareTo(BigDecimal.ONE) != 0) {
            conflict("Invoicing.CreditNote.AccountingCurrencyUnknown")
        }
        return seller.accountingCurrency
    }

    private fun newLine(noteId: UUID): () -> InvoiceLine = { InvoiceLine(ids.next(), noteId, clock.instant()) }

    private fun build(
        invoice: Invoice,
        confirmed: List<Invoice>,
        asked: List<CreditNoteLineRequest>,
        noteId: UUID,
    ): List<InvoiceLine> {
        val left = CreditNoteCalculator.leftOfLines(invoice, confirmed)
        val line = newLine(noteId)
        val lines = mutableListOf<InvoiceLine>()
        for (wanted in asked) {
            val id = wanted.invoiceLineId
            if (id != null) {
                val source = invoice.lines.singleOrNull { it.id == id } ?: refused(CreditProblem.LineNotOnInvoice.name)
                val earlier = lines.filter { it.correctsLineId == id }.fold(BigDecimal.ZERO) { a, l -> a.add(l.quantity) }
                val rest = left.getValue(id).quantity.add(earlier)
                if (wanted.quantity == null && rest.signum() == 0) refused(CreditProblem.LineExceeded.name)
                lines += CreditNoteCalculator.byLine(line(), source, wanted.quantity ?: rest, lines.size + 1)
            } else {
                val percent = wanted.ratePercent!!
                if (invoice.vatRows.none { it.ratePercent.compareTo(percent) == 0 }) refused(RATE_NOT_ON_INVOICE)
                lines +=
                    CreditNoteCalculator.byRate(line(), invoice, percent, wanted.narration!!.trim(), wanted.amount!!, lines.size + 1)
            }
        }
        return lines
    }

    // The lines against what remains; refused when they break a limit.
    private fun calculated(
        invoice: Invoice,
        confirmed: List<Invoice>,
        lines: List<InvoiceLine>,
    ): CreditCalculation {
        val calculation = CreditNoteCalculator.calculate(invoice, confirmed, lines)
        if (calculation.problem != CreditProblem.None) refused(calculation.problem.name)
        return calculation
    }

    // What a draft keeps: the total of each line as it is computed now.
    private fun writeTotals(
        lines: List<InvoiceLine>,
        calculation: CreditCalculation,
    ) {
        lines.forEachIndexed { index, line -> line.lineTotal = calculation.lineTotals[index] }
    }

    private fun addLines(
        note: Invoice,
        lines: List<InvoiceLine>,
    ) {
        // A rate of an invoice that was loaded without any line has no tax rate a line could name.
        if (lines.any { it.taxRateId == UUID(0, 0) }) refused(RATE_NOT_ON_INVOICE)
        note.lines.addAll(lines)
    }

    // The lines of a change replace all lines: an array of line objects; an absent property leaves them.
    private fun patchedLines(body: JsonNode): List<CreditNoteLineRequest>? {
        val lines = body.get("lines") ?: return null
        if (!lines.isArray) Refusals.invalid("lines")
        return lines.values().map { patchedLine(it) ?: Refusals.invalid("lines") }
    }

    private fun patchedLine(node: JsonNode): CreditNoteLineRequest? {
        if (node !is ObjectNode) return null
        var readable = true

        fun <T> read(
            name: String,
            parse: (String) -> T,
        ): T? {
            val value = node.get(name)?.takeIf { !it.isNull } ?: return null
            val parsed = if (value.isString || value.isNumber) runCatching { parse(value.asString()) }.getOrNull() else null
            if (parsed == null) readable = false
            return parsed
        }
        val line =
            CreditNoteLineRequest(
                read("invoiceLineId") { UUID.fromString(it) },
                read("quantity") { BigDecimal(it) },
                read("ratePercent") { BigDecimal(it) },
                read("narration") { it },
                read("amount") { BigDecimal(it) },
            )
        val violations = Violations()
        line.validate(violations, "")
        return line.takeIf { readable && violations.isEmpty }
    }

    private fun refused(problem: String): Nothing = Refusals.refuse("Invoicing.CreditNote.$problem", "lines")

    private fun requireNotBefore(
        issue: LocalDate,
        invoice: Invoice,
    ) {
        if (issue.isBefore(invoice.issueDate)) Refusals.refuse("Invoicing.CreditNote.IssueDateBeforeInvoice", "issueDate")
    }

    private fun requireDraft(note: Invoice) {
        if (!note.isDraft) conflict("Invoicing.CreditNote.NotDraft")
    }

    private fun text(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    private fun publish(
        outbox: Outbox,
        type: String,
        note: Invoice,
    ) {
        outbox.publish(type, CreditNoteEventData(note.id, note.correctsInvoiceId!!, note.sellerId), note.id.toString())
    }

    public companion object {
        public const val CREATED: String = "invoicing.credit-note.created"
        public const val UPDATED: String = "invoicing.credit-note.updated"
        public const val CONFIRMED: String = "invoicing.credit-note.confirmed"
        public const val DELETED: String = "invoicing.credit-note.deleted"

        private const val RATE_NOT_ON_INVOICE = "RateNotOnInvoice"
        private val SENSITIVE = InvoiceAuditNodes.SENSITIVE

        /** The header properties a PATCH of a credit note may name. */
        public val PATCH_NAMES: List<String> = listOf("issueDate", "taxPointDate", "reason", "note")
    }
}
