package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

public data class CreateSeller(
    val companyId: UUID?,
    val defaultCurrency: String?,
    val accountingCurrency: String? = null,
    val defaultPaymentTermDays: Int? = null,
    val defaultPrintLanguage: String? = null,
    val defaultPaymentMethod: String? = null,
)

public data class CreateBankAccount(
    val name: String?,
    val iban: String?,
    val swift: String?,
    val accountNumber: String?,
    val isDefault: Boolean = false,
)

public data class CreateSeries(
    val format: String?,
    val firstCounter: Long?,
    /** What the series numbers: `invoice` (when null) or `creditNote`. */
    val documentType: String? = null,
)

public data class CreateTaxRate(
    val name: String?,
    val ratePercent: BigDecimal?,
    val validFrom: LocalDate? = null,
    val validTo: LocalDate? = null,
    val isStandard: Boolean = false,
)

public data class CreateInvoice(
    val sellerId: UUID?,
    val customerCompanyId: UUID?,
    val issueDate: LocalDate?,
    val currency: String? = null,
    val taxPointDate: LocalDate? = null,
    val dueDate: LocalDate? = null,
    val paymentTermDays: Int? = null,
    val printLanguage: String? = null,
    val isReverseCharge: Boolean = false,
    val bankAccountId: UUID? = null,
    val note: String? = null,
    val conversionRate: BigDecimal? = null,
    val paymentMethod: String? = null,
    val paidAtConfirmation: Boolean = false,
    /** The document discount, 0 to 100 percent with at most two decimals (PRD DC2). */
    val discountPercent: BigDecimal? = null,
)

public data class CreateLine(
    val taxRateId: UUID?,
    val narration: String?,
    val quantity: BigDecimal? = null,
    val unitPrice: BigDecimal? = null,
    val lineTotal: BigDecimal? = null,
    val productId: UUID? = null,
    /** The line discount, 0 to 100 percent with at most two decimals; only on a line with a unit price (PRD DC1). */
    val discountPercent: BigDecimal? = null,
)

/** What invoicing keeps about the paying of a customer (PRD CL1, CL2); null for none. */
public data class CustomerTerms(
    val paymentTermDays: Int? = null,
    val creditLimit: BigDecimal? = null,
    /** The currency of the limit; set together with it. */
    val creditCurrency: String? = null,
)

/** A new draft credit note for an invoice (PRD CN1). The totals and the number are not the client's. */
public data class CreateCreditNote(
    /** The day the reason for the correction arose; required, never defaulted. */
    val taxPointDate: LocalDate?,
    /** Why the invoice is corrected; required to confirm. */
    val reason: String? = null,
    val note: String? = null,
    /** Not before the invoice's; today when null. */
    val issueDate: LocalDate? = null,
    /** What is credited; everything that remains when null or empty. */
    val lines: List<CreditNoteLineRequest?>? = null,
)

/**
 * One line of a credit note as a client gives it (PRD CN3), in one of two forms. By line: [invoiceLineId] and, for a part,
 * [quantity]. By rate: [ratePercent], [narration] and [amount].
 */
public data class CreditNoteLineRequest(
    val invoiceLineId: UUID? = null,
    /** With the sign of the invoice line's quantity; the whole remaining quantity when null. */
    val quantity: BigDecimal? = null,
    /** A rate the invoice has a VAT row for. */
    val ratePercent: BigDecimal? = null,
    val narration: String? = null,
    /** The amount without VAT, positive. */
    val amount: BigDecimal? = null,
)

/** Rules shared by the requests. */
public object InvoicingRules {
    private val currencyCode = Regex("^[A-Z]{3}$")

    public fun isCurrency(code: String?): Boolean = code != null && currencyCode.matches(code)

    public fun lastDayOfPreviousMonth(date: LocalDate): LocalDate = date.withDayOfMonth(1).minusDays(1)

    internal fun decimals(
        value: BigDecimal,
        places: Int,
    ): Boolean = value.stripTrailingZeros().scale() <= places

