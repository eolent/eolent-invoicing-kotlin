package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal

/** The arithmetic of an invoice (PRD I2, I3): one rule, half away from zero, VAT per rate group and never per line. */
public object InvoiceCalculator {
    private val hundred = BigDecimal(100)

    public fun lineTotal(
        quantity: BigDecimal,
        unitPrice: BigDecimal,
    ): BigDecimal = Rounding.money(quantity.multiply(unitPrice))

    /** [lines] are pairs of a line total and the rate percent of the line; [conversionRate] is greater than zero. */
    public fun calculate(
        lines: Iterable<Pair<BigDecimal, BigDecimal>>,
        conversionRate: BigDecimal,
    ): InvoiceTotals {
        require(conversionRate.signum() > 0) { "The conversion rate must be greater than zero." }
        val rows =
            lines
                .groupBy({ it.second.stripTrailingZeros() }, { it.first })
                .toSortedMap()
                .map { (rate, totals) ->
                    val base = Rounding.money(totals.fold(BigDecimal.ZERO, BigDecimal::add))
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
                    )
                }

        fun sum(selector: (VatSummaryRow) -> BigDecimal) = rows.fold(Rounding.money(BigDecimal.ZERO)) { a, r -> a.add(selector(r)) }
        val totalLines = sum { it.base }
        return InvoiceTotals(totalLines, rows, totalLines.add(sum { it.vat }), sum { it.baseAccounting }, sum { it.totalAccounting })
    }
}
