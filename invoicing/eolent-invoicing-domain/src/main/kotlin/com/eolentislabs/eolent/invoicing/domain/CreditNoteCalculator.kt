package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.util.UUID

/** Why a set of credit note lines cannot stand (PRD CN3, CN5). The names are the ones of the error codes. */
public enum class CreditProblem {
    None,

    /** A line names a line the invoice does not have. */
    LineNotOnInvoice,

    /** A line credits more of an invoice line than remains, or with the other sign than the invoice line's quantity. */
    LineExceeded,

    /** A line with a typed total is credited in part. */
    TypedLineOnlyWhole,

    /** A rate would be credited beyond what remains of the invoice's VAT row. */
    RateExceeded,

    /** More would be credited in all than the invoice charged: only on an invoice with a negative VAT row, from before PRD I3b. */
    TotalExceeded,
}

/**
 * What a credit note amounts to, as signed differences (PRD CN8): the total of every line in the order the lines were
 * given, the VAT rows and the totals, and the first rule the lines break. The figures of a set that breaks one are for
 * reading only.
 */
public data class CreditCalculation(
    val lineTotals: List<BigDecimal>,
    val totals: InvoiceTotals,
    val problem: CreditProblem,
)

/** What remains of a line of an invoice. */
public data class LineRest(
    val quantity: BigDecimal,
    val total: BigDecimal,
)

// The first problem found wins.
private fun first(
    found: CreditProblem,
    next: CreditProblem,
): CreditProblem = if (found == CreditProblem.None) next else found

/**
 * The arithmetic of a credit note (PRD CN3, CN5, CN6, CN8). Pure: it reads the invoice, the confirmed credit notes of that
 * invoice and the lines of the credit note, and reads no price, tax rate or conversion rate of today. An invoice credited
 * in full, at once or in parts, nets to exactly zero in every figure, in both currencies.
 */
public object CreditNoteCalculator {
    private class Remaining(
        val base: BigDecimal,
        val vat: BigDecimal,
        val baseAccounting: BigDecimal,
        val vatAccounting: BigDecimal,
    )

    private class Lines(
        val totals: List<BigDecimal>,
        val problem: CreditProblem,
    )

    /**
     * Computes a credit note's lines against what remains of the invoice. A line with [InvoiceLine.correctsLineId] gets its
     * total from its (signed, already negated) quantity; a line without one (by rate) keeps its total. [invoice] needs its
     * lines and VAT rows, and so does every one of [confirmed].
     */
    public fun calculate(
        invoice: Invoice,
        confirmed: Collection<Invoice>,
        lines: List<InvoiceLine>,
    ): CreditCalculation {
        val computed = lineTotals(invoice, confirmed, lines)
        var problem = computed.problem

        val remaining = leftOfRates(invoice, confirmed)
        val rate = invoice.conversionRate
        val byRate = sortedMapOf<BigDecimal, BigDecimal>()
        val byLine = sortedMapOf<BigDecimal, BigDecimal>()
        lines.forEachIndexed { index, line ->
            byRate.merge(line.taxRatePercent, computed.totals[index], BigDecimal::add)
            if (line.correctsLineId != null) byLine.merge(line.taxRatePercent, computed.totals[index], BigDecimal::add)
        }
        val earlier = sortedMapOf<BigDecimal, BigDecimal>()
        confirmed
            .flatMap { it.lines }
            .filter { it.correctsLineId != null }
            .forEach { earlier.merge(it.taxRatePercent, it.lineTotal, BigDecimal::add) }
        val rows =
            byRate.map { (percent, sum) ->
                // The document discount of the invoice is on what is credited by line, not on an amount credited by rate,
                // which is a base already (PRD DC5). It is rounded on everything credited by line so far, less what the
                // earlier credit notes took of it, so that parts add up to the discount of the invoice.
                val before = earlier[percent] ?: BigDecimal.ZERO
                val now = byLine[percent] ?: BigDecimal.ZERO
                val discount =
                    InvoiceCalculator
                        .discount(before.add(now), invoice.discountPercent)
                        .subtract(InvoiceCalculator.discount(before, invoice.discountPercent))
                val baseAmount = Rounding.money(sum).subtract(discount)
                val invoiced = invoice.vatRows.firstOrNull { it.ratePercent.compareTo(percent) == 0 }
                val rest = remaining[percent]
                val after = (rest?.base ?: BigDecimal.ZERO).add(baseAmount)
                val bound = invoiced?.base ?: BigDecimal.ZERO
                if (baseAmount.signum() != 0 && (after < bound.min(BigDecimal.ZERO) || after > bound.max(BigDecimal.ZERO))) {
                    problem = first(problem, CreditProblem.RateExceeded)
                }
                row(percent, baseAmount, after, rest, invoiced, rate).copy(discount = discount)
            }

        val zero = Rounding.money(BigDecimal.ZERO)
        val totalLines = rows.fold(zero) { a, r -> a.add(r.base) }
        // The credited total never exceeds the grand total (CN5). The limits of the rates give that, unless a row is negative:
        // then the other rates alone could credit more than was charged.
        if (invoice.vatRows.any { it.base.signum() < 0 }) {
            val net =
                (invoice.vatRows.map { it.total } + confirmed.flatMap { it.vatRows }.map { it.total } + rows.map { it.total })
                    .fold(zero, BigDecimal::add)
            if (net.signum() < 0) problem = first(problem, CreditProblem.TotalExceeded)
        }
        return CreditCalculation(
            computed.totals,
            InvoiceTotals(
                totalLines,
                rows,
                rows.fold(totalLines) { a, r -> a.add(r.vat) },
                rows.fold(zero) { a, r -> a.add(r.baseAccounting) },
                rows.fold(zero) { a, r -> a.add(r.totalAccounting) },
            ),
            problem,
        )
    }

