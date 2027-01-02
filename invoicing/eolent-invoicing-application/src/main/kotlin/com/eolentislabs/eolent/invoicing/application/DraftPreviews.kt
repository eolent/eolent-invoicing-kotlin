package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceCalculator
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.Rounding
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The computed values of a line that is not saved (PRD I17); null for what cannot be computed yet. */
public data class DraftPreviewLine(
    /** The unit price a save would store: the price list's where one applies. */
    val unitPrice: BigDecimal?,
    val taxRatePercent: BigDecimal?,
    val lineTotal: BigDecimal?,
    /** What the line discount takes off. */
    val discountAmount: BigDecimal?,
)

/** A VAT row of a preview of unsaved input; the accounting amounts are null while the conversion rate is not known. */
public data class DraftPreviewVatRow(
    val ratePercent: BigDecimal,
    val base: BigDecimal,
    val vat: BigDecimal,
    val total: BigDecimal,
    val baseAccounting: BigDecimal?,
    val vatAccounting: BigDecimal?,
    val totalAccounting: BigDecimal?,
    val discount: BigDecimal,
)

/**
 * What a preview of unsaved input answers (PRD I17). The totals are of the lines that have a total and a rate; they are
 * null while the document discount is not valid.
 */
public data class DraftPreview(
    val subtotal: BigDecimal?,
    val totalLines: BigDecimal?,
    val grandTotal: BigDecimal?,
    val totalLinesAccounting: BigDecimal?,
    val grandTotalAccounting: BigDecimal?,
    val vatRows: List<DraftPreviewVatRow>,
    val lines: List<DraftPreviewLine>,
)

