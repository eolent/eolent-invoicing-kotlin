package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreateBankAccount
import com.eolentislabs.eolent.invoicing.application.CreateCreditNote
import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.application.CreditNoteLineRequest
import com.eolentislabs.eolent.invoicing.application.InstalmentRequest
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Schema
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

// An absent boolean is the empty value (false), not a null that a primitive refuses: AS_EMPTY on every optional flag.

/** The body that names a record (`invoicingUnitsCreate`, `invoicingCustomerGroupsCreate`). */
public data class NameBody(
    val name: String?,
)

/** The body of a rename (JSON Merge Patch). */
public data class NamePatchBody(
    val name: String? = null,
)

/** The body of `invoicingSellerBankAccountsCreate`. */
public data class CreateBankAccountBody(
    val name: String?,
    val iban: String?,
    val swift: String?,
    val accountNumber: String?,
    @get:JsonProperty("isDefault")
    @param:JsonProperty("isDefault")
    @param:JsonSetter(nulls = Nulls.AS_EMPTY)
    val isDefault: Boolean = false,
) {
    internal fun toRequest() = CreateBankAccount(name, iban, swift, accountNumber, isDefault)
}

/** The body of `invoicingSellersUpdate` (JSON Merge Patch). */
public data class SellerPatchBody(
    val defaultCurrency: String? = null,
    val accountingCurrency: String? = null,
    val defaultPaymentTermDays: Int? = null,
    val defaultPrintLanguage: String? = null,
    val defaultPaymentMethod: String? = null,
)

/** The body of `invoicingTaxRatesCreate`. */
public data class CreateTaxRateBody(
    val name: String?,
    val ratePercent: BigDecimal?,
    val validFrom: LocalDate? = null,
    val validTo: LocalDate? = null,
    @get:JsonProperty("isStandard")
    @param:JsonProperty("isStandard")
    @param:JsonSetter(nulls = Nulls.AS_EMPTY)
    val isStandard: Boolean = false,
) {
    internal fun toRequest() = CreateTaxRate(name, ratePercent, validFrom, validTo, isStandard)
}

/** The body of `invoicingTaxRatesUpdate` (JSON Merge Patch). */
public data class TaxRatePatchBody(
    val name: String? = null,
    val ratePercent: BigDecimal? = null,
    val validFrom: LocalDate? = null,
    val validTo: LocalDate? = null,
    @get:JsonProperty("isStandard")
    @param:JsonProperty("isStandard")
    val isStandard: Boolean? = null,
)

/** The body of `invoicingInvoicesCreate`. */
public data class CreateInvoiceBody(
    val sellerId: UUID?,
    val customerCompanyId: UUID?,
    val issueDate: LocalDate?,
    val currency: String? = null,
    val taxPointDate: LocalDate? = null,
    val dueDate: LocalDate? = null,
    val paymentTermDays: Int? = null,
    val printLanguage: String? = null,
    @get:JsonProperty("isReverseCharge")
    @param:JsonProperty("isReverseCharge")
    @param:JsonSetter(nulls = Nulls.AS_EMPTY)
    val isReverseCharge: Boolean = false,
    val bankAccountId: UUID? = null,
    val note: String? = null,
    val conversionRate: BigDecimal? = null,
    val paymentMethod: String? = null,
    @param:JsonSetter(nulls = Nulls.AS_EMPTY)
    val paidAtConfirmation: Boolean = false,
    val discountPercent: BigDecimal? = null,
    /**
     * The lines of the new draft, saved with it in one unit of work (PRD I16); none when absent. They are read on their
     * own, so that each refusal names its line.
     */
    @field:ArraySchema(schema = Schema(implementation = InvoiceLineBody::class))
    val lines: List<JsonNode?>? = null,
) {
    internal fun toRequest() =
        CreateInvoice(
            sellerId,
            customerCompanyId,
            issueDate,
            currency,
            taxPointDate,
            dueDate,
            paymentTermDays,
            printLanguage,
            isReverseCharge,
            bankAccountId,
            note,
            conversionRate,
            paymentMethod,
            paidAtConfirmation,
            discountPercent,
        )
}