    // The total of every line, and the first rule of the lines that is broken.
    private fun lineTotals(
        invoice: Invoice,
        confirmed: Collection<Invoice>,
        lines: List<InvoiceLine>,
    ): Lines {
        var problem = CreditProblem.None
        val original = invoice.lines.associateBy { it.id }
        val left = leftOfLines(invoice, confirmed).toMutableMap()
        val totals =
            lines.map { line ->
                val id = line.correctsLineId ?: return@map line.lineTotal
                val source = original[id]
                if (source == null) {
                    problem = first(problem, CreditProblem.LineNotOnInvoice)
                    return@map Rounding.money(BigDecimal.ZERO)
                }
                val rest = left.getValue(id)
                val quantity = line.quantity.negate()
                val whole = quantity.compareTo(rest.quantity) == 0
                if (!whole && (quantity.signum() != source.quantity.signum() || quantity.abs() > rest.quantity.abs())) {
                    problem = first(problem, CreditProblem.LineExceeded)
                } else if (whole && rest.quantity.signum() == 0 && source.quantity.signum() != 0) {
                    problem = first(problem, CreditProblem.LineExceeded)
                }
                val price = source.unitPrice
                if (price == null && !(quantity.compareTo(source.quantity) == 0 && rest.quantity.compareTo(source.quantity) == 0)) {
                    problem = first(problem, CreditProblem.TypedLineOnlyWhole)
                }
                // The last of a line takes exactly the rest of its total; a part takes quantity times price, never more than the rest.
                val amount =
                    if (whole ||
                        price == null
                    ) {
                        rest.total
                    } else {
                        within(InvoiceCalculator.lineTotal(quantity, price, source.discountPercent), rest.total)
                    }
                left[id] = LineRest(rest.quantity.subtract(quantity), rest.total.subtract(amount))
                amount.negate()
            }
        return Lines(totals, problem)
    }

    private fun row(
        percent: BigDecimal,
        baseAmount: BigDecimal,
        after: BigDecimal,
        rest: Remaining?,
        invoiced: InvoiceVatRow?,
        rate: BigDecimal,
    ): VatSummaryRow {
        val zero = BigDecimal.ZERO
        val vat: BigDecimal
        val baseAccounting: BigDecimal
        val vatAccounting: BigDecimal
        if (after.signum() == 0) {
            // The row that brings the base of the rate to zero takes exactly what remains, so that nothing of a rate is left over
            // by rounding.
            vat = Rounding.money((rest?.vat ?: zero).negate())
            baseAccounting = Rounding.money((rest?.baseAccounting ?: zero).negate())
            vatAccounting = Rounding.money((rest?.vatAccounting ?: zero).negate())
        } else {
            vat = keep(Rounding.money(baseAmount.multiply(percent).movePointLeft(2)), rest?.vat ?: zero, invoiced?.vat ?: zero)
            baseAccounting =
                keep(Rounding.money(baseAmount.multiply(rate)), rest?.baseAccounting ?: zero, invoiced?.baseAccounting ?: zero)
            vatAccounting = keep(Rounding.money(vat.multiply(rate)), rest?.vatAccounting ?: zero, invoiced?.vatAccounting ?: zero)
        }
        return VatSummaryRow(
            Rounding.money(percent),
            baseAmount,
            vat,
            baseAmount.add(vat),
            baseAccounting,
            vatAccounting,
            baseAccounting.add(vatAccounting),
        )
    }

    /**
     * The lines of a draft created without any (PRD CN3): everything that remains. These are the invoice's lines when nothing
     * was credited yet and they add up to its VAT rows, and otherwise one by-rate line per rate with what remains of it.
     * [line] makes each new, empty line.
     */
    public fun everything(
        invoice: Invoice,
        confirmed: Collection<Invoice>,
        line: () -> InvoiceLine,
    ): List<InvoiceLine> {
        if (confirmed.isEmpty() && addsUp(invoice)) {
            return invoice.lines.sortedBy { it.position }.mapIndexed { index, source ->
                byLine(line(), source, source.quantity, index + 1)
            }
        }
        return leftOfRates(invoice, confirmed)
            .filterValues { it.base.signum() != 0 }
            .entries
            .mapIndexed { index, (percent, rest) ->
                val narration = "${invoice.documentNumber.orEmpty()} (${percent.stripTrailingZeros().toPlainString()} %)"
                byRate(line(), invoice, percent, narration, rest.base, index + 1)
            }
    }