/** The preview of what is on the screen, computed as a save would compute it (PRD I17). It reads and saves nothing. */
internal class DraftPreviews(
    private val store: InvoiceStore,
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val drafts: InvoiceDrafts,
    private val clock: Clock,
) {
    @Suppress("CyclomaticComplexMethod") // One value of the header after the other, each from the body or the saved draft.
    fun preview(
        body: JsonNode?,
        maxLines: Int,
    ): DraftPreview {
        val header = Patch.read(body, NAMES, numbers = NUMBERS)
        header.throwIfInvalid()

        // An empty text is a field not yet filled in.
        fun text(name: String): String? = header.get(name)?.takeIf { it.isNotEmpty() }

        fun id(name: String): UUID? = text(name)?.let { header.id(name) }

        fun date(name: String): LocalDate? = text(name)?.let { header.date(name) }

        val given = body!!.get("id")
        val saved =
            if (given == null || given.isNull) {
                null
            } else {
                WholeLines.lineId(given)?.let { store.find(it) } ?: notFound()
            }
        val lines = readLines(body, saved, maxLines)
        val seller = (saved?.sellerId ?: id("sellerId"))?.let { sellers.find(it) }
        val issue = date("issueDate") ?: saved?.issueDate ?: LocalDate.now(clock)
        val taxPoint = date("taxPointDate") ?: saved?.taxPointDate ?: InvoicingRules.lastDayOfPreviousMonth(issue)
        val currency = text("currency") ?: saved?.currency ?: seller?.defaultCurrency.orEmpty()
        val customer = id("customerCompanyId") ?: saved?.customerCompanyId
        val discount =
            if (header.has("discountPercent")) {
                header.number("discountPercent") ?: BigDecimal.ZERO
            } else {
                saved?.discountPercent ?: BigDecimal.ZERO
            }
        val context = Invoice(UUID(0, 0), Instant.EPOCH)
        context.customerCompanyId = customer ?: UUID(0, 0)
        context.currency = currency
        context.taxPointDate = taxPoint

        val computed = lines.map { line(context, saved, it, customer != null) }

        val rate =
            when {
                seller != null && currency == seller.accountingCurrency -> {
                    BigDecimal.ONE
                }

                header.has("conversionRate") -> {
                    header.number("conversionRate")
                }

                saved != null && saved.currency == currency && saved.accountingCurrency == seller?.accountingCurrency -> {
                    saved.conversionRate
                }

                else -> {
                    null
                }
            }?.takeIf { it.signum() > 0 && it <= AmountLimits.CONVERSION_RATE }

        if (!InvoicingRules.isDiscount(discount)) return DraftPreview(null, null, null, null, null, emptyList(), computed)

        val totals =
            InvoiceCalculator.calculate(
                computed.mapNotNull { line ->
                    line.lineTotal?.let { total -> line.taxRatePercent?.let { total to it } }
                },
                rate ?: BigDecimal.ONE,
                discount,
            )
        return DraftPreview(
            totals.rows.fold(totals.totalLines) { sum, row -> sum.add(row.discount) },
            totals.totalLines,
            totals.grandTotal,
            rate?.let { totals.totalLinesAccounting },
            rate?.let { totals.grandTotalAccounting },
            totals.rows.map { r ->
                DraftPreviewVatRow(
                    r.ratePercent,
                    r.base,
                    r.vat,
                    r.total,
                    rate?.let { r.baseAccounting },
                    rate?.let { r.vatAccounting },
                    rate?.let { r.totalAccounting },
                    r.discount,
                )
            },
            computed,
        )
    }

    // The lines of the body; without the property the lines of the saved invoice, which a save would leave.
    // On purpose (PRD I17) the preview does not report the refusals of a save, such as an inactive product. An id that
    // is not a line of the invoice, or that comes twice, is not unfinished input: it is refused as the save refuses it.
    private fun readLines(
        body: JsonNode,
        saved: Invoice?,
        maxLines: Int,
    ): List<Pair<UUID?, Patch>> {
        val given =
            body.get("lines") ?: return saved
                ?.lines
                ?.sortedBy { it.position }
                ?.map { it.id to values(it) }
                .orEmpty()
        if (given.isNull) return emptyList()
        if (!given.isArray) Refusals.invalid("lines")
        val sent = given.values().toList()
        WholeLines.requireCount(sent.size, maxLines)
        val problems = mutableListOf<ValidationItem>()
        val lines = mutableListOf<Pair<UUID?, Patch>>()
        val known =
            saved
                ?.lines
                ?.map { it.id }
                ?.toSet()
                .orEmpty()
        val ids = mutableListOf<Pair<UUID, Int>>()
        sent.forEachIndexed { index, line ->
            if (!line.isObject) {
                problems += Refusals.item(PlatformErrors.Items.INVALID, "lines/$index")
                return@forEachIndexed
            }
            val values = Patch.read(line, InvoiceService.LINE_PATCH_NAMES, numbers = InvoiceService.LINE_PATCH_NUMBERS)
            problems += WholeLines.under(index, values.problems)
            try {
                ID_NAMES.filter { !values.get(it).isNullOrEmpty() }.forEach { values.id(it) }
            } catch (refused: ValidationException) {
                problems += WholeLines.under(index, refused.items)
            }
            val sentId = line.get("id")?.takeIf { !it.isNull }
            val id = sentId?.let(WholeLines::lineId)
            if (sentId != null && (id == null || id !in known)) {
                problems += Refusals.item(PlatformErrors.Items.UNKNOWN_VALUE, "lines/$index/id")
            }
            id?.let { ids += it to index }
            lines += id to values
        }
        ids.groupBy { it.first }.values.filter { it.size > 1 }.flatten().forEach {
            problems += Refusals.item("Eolent.Validation.Duplicate", "lines/${it.second}/id")
        }
        if (problems.isNotEmpty()) throw ValidationException(problems.toList())
        return lines
    }

    // A stored line as a request would send it.
    private fun values(line: InvoiceLine): Patch {
        val node = JsonNodeFactory.instance.objectNode()
        node.put("quantity", line.quantity)
        node.put("unitPrice", line.unitPrice)
        if (line.unitPrice == null) node.put("lineTotal", line.lineTotal)
        node.put("taxRateId", line.taxRateId.toString())
        line.productId?.let { node.put("productId", it.toString()) }
        node.put("discountPercent", line.discountPercent)
        return Patch.read(node, InvoiceService.LINE_PATCH_NAMES, numbers = InvoiceService.LINE_PATCH_NUMBERS)
    }

    // One line priced as a save prices it (InvoiceDrafts.line and change): the price list first, then the price sent,
    // then a typed total.
    @Suppress("CyclomaticComplexMethod") // The conditions under which a save would store each value.
    private fun line(
        context: Invoice,
        saved: Invoice?,
        sent: Pair<UUID?, Patch>,
        hasCustomer: Boolean,
    ): DraftPreviewLine {
        val values = sent.second
        val kept = saved?.lines?.singleOrNull { it.id == sent.first }

        fun id(name: String): UUID? = if (values.get(name).isNullOrEmpty()) null else values.id(name)

        val product = id("productId")
        var unitPrice = values.number("unitPrice")
        val typed = values.number("lineTotal")
        val quantity = values.number("quantity") ?: BigDecimal.ONE
        val discount = values.number("discountPercent") ?: BigDecimal.ZERO

        val percent =
            id("taxRateId")?.let { rateId ->
                if (kept != null && rateId == kept.taxRateId && context.taxPointDate == saved.taxPointDate) {
                    kept.taxRatePercent
                } else {
                    rates.find(rateId)?.ratePercent
                }
            }

        val agreed =
            kept != null && kept.agreedPrice && unitPrice != null && kept.unitPrice?.compareTo(unitPrice) == 0 &&
                product == kept.productId
        if (!agreed && hasCustomer && InvoicingRules.isCurrency(context.currency)) {
            unitPrice = drafts.price(context, product, false)?.unitPrice ?: unitPrice
        }

        val valid =
            quantity.signum() != 0 && quantity.abs() <= AmountLimits.QUANTITY &&
                InvoicingRules.decimals(quantity, QUANTITY_DECIMALS) && InvoicingRules.isDiscount(discount)
        val price = unitPrice
        var total: BigDecimal? = null
        if (valid && price != null) {
            if (isAmount(price)) total = InvoiceCalculator.lineTotal(quantity, price, discount)
        } else if (valid && discount.signum() == 0 && typed != null && InvoicingRules.decimals(typed, Rounding.DECIMALS)) {
            total = typed
        }
        total = total?.takeIf { AmountLimits.holds(it) }

        val takenOff =
            total?.let { amount ->
                if (price == null) BigDecimal.ZERO else InvoiceCalculator.lineTotal(quantity, price).subtract(amount)
            }
        return DraftPreviewLine(price, percent, total, takenOff)
    }

    private companion object {
        const val QUANTITY_DECIMALS = 4
        val NAMES = listOf("sellerId", "customerCompanyId", "issueDate", "currency", "taxPointDate", "discountPercent", "conversionRate")
        val NUMBERS = listOf("discountPercent", "conversionRate")
        val ID_NAMES = listOf("taxRateId", "productId")
    }
}