/** The body of `invoicingInvoicesUpdate` (JSON Merge Patch): `null` clears the optional properties. */
public data class InvoicePatchBody(
    val customerCompanyId: UUID? = null,
    val currency: String? = null,
    val issueDate: LocalDate? = null,
    val taxPointDate: LocalDate? = null,
    val dueDate: LocalDate? = null,
    val paymentTermDays: Int? = null,
    val printLanguage: String? = null,
    @get:JsonProperty("isReverseCharge")
    @param:JsonProperty("isReverseCharge")
    val isReverseCharge: Boolean? = null,
    val bankAccountId: UUID? = null,
    val note: String? = null,
    val conversionRate: BigDecimal? = null,
    val paymentMethod: String? = null,
    val paidAtConfirmation: Boolean? = null,
    val discountPercent: BigDecimal? = null,
    /** The whole set of lines, in order; without the property the lines stay (PRD I16). */
    val lines: List<InvoiceLineBody>? = null,
)

/** A line of a draft as it is sent with its invoice (PRD I16), whole: with [id] that line, without it a new one. */
public data class InvoiceLineBody(
    val id: UUID?,
    val taxRateId: UUID?,
    val narration: String?,
    val quantity: BigDecimal? = null,
    val unitPrice: BigDecimal? = null,
    val lineTotal: BigDecimal? = null,
    val productId: UUID? = null,
    val discountPercent: BigDecimal? = null,
)

/** The body of a preview of unsaved input (PRD I17): the body of a create with the `id` of a saved invoice. */
public data class InvoicePreviewBody(
    val id: UUID?,
    val sellerId: UUID?,
    val customerCompanyId: UUID?,
    val issueDate: LocalDate?,
    val currency: String?,
    val taxPointDate: LocalDate?,
    val discountPercent: BigDecimal?,
    val conversionRate: BigDecimal?,
    val lines: List<InvoiceLineBody>?,
)

/** The body of `invoicingCreditNotesCreate`. */
public data class CreateCreditNoteBody(
    val taxPointDate: LocalDate?,
    val reason: String? = null,
    val note: String? = null,
    val issueDate: LocalDate? = null,
    val lines: List<CreditNoteLineRequest?>? = null,
) {
    internal fun toRequest() = CreateCreditNote(taxPointDate, reason, note, issueDate, lines)
}

/** The body of `invoicingCreditNotesUpdate` (JSON Merge Patch): `lines` replaces all lines. */
public data class CreditNotePatchBody(
    val issueDate: LocalDate? = null,
    val taxPointDate: LocalDate? = null,
    val reason: String? = null,
    val note: String? = null,
    val lines: List<CreditNoteLineRequest>? = null,
)

/** The body of `invoicingInvoiceLinesUpdate` (JSON Merge Patch). */
public data class LinePatchBody(
    val narration: String? = null,
    val quantity: BigDecimal? = null,
    val unitPrice: BigDecimal? = null,
    val lineTotal: BigDecimal? = null,
    val taxRateId: UUID? = null,
    val productId: UUID? = null,
    val discountPercent: BigDecimal? = null,
)

/** The body of `invoicingInvoiceInstalmentsSet`: two to sixty instalments with rising dates; empty removes them. */
public data class InstalmentsBody(
    val instalments: List<InstalmentRequest?>?,
)

/** The body of `invoicingProductsCreate`. */
public data class CreateProductBody(
    val name: String?,
    val sku: String?,
    val unitId: UUID?,
)

/** The body of `invoicingProductsUpdate` (JSON Merge Patch). */
public data class ProductPatchBody(
    val name: String? = null,
    val sku: String? = null,
    val unitId: UUID? = null,
)

/** The body of `invoicingPriceListsCreate`. */
public data class CreatePriceListBody(
    val name: String?,
    val customerGroupId: UUID?,
    val validFrom: LocalDate?,
    val validTo: LocalDate?,
)

/** The body of `invoicingPriceListsUpdate` (JSON Merge Patch). */
public data class PriceListPatchBody(
    val name: String? = null,
    val customerGroupId: UUID? = null,
    val validFrom: LocalDate? = null,
    val validTo: LocalDate? = null,
)

/** The body of `invoicingProductPricesCreate`. */
public data class CreatePriceBody(
    val productId: UUID?,
    val currency: String?,
    val unitPrice: BigDecimal?,
)

/** The body of `invoicingProductPricesUpdate` (JSON Merge Patch). */
public data class PricePatchBody(
    val unitPrice: BigDecimal? = null,
    val currency: String? = null,
)

/** The body of `invoicingCustomerSettingsPut`. */
public data class SettingsBody(
    val customerGroupId: UUID?,
    val invoicingEmail: String?,
    val paymentTermDays: Int?,
    val creditLimit: BigDecimal?,
    val creditCurrency: String?,
)