    /**
     * Makes [target] a line that credits [quantity] (with the sign of the invoice line's quantity) of [source], a line of the
     * invoice; its total is computed by [calculate].
     */
    public fun byLine(
        target: InvoiceLine,
        source: InvoiceLine,
        quantity: BigDecimal,
        position: Int,
    ): InvoiceLine {
        target.position = position
        target.correctsLineId = source.id
        target.productId = source.productId
        target.narration = source.narration
        target.quantity = quantity.negate()
        target.unitPrice = source.unitPrice
        target.discountPercent = source.discountPercent
        target.taxRateId = source.taxRateId
        target.taxRatePercent = source.taxRatePercent
        return target
    }

    /**
     * Makes [target] a line that credits an amount without VAT at a rate of the invoice: no price, the quantity -1. The tax
     * rate is that of a line of the invoice with this percent (a loaded invoice may have a VAT row without such a line: then
     * that of its first line; the percent is what counts).
     */
    @Suppress("LongParameterList") // The line, and what it says.
    public fun byRate(
        target: InvoiceLine,
        invoice: Invoice,
        ratePercent: BigDecimal,
        narration: String,
        amount: BigDecimal,
        position: Int,
    ): InvoiceLine {
        val ordered = invoice.lines.sortedBy { it.position }
        val source = ordered.firstOrNull { it.taxRatePercent.compareTo(ratePercent) == 0 } ?: ordered.firstOrNull()
        target.position = position
        target.narration = narration
        target.quantity = BigDecimal.ONE.negate()
        target.taxRateId = source?.taxRateId ?: UUID(0, 0)
        target.taxRatePercent = Rounding.money(ratePercent)
        target.lineTotal = Rounding.money(amount.negate())
        return target
    }

    /** What remains of each line of the invoice: the quantity and the total. */
    public fun leftOfLines(
        invoice: Invoice,
        confirmed: Collection<Invoice>,
    ): Map<UUID, LineRest> {
        val credited = confirmed.flatMap { it.lines }.groupBy { it.correctsLineId }
        return invoice.lines.associate { line ->
            val of = credited[line.id].orEmpty()
            line.id to
                LineRest(
                    of.fold(line.quantity) { a, c -> a.add(c.quantity) },
                    of.fold(line.lineTotal) { a, c -> a.add(c.lineTotal) },
                )
        }
    }

    // Sorted by rate; the map compares rates by value, so 21 and 21.00 are one.
    private fun leftOfRates(
        invoice: Invoice,
        confirmed: Collection<Invoice>,
    ): Map<BigDecimal, Remaining> {
        val result = sortedMapOf<BigDecimal, Remaining>()
        for (row in invoice.vatRows + confirmed.flatMap { it.vatRows }) {
            result.merge(row.ratePercent, Remaining(row.base, row.vat, row.baseAccounting, row.vatAccounting)) { a, b ->
                Remaining(
                    a.base.add(b.base),
                    a.vat.add(b.vat),
                    a.baseAccounting.add(b.baseAccounting),
                    a.vatAccounting.add(b.vatAccounting),
                )
            }
        }
        return result
    }

    private fun addsUp(invoice: Invoice): Boolean {
        val sums = sortedMapOf<BigDecimal, BigDecimal>()
        invoice.lines.forEach { sums.merge(it.taxRatePercent, it.lineTotal, BigDecimal::add) }
        return invoice.lines.isNotEmpty() &&
            sums.all { (percent, sum) ->
                val base = sum.subtract(InvoiceCalculator.discount(sum, invoice.discountPercent))
                invoice.vatRows.any { it.ratePercent.compareTo(percent) == 0 && it.base.compareTo(base) == 0 }
            } &&
            invoice.vatRows.all { it.ratePercent in sums || it.base.signum() == 0 }
    }

    // The amount, no larger than what is left and never of the other sign.
    private fun within(
        amount: BigDecimal,
        left: BigDecimal,
    ): BigDecimal =
        when {
            amount.signum() != left.signum() -> Rounding.money(BigDecimal.ZERO)
            amount.abs() > left.abs() -> left
            else -> amount
        }

    // A difference that keeps what remains between zero and the invoice's figure: never past zero, never above the row,
    // never turned round.
    private fun keep(
        difference: BigDecimal,
        remaining: BigDecimal,
        invoiced: BigDecimal,
    ): BigDecimal {
        val clamped = remaining.add(difference).coerceIn(invoiced.min(BigDecimal.ZERO), invoiced.max(BigDecimal.ZERO))
        val kept = clamped.subtract(remaining)
        return Rounding.money(if (kept.signum() == difference.signum()) kept else BigDecimal.ZERO)
    }
}