    /** Whether a discount is 0 to 100 percent with at most two decimals (PRD DC1, DC2). */
    public fun isDiscount(percent: BigDecimal): Boolean = percent.signum() >= 0 && percent <= BigDecimal(100) && decimals(percent, 2)
}

private const val MAX_TERM_DAYS = 3650
private const val MAX_CONVERSION_DECIMALS = 6

internal fun CreateSeller.validate() {
    val v = Violations()
    v.required("companyId", companyId)
    v.check("defaultCurrency", InvoicingRules.isCurrency(defaultCurrency))
    v.check("accountingCurrency", accountingCurrency == null || InvoicingRules.isCurrency(accountingCurrency))
    v.check("defaultPaymentTermDays", defaultPaymentTermDays == null || defaultPaymentTermDays in 0..MAX_TERM_DAYS)
    v.tooLong("defaultPrintLanguage", defaultPrintLanguage, 10)
    v.check("defaultPaymentMethod", defaultPaymentMethod == null || PaymentMethods.isValid(defaultPaymentMethod))
    v.throwIfAny()
}

internal fun CreateBankAccount.validate() {
    val v = Violations()
    v.required("name", name)
    v.tooLong("name", name, 100)
    v.tooLong("iban", iban, 34)
    v.tooLong("swift", swift, 11)
    v.tooLong("accountNumber", accountNumber, 50)
    v.check("iban", !iban.isNullOrBlank() || !accountNumber.isNullOrBlank())
    v.throwIfAny()
}

internal fun CreateSeries.validate() {
    val v = Violations()
    v.check("format", NumberFormat.isValid(format))
    if (v.required("firstCounter", firstCounter)) v.check("firstCounter", firstCounter!! >= 1)
    v.check("documentType", documentType == null || documentType == DocumentTypes.INVOICE || documentType == DocumentTypes.CREDIT_NOTE)
    v.throwIfAny()
}

internal fun CreateInvoice.validate() {
    val v = Violations()
    v.required("sellerId", sellerId)
    v.required("customerCompanyId", customerCompanyId)
    v.required("issueDate", issueDate)
    v.check("currency", currency == null || InvoicingRules.isCurrency(currency))
    v.check("paymentTermDays", paymentTermDays == null || paymentTermDays in 0..MAX_TERM_DAYS)
    v.tooLong("printLanguage", printLanguage, 10)
    v.tooLong("note", note, 2000)
    v.check("discountPercent", discountPercent == null || InvoicingRules.isDiscount(discountPercent))
    v.check("paymentMethod", paymentMethod == null || PaymentMethods.isValid(paymentMethod))
    v.check(
        "conversionRate",
        conversionRate == null || (
            conversionRate.signum() > 0 &&
                conversionRate <= AmountLimits.CONVERSION_RATE &&
                InvoicingRules.decimals(conversionRate, MAX_CONVERSION_DECIMALS)
        ),
    )
    v.throwIfAny()
}

internal fun CustomerTerms.validate() {
    val v = Violations()
    v.check("paymentTermDays", paymentTermDays == null || paymentTermDays in 0..MAX_TERM_DAYS)
    v.check(
        "creditLimit",
        creditLimit == null ||
            (creditLimit.signum() >= 0 && creditLimit <= AmountLimits.AMOUNT && InvoicingRules.decimals(creditLimit, 2)),
    )
    v.check("creditCurrency", creditCurrency == null || InvoicingRules.isCurrency(creditCurrency))
    v.throwIfAny()
    // A limit is an amount in a currency: both or neither.
    if ((creditLimit == null) != (creditCurrency == null)) {
        Refusals.required(if (creditLimit == null) "creditLimit" else "creditCurrency")
    }
}

internal fun CreateLine.validate() {
    val v = Violations()
    v.required("taxRateId", taxRateId)
    if (v.required("narration", narration)) v.tooLong("narration", narration, 1000)
    v.check("quantity", quantity == null || (quantity.signum() != 0 && isQuantity(quantity)))
    v.check("unitPrice", unitPrice == null || isAmount(unitPrice))
    v.check("discountPercent", discountPercent == null || InvoicingRules.isDiscount(discountPercent))
    v.check("lineTotal", lineTotal == null || isAmount(lineTotal))
    v.throwIfAny()
}

