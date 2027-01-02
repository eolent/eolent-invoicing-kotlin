package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.MasterStatuses
import com.eolentislabs.eolent.invoicing.domain.MeasurementUnit
import com.eolentislabs.eolent.invoicing.domain.NumberFormat
import com.eolentislabs.eolent.invoicing.domain.NumberSeries
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.Product
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.SellerBankAccount
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import java.time.Clock
import java.time.Instant
import java.util.UUID

private const val MAX_UNIT_NAME = 100
private const val MAX_PRODUCT_NAME = 255
private const val MAX_SKU = 100

/**
 * The loading operations of the module's master data (hub `spec/load.md` section 5): sellers, tax rates, units and
 * products of an old system are written as they are. A rule that the database does not enforce is marked instead of
 * refused. They run only inside a load.
 */
public class InvoicingMasterLoading(
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val catalog: CatalogStore,
    private val companies: CompanyLookup,
    private val ids: IdGenerator,
    private val unit: UnitOfWork,
    private val clock: Clock,
) {
    /** Loads a seller with its number series and its bank account. */
    public fun createSeller(
        request: LoadSeller,
        legacyId: String,
        mark: LoadMarker,
    ): UUID {
        requireLoad(legacyId)
        return InvoicingTransactions.run(unit) {
            val id = ids.next()
            val create =
                CreateSeller(
                    request.companyId,
                    request.defaultCurrency,
                    request.accountingCurrency,
                    request.defaultPaymentTermDays,
                    request.defaultPrintLanguage,
                    request.defaultPaymentMethod,
                )
            create.validate()
            val company =
                companies.get(create.companyId!!) ?: Refusals.refuse("Invoicing.Seller.CompanyNotFound", "companyId")
            if (sellers.findByCompany(company.id) != null) Refusals.refuse("Invoicing.Seller.AlreadyRegistered", "companyId")
            val now = clock.instant()
            val created = request.createdAt ?: now
            val seller = Seller(id, created)
            seller.companyId = company.id
            seller.defaultCurrency = create.defaultCurrency!!
            seller.accountingCurrency = create.accountingCurrency ?: create.defaultCurrency
            seller.defaultPaymentTermDays = create.defaultPaymentTermDays ?: 0
            seller.defaultPrintLanguage = create.defaultPrintLanguage
            seller.defaultPaymentMethod = create.defaultPaymentMethod ?: PaymentMethods.BANK_TRANSFER
            seller.status = status(request.deactivated)
            seller.legacyId = legacyId
            seller.version = newVersion()
            seller.updatedAt = now
            addSeries(seller, request.invoiceNumberFormat, DocumentTypes.INVOICE, "invoiceNumberFormat", created)
            addSeries(seller, request.creditNoteNumberFormat, DocumentTypes.CREDIT_NOTE, "creditNoteNumberFormat", created)
            addBankAccount(seller, request, created)
            sellers.add(seller)
            if (company.status != "active") mark("Invoicing.Seller.CompanyNotActive", "companyId")
            id
        }
    }

    /** Loads a tax rate. */
    public fun createTaxRate(
        request: LoadTaxRate,
        legacyId: String,
    ): UUID {
        requireLoad(legacyId)
        return InvoicingTransactions.run(unit) {
            val id = ids.next()
            val draft =
                TaxRateDraft(
                    request.name,
                    request.ratePercent,
                    request.validFrom,
                    request.validTo,
                    request.isStandard == true,
                )
            draft.validate()
            val now = clock.instant()
            val rate = TaxRate(id, request.createdAt ?: now)
            draft.applyTo(rate)
            rate.status = status(request.deactivated)
            rate.legacyId = legacyId
            rate.version = newVersion()
            rate.updatedAt = now
            if (rates.findByName(rate.name) != null) Refusals.refuse("Invoicing.TaxRate.NameExists", "name")
            rates.add(rate)
            id
        }
    }

    /** Loads a unit of measurement. */
    public fun createUnit(
        request: LoadUnit,
        legacyId: String,
    ): UUID {
        requireLoad(legacyId)
        return InvoicingTransactions.run(unit) {
            val name = storedText(request.name, MAX_UNIT_NAME, "name") ?: missing("name")
            if (catalog.findUnitByName(name) != null) Refusals.refuse("Invoicing.Unit.NameExists", "name")
            val now = clock.instant()
            val added = MeasurementUnit(ids.next(), request.createdAt ?: now)
            added.name = name
            added.status = status(request.deactivated)
            added.legacyId = legacyId
            added.version = newVersion()
            added.updatedAt = now
            catalog.add(added)
            added.id
        }
    }

    /** Loads a product. */
    public fun createProduct(
        request: LoadProduct,
        legacyId: String,
        mark: LoadMarker,
    ): UUID {
        requireLoad(legacyId)
        return InvoicingTransactions.run(unit) {
            val name = storedText(request.name, MAX_PRODUCT_NAME, "name") ?: missing("name")
            val sku = storedText(request.sku, MAX_SKU, "sku")
            val unitId = request.unitId ?: missing("unitId")
            val measure = catalog.findUnit(unitId) ?: Refusals.refuse("Invoicing.Legacy.UnitNotLoaded", "unitId")
            if (sku != null && catalog.findProductBySku(sku) != null) Refusals.refuse("Invoicing.Product.SkuExists", "sku")
            val now = clock.instant()
            val product = Product(ids.next(), request.createdAt ?: now)
            product.name = name
            product.sku = sku
            product.unitId = measure.id
            product.status = status(request.deactivated)
            product.legacyId = legacyId
            product.version = newVersion()
            product.updatedAt = now
            catalog.add(product)
            if (product.isActive && !measure.isActive) mark("Invoicing.Product.UnitNotActive", "unitId")
            product.id
        }
    }

    private fun status(deactivated: Boolean?) = if (deactivated == true) MasterStatuses.DEACTIVATED else MasterStatuses.ACTIVE

    private fun addBankAccount(
        seller: Seller,
        request: LoadSeller,
        created: Instant,
    ) {
        if (listOfNotNull(request.bankAccountName, request.iban, request.accountNumber, request.swift).isEmpty()) return
        val bank =
            CreateBankAccount(
                request.bankAccountName ?: request.iban ?: request.accountNumber ?: request.swift,
                request.iban,
                request.swift,
                request.accountNumber,
                true,
            )
        bank.validate()
        val account = SellerBankAccount(ids.next(), seller.id, created)
        account.name = bank.name!!.trim()
        account.iban =
            bank.iban
                ?.takeIf { it.isNotBlank() }
                ?.replace(" ", "")
                ?.uppercase()
        account.swift =
            bank.swift
                ?.takeIf { it.isNotBlank() }
                ?.trim()
                ?.uppercase()
        account.accountNumber = bank.accountNumber?.takeIf { it.isNotBlank() }?.trim()
        account.setDefault(true)
        seller.bankAccounts.add(account)
    }

    private fun addSeries(
        seller: Seller,
        format: String?,
        documentType: String,
        field: String,
        created: Instant,
    ) {
        if (format.isNullOrBlank()) return
        if (!NumberFormat.isValid(format)) Refusals.invalid(field)
        if (seller.series.any { it.format == format }) Refusals.refuse("Invoicing.Series.FormatUsed", field)
        val series = NumberSeries(ids.next(), seller.id, created)
        series.documentType = documentType
        series.format = format
        series.firstCounter = 1
        seller.series.add(series)
    }

    public companion object {
        /** The rules a seller may be loaded against. */
        public val SELLER_MARKS: List<String> = listOf("Invoicing.Seller.CompanyNotActive")

        /** The rules a product may be loaded against. */
        public val PRODUCT_MARKS: List<String> = listOf("Invoicing.Product.UnitNotActive")
    }
}
