package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal

/** The arithmetic of an invoice (PRD I2, I3): one rule, half away from zero, VAT per rate group and never per line. */
public object InvoiceCalculator {
    private val hundred = BigDecimal(100)

    /** Quantity times the unit price less the line discount in percent, rounded once (PRD I2, DC1). */
    public fun lineTotal(
        quantity: BigDecimal,
        unitPrice: BigDecimal,
        discountPercent: BigDecimal = BigDecimal.ZERO,
    ): BigDecimal = Rounding.money(quantity.multiply(unitPrice).multiply(hundred.subtract(discountPercent)).movePointLeft(2))

    /** The document discount of one rate (PRD DC2): the sum of the line totals of the rate times the percent, rounded. */
    public fun discount(
        sum: BigDecimal,
        discountPercent: BigDecimal,
    ): BigDecimal = Rounding.money(sum.multiply(discountPercent).movePointLeft(2))

    /** [lines] are pairs of a line total and the rate percent of the line; [conversionRate] is greater than zero. */
    public fun calculate(
        lines: Iterable<Pair<BigDecimal, BigDecimal>>,
        conversionRate: BigDecimal,
        discountPercent: BigDecimal = BigDecimal.ZERO,
    ): InvoiceTotals {
        require(conversionRate.signum() > 0) { "The conversion rate must be greater than zero." }
        val rows =
            lines
                .groupBy({ it.second.stripTrailingZeros() }, { it.first })
                .toSortedMap()
                .map { (rate, totals) ->
                    val sum = Rounding.money(totals.fold(BigDecimal.ZERO, BigDecimal::add))
                    val discount = discount(sum, discountPercent)
                    val base = sum.subtract(discount)
                    val vat = Rounding.money(base.multiply(rate).divide(hundred))
                    val baseAccounting = Rounding.money(base.multiply(conversionRate))
                    val vatAccounting = Rounding.money(vat.multiply(conversionRate))
                    VatSummaryRow(
                        Rounding.money(rate),
                        base,
                        vat,
                        base.add(vat),
                        baseAccounting,
                        vatAccounting,
                        baseAccounting.add(vatAccounting),
                        discount,
                    )
                }

        fun sum(selector: (VatSummaryRow) -> BigDecimal) = rows.fold(Rounding.money(BigDecimal.ZERO)) { a, r -> a.add(selector(r)) }
        val totalLines = sum { it.base }
        return InvoiceTotals(totalLines, rows, totalLines.add(sum { it.vat }), sum { it.baseAccounting }, sum { it.totalAccounting })
    }
}