internal const val MAX_REASON = 1000
internal const val MAX_CREDIT_NOTE_NOTE = 2000
private const val MAX_QUANTITY_DECIMALS = 4

// At most two decimals and not larger than the column holds; the same for a quantity with four.
internal fun isAmount(value: BigDecimal): Boolean = AmountLimits.holds(value) && InvoicingRules.decimals(value, 2)

internal fun isQuantity(value: BigDecimal): Boolean =
    value.abs() <= AmountLimits.QUANTITY && InvoicingRules.decimals(value, MAX_QUANTITY_DECIMALS)

internal fun CreateCreditNote.validate() {
    val v = Violations()
    v.required("taxPointDate", taxPointDate)
    v.tooLong("reason", reason, MAX_REASON)
    v.tooLong("note", note, MAX_CREDIT_NOTE_NOTE)
    lines?.forEachIndexed { index, line ->
        if (v.required("lines/$index", line)) line!!.validate(v, "lines/$index/")
    }
    v.throwIfAny()
}

/** By line or by rate, never both (PRD CN3). */
internal fun CreditNoteLineRequest.validate(
    v: Violations,
    at: String,
) {
    if (invoiceLineId != null) {
        v.check(
            "${at}quantity",
            quantity == null || (quantity.signum() != 0 && isQuantity(quantity)),
        )
        v.check("${at}ratePercent", ratePercent == null)
        v.check("${at}narration", narration == null)
        v.check("${at}amount", amount == null)
    } else {
        v.check("${at}quantity", quantity == null)
        v.required("${at}ratePercent", ratePercent)
        if (v.required("${at}narration", narration)) v.tooLong("${at}narration", narration, MAX_REASON)
        if (v.required("${at}amount", amount)) {
            v.check("${at}amount", amount!!.signum() > 0 && isAmount(amount))
        }
    }
}

/** The values of a tax rate being created or changed, checked together (PRD T1). */
internal class TaxRateDraft(
    var name: String?,
    var ratePercent: BigDecimal?,
    var validFrom: LocalDate?,
    var validTo: LocalDate?,
    var isStandard: Boolean,
) {
    fun validate() {
        val v = Violations()
        if (v.required("name", name)) v.tooLong("name", name!!.trim(), 100)
        if (v.required("ratePercent", ratePercent)) {
            val rate = ratePercent!!
            v.check("ratePercent", rate.signum() >= 0 && rate <= BigDecimal(100) && InvoicingRules.decimals(rate, 2))
        }
        v.check("validTo", validTo == null || validFrom == null || !validTo!!.isBefore(validFrom!!))
        v.throwIfAny()
    }

    fun applyTo(rate: TaxRate) {
        rate.name = name!!.trim()
        rate.ratePercent = ratePercent!!
        rate.validFrom = validFrom
        rate.validTo = validTo
        rate.isStandard = isStandard
    }

    companion object {
        val PATCH_NAMES = listOf("name", "ratePercent", "validFrom", "validTo", "isStandard")
        val PATCH_BOOLEANS = listOf("isStandard")
        val PATCH_NUMBERS = listOf("ratePercent")

        fun from(request: CreateTaxRate) =
            TaxRateDraft(request.name, request.ratePercent, request.validFrom, request.validTo, request.isStandard)

        fun from(
            rate: TaxRate,
            patch: Patch,
        ) = TaxRateDraft(
            patch.apply("name", rate.name),
            if (patch.has("ratePercent")) patch.number("ratePercent") else rate.ratePercent,
            if (patch.has("validFrom")) patch.date("validFrom") else rate.validFrom,
            if (patch.has("validTo")) patch.date("validTo") else rate.validTo,
            patch.flag("isStandard", rate.isStandard),
        )
    }
}
