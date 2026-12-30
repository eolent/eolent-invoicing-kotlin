package com.eolentislabs.eolent.invoicing.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/** The payment states (PRD I15); the values of the contracts, which the domain does not reference. */
public object PaymentStates {
    public const val UNPAID: String = "unpaid"
    public const val PARTLY_PAID: String = "partlyPaid"
    public const val PAID: String = "paid"

    /** Not a stored value: the list filter for a confirmed invoice without a state (PRD L1). */
    public const val UNKNOWN: String = "unknown"
}

public object InvoiceStatuses {
    public const val DRAFT: String = "draft"
    public const val CONFIRMED: String = "confirmed"
}

public object DocumentTypes {
    public const val INVOICE: String = "invoice"
    public const val CREDIT_NOTE: String = "creditNote"
}

public object MasterStatuses {
    public const val ACTIVE: String = "active"
    public const val DEACTIVATED: String = "deactivated"
}

public object SeriesStatuses {
    public const val ACTIVE: String = "active"
    public const val RETIRED: String = "retired"
}

public object SnapshotSources {
    public const val CONFIRMATION: String = "confirmation"
    public const val MIGRATION: String = "migration"
}

/** The one rounding rule of the module (PRD decision 1): half away from zero, on the decimals of the currency. */
public object Rounding {
    public const val DECIMALS: Int = 2

    public fun money(amount: BigDecimal): BigDecimal = amount.setScale(DECIMALS, RoundingMode.HALF_UP)
}

/** The largest values the columns hold (PRD design decision 2). A larger one is refused, not left to fail in the database. */
public object AmountLimits {
    /** The largest price or amount of money, in either direction. */
    public val AMOUNT: BigDecimal = BigDecimal("999999999999.99")

    /** The largest quantity, in either direction. */
    public val QUANTITY: BigDecimal = BigDecimal("9999999999.9999")

    /** The largest conversion rate. */
    public val CONVERSION_RATE: BigDecimal = BigDecimal("999999999999.999999")

    /** The largest VAT rate in percent that a stored line or VAT row holds, in either direction. */
    public val RATE_PERCENT: BigDecimal = BigDecimal("999.99")

    /** Whether an amount is not too large. */
    public fun holds(amount: BigDecimal): Boolean = amount.abs() <= AMOUNT

    /**
     * Whether the totals of an invoice about to be confirmed are not too large. No rate is below zero then, so the grand
     * totals are at least as large as every other total but the discounts.
     */
    public fun holds(totals: InvoiceTotals): Boolean =
        holds(totals.grandTotal) && holds(totals.grandTotalAccounting) && totals.rows.all { holds(it.discount) }
}

/** The payment methods of an invoice (PRD I13). */
public object PaymentMethods {
    public const val BANK_TRANSFER: String = "bankTransfer"
    public const val QR_PAYMENT: String = "qrPayment"
    public const val CASH: String = "cash"
    public const val CARD: String = "card"
    public const val CASH_ON_DELIVERY: String = "cashOnDelivery"
    public const val VOUCHER: String = "voucher"
    public const val CHEQUE: String = "cheque"
    public const val VIRTUAL_ASSET: String = "virtualAsset"
    public const val OFFSET: String = "offset"
    public const val OTHER: String = "other"

    private val all =
        setOf(BANK_TRANSFER, QR_PAYMENT, CASH, CARD, CASH_ON_DELIVERY, VOUCHER, CHEQUE, VIRTUAL_ASSET, OFFSET, OTHER)

    public fun isValid(method: String?): Boolean = method != null && method in all

    /** PRD I14: only a payment made in personal contact can be paid at the moment of confirmation. */
    public fun canBePaidAtConfirmation(method: String): Boolean = method == CASH || method == CARD || method == QR_PAYMENT
}

/** The format of a document number (PRD N1): exactly one `{counter:0000}`, optionally `{yyyy}`, and fixed text. */
public object NumberFormat {
    public const val MAX_LENGTH: Int = 100
    private val counterToken = Regex("""\{counter:(0{1,12})}""")

    public fun isValid(format: String?): Boolean {
        if (format.isNullOrBlank() || format.length > MAX_LENGTH || counterToken.findAll(format).count() != 1) return false
        val rest = counterToken.replace(format, "").replace("{yyyy}", "")
        return '{' !in rest && '}' !in rest
    }

    public fun restartsEveryYear(format: String): Boolean = format.contains("{yyyy}")

    /** The number for [counter]; the counter is padded to the zeros of the token and `{yyyy}` is the year with four digits. */
    public fun render(
        format: String,
        year: Int,
        counter: Long,
    ): String {
        require(isValid(format)) { "The number format is not valid." }
        val padded =
            counterToken.replace(format) { match ->
                counter.toString().padStart(match.groupValues[1].length, '0')
            }
        return padded.replace("{yyyy}", year.toString().padStart(4, '0'))
    }

    /** The key of the platform's sequence for a series and a year (ERD, NumberSeries). */
    public fun sequenceKey(
        sellerId: UUID,
        seriesId: UUID,
        format: String,
        year: Int,
        documentType: String = DocumentTypes.INVOICE,
    ): String {
        val prefix = if (documentType == DocumentTypes.CREDIT_NOTE) "invoicing.credit-note" else "invoicing.invoice"
        return "$prefix:$sellerId:$seriesId:" + if (restartsEveryYear(format)) year.toString().padStart(4, '0') else "0000"
    }
}

/** One row of the VAT summary of an invoice (PRD I3), in the invoice currency and in the accounting currency. */
public data class VatSummaryRow(
    val ratePercent: BigDecimal,
    val base: BigDecimal,
    val vat: BigDecimal,
    val total: BigDecimal,
    val baseAccounting: BigDecimal,
    val vatAccounting: BigDecimal,
    val totalAccounting: BigDecimal,
    /** The document discount of the rate (PRD DC2): the base plus this is the sum of the line totals. */
    val discount: BigDecimal = Rounding.money(BigDecimal.ZERO),
)

public data class InvoiceTotals(
    val totalLines: BigDecimal,
    val rows: List<VatSummaryRow>,
    val grandTotal: BigDecimal,
    val totalLinesAccounting: BigDecimal,
    val grandTotalAccounting: BigDecimal,
)

/** The first counter a series may use after legacy numbers (PRD N4). */
public object LegacyNumbers {
    public fun firstFreeCounter(
        format: String,
        year: Int,
        legacyNumbers: Iterable<String>,
    ): Long {
        require(NumberFormat.isValid(format)) { "The number format is not valid." }
        val counter = Regex("""\{counter:(0+)}""").find(format)!!
        val width = counter.groupValues[1].length
        val year4 = year.toString().padStart(4, '0')
        val before = Regex.escape(format.substring(0, counter.range.first).replace("{yyyy}", year4))
        val after = Regex.escape(format.substring(counter.range.last + 1).replace("{yyyy}", year4))
        val shape = Regex("^$before(\\d{$width,18})$after$")
        var highest = 0L
        for (number in legacyNumbers) {
            val value =
                shape
                    .matchEntire(number)
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull()
            if (value != null && value > highest) highest = value
        }
        return highest + 1
    }
}
