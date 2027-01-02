package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.outbox.Outbox
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One line of a whole save after its shape was checked. */
internal class SentLine(
    val index: Int,
    val kept: InvoiceLine?,
    val values: Patch,
    val request: CreateLine,
)

/** The lines of a draft saved whole (PRD I16). The rules of a line are those of the operations on one line. */
internal class WholeLines(
    private val drafts: InvoiceDrafts,
    private val audit: InvoicingAudit,
) {
    /** The shape of every line: the types, the rules of a line that need no look at other records, and the identifiers. */
    fun read(
        invoice: Invoice?,
        lines: List<JsonNode>,
        maxLines: Int,
        problems: MutableList<ValidationItem>,
    ): List<SentLine> {
        requireCount(lines.size, maxLines)
        val byId = invoice?.lines?.associateBy { it.id }.orEmpty()
        val ids = mutableListOf<Pair<UUID, Int>>()
        val sent = mutableListOf<SentLine>()
        lines.forEachIndexed { index, line ->
            if (!line.isObject) {
                problems += Refusals.item(PlatformErrors.Items.INVALID, "lines/$index")
                return@forEachIndexed
            }
            var kept: InvoiceLine? = null
            val given = line.get("id")
            if (given != null && !given.isNull) {
                val id = lineId(given)
                if (id != null) ids += id to index
                kept = id?.let { byId[it] }
                if (kept == null) problems += Refusals.item(PlatformErrors.Items.UNKNOWN_VALUE, "lines/$index/id")
            }
            read(index, kept, line, sent, problems)
        }
        for ((_, same) in ids.groupBy { it.first }) {
            if (same.size > 1) {
                same.forEach { problems += Refusals.item("Eolent.Validation.Duplicate", "lines/${it.second}/id") }
            }
        }
        return sent
    }

    private fun read(
        index: Int,
        kept: InvoiceLine?,
        line: JsonNode,
        sent: MutableList<SentLine>,
        problems: MutableList<ValidationItem>,
    ) {
        val values = Patch.read(line, InvoiceService.LINE_PATCH_NAMES, numbers = InvoiceService.LINE_PATCH_NUMBERS)
        if (values.problems.isNotEmpty()) {
            problems += under(index, values.problems)
            return
        }
        try {
            val request =
                CreateLine(
                    values.id("taxRateId"),
                    values.get("narration"),
                    values.number("quantity"),
                    values.number("unitPrice"),
                    values.number("lineTotal"),
                    values.id("productId"),
                    values.number("discountPercent"),
                )
            request.validate()
            sent += SentLine(index, kept, values.whole(InvoiceService.LINE_PATCH_NAMES), request)
        } catch (refused: ValidationException) {
            problems += under(index, refused.items)
        }
    }

    /**
     * Makes the lines of the draft the sent ones, under the header as it is now; [taxPointBefore] and [currencyBefore]
     * are those the stored lines were written under. With [audited] the audit entries of the lines are written here.
     */
    fun set(
        outbox: Outbox,
        invoice: Invoice,
        sent: List<SentLine>,
        taxPointBefore: LocalDate,
        currencyBefore: String,
        audited: Boolean,
    ) {
        val positions = invoice.lines.map { it.position }
        val staying = sent.mapNotNull { it.kept?.id }.toSet()
        val gone = invoice.lines.filter { it.id !in staying }
        invoice.lines.removeAll(gone)
        val problems = mutableListOf<ValidationItem>()
        val ordered = mutableListOf<InvoiceLine>()
        val added = mutableListOf<InvoiceLine>()
        val befores = invoice.lines.associate { it.id to InvoiceAuditNodes.line(it) }
        for (line in sent) {
            try {
                val kept = line.kept
                if (kept != null) {
                    change(invoice, kept, line, taxPointBefore, currencyBefore)
                    ordered += kept
                } else {
                    val built = drafts.line(invoice, line.request)
                    ordered += built
                    added += built
                }
            } catch (refused: ValidationException) {
                problems += under(line.index, refused.items)
            }
        }
        if (problems.isNotEmpty()) throw ValidationException(problems.toList())
        order(ordered, added, positions)
        invoice.lines.addAll(added)
        if (!audited) return
        for (line in gone) {
            audit.change(outbox, "InvoiceLine", AuditKind.DELETE, line.id, InvoiceAuditNodes.line(line), null)
        }
        for (line in ordered) {
            val after = InvoiceAuditNodes.line(line)
            val before = befores[line.id]
            if (before == null) {
                audit.change(outbox, "InvoiceLine", AuditKind.CREATE, line.id, null, after)
            } else if (withoutPosition(before) != withoutPosition(after)) {
                // A line that only changed its place has no entry.
                audit.change(outbox, "InvoiceLine", AuditKind.UPDATE, line.id, before, after)
            }
        }
    }

    private fun withoutPosition(line: ObjectNode) = line.deepCopy().also { it.remove("position") }

    private fun change(
        invoice: Invoice,
        line: InvoiceLine,
        sent: SentLine,
        taxPointBefore: LocalDate,
        currencyBefore: String,
    ) {
        var values = sent.values
        val request = sent.request

        // A rate that stays is not asked for again (it may have been deactivated since), unless the tax point date it has
        // to hold on moved.
        if (request.taxRateId == line.taxRateId && invoice.taxPointDate == taxPointBefore) values = values.without("taxRateId")

        // A price of the old currency says nothing in the new one: an agreed price, and one a price list gave, must be
        // given anew.
        if (invoice.currency != currencyBefore && same(request.unitPrice, line.unitPrice) && request.productId == line.productId &&
            (line.agreedPrice || listedBefore(invoice, line, request.productId, taxPointBefore, currencyBefore))
        ) {
            Refusals.refuse("Invoicing.Line.PriceRequired", "unitPrice")
        }

        // A line is sent whole: without a quantity it has that of a new line.
        if (request.quantity == null) values = values.with("quantity", BigDecimal.ONE)

        // Neither a price nor a total: the price list gives the price, as it does for a new line.
        if (request.unitPrice == null && request.lineTotal == null) {
            val listed =
                drafts.price(invoice, request.productId, request.productId != line.productId)
                    ?: Refusals.refuse("Invoicing.Line.PriceRequired", "unitPrice")
            values = values.with("unitPrice", listed.unitPrice)
        }

        val stored = Figures(line)
        drafts.change(invoice, line, values)
        stored.keepEqual(line)
    }

    // No price applies now, and the price of the line is the one a price list gave under the old header.
    private fun listedBefore(
        invoice: Invoice,
        line: InvoiceLine,
        productId: UUID?,
        taxPoint: LocalDate,
        currency: String,
    ): Boolean {
        if (drafts.price(invoice, productId, false) != null) return false
        val old = drafts.priceUnder(invoice.customerCompanyId, line.productId, taxPoint, currency) ?: return false
        return same(old.unitPrice, line.unitPrice)
    }

    private fun same(
        a: BigDecimal?,
        b: BigDecimal?,
    ): Boolean = a != null && b != null && a.compareTo(b) == 0

    // A figure that is sent again keeps the way it is stored (`10` is `10.00`), so that the line did not change.
    private class Figures(
        line: InvoiceLine,
    ) {
        private val quantity = line.quantity
        private val unitPrice = line.unitPrice
        private val discountPercent = line.discountPercent
        private val lineTotal = line.lineTotal

        fun keepEqual(line: InvoiceLine) {
            if (line.quantity.compareTo(quantity) == 0) line.quantity = quantity
            if (unitPrice != null && line.unitPrice?.compareTo(unitPrice) == 0) line.unitPrice = unitPrice
            if (line.discountPercent.compareTo(discountPercent) == 0) line.discountPercent = discountPercent
            if (line.lineTotal.compareTo(lineTotal) == 0) line.lineTotal = lineTotal
        }
    }

    // Positions are unique in an invoice. When the kept lines stay in their order and new ones come last, nothing moves;
    // otherwise every line gets a position no stored line has (the numbering of the .NET module).
    private fun order(
        ordered: List<InvoiceLine>,
        added: List<InvoiceLine>,
        before: List<Int>,
    ) {
        val kept = ordered.size - added.size
        val head = ordered.take(kept)
        var last = before.maxOrNull() ?: 0
        if (head.none { it in added } && head.zipWithNext().all { (a, b) -> a.position < b.position }) {
            ordered.drop(kept).forEach { it.position = ++last }
            return
        }
        var position = if (before.isEmpty() || before.min() > ordered.size) 0 else last
        ordered.forEach { it.position = ++position }
    }

    companion object {
        fun requireCount(
            count: Int,
            maxLines: Int,
        ) {
            if (count > maxLines.coerceIn(1, InvoiceService.HIGHEST_MAX_LINES)) {
                throw ValidationException(listOf(Refusals.item(PlatformErrors.Items.OUT_OF_RANGE, "lines")))
            }
        }

        /** An id of a line in the one form the API writes, or null. */
        fun lineId(value: JsonNode): UUID? {
            if (!value.isString) return null
            val text = value.asString()
            return runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString().equals(text, ignoreCase = true) }
        }

        /** The refusals of a line at their place in the request. */
        fun under(
            index: Int,
            items: List<ValidationItem>,
        ): List<ValidationItem> =
            items.map { item ->
                val inside = (item.location as? ProblemLocation.Pointer)?.pointer.orEmpty()
                item.copy(location = ProblemLocation.Pointer("/lines/$index$inside"))
            }
    }
}
