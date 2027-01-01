package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.CustomerGroup
import com.eolentislabs.eolent.invoicing.domain.CustomerSetting
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceSend
import com.eolentislabs.eolent.invoicing.domain.IssuedFile
import com.eolentislabs.eolent.invoicing.domain.MeasurementUnit
import com.eolentislabs.eolent.invoicing.domain.PriceList
import com.eolentislabs.eolent.invoicing.domain.PrintLink
import com.eolentislabs.eolent.invoicing.domain.Product
import com.eolentislabs.eolent.invoicing.domain.ProductPrice
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Where a list page starts after: the creation time and id of the last item of the previous page (newest first). */
public data class ListPosition(
    val createdAt: Instant,
    val id: UUID,
    /** The due date of that item, for the orders by the due date. */
    val dueDate: LocalDate? = null,
)

/** The orders of the invoice list (PRD L4); ties are broken by the id, in the direction of the order. */
public enum class InvoiceOrder { NEWEST, DUE_DATE, DUE_DATE_DESCENDING }

/** What a customer owes in one currency (PRD CL3). */
public data class CreditFigures(
    val open: java.math.BigDecimal,
    val unknown: java.math.BigDecimal,
    val otherCurrencies: Boolean,
)

/** A page of a list: [items], and whether more follow. */
public data class Page<T>(
    val items: List<T>,
    val hasMore: Boolean,
)

/** The filters of the invoice list (PRD I10); a null filter is not applied. The issue dates are inclusive. */
public data class InvoiceFilter(
    val sellerId: UUID? = null,
    val customerCompanyId: UUID? = null,
    val status: String? = null,
    val issuedFrom: LocalDate? = null,
    val issuedTo: LocalDate? = null,
    val documentNumber: String? = null,
    /** Which documents: invoices, or credit notes. A list is never of both. */
    val documentType: String = DocumentTypes.INVOICE,
    /** Only the credit notes of this invoice. */
    val correctsInvoiceId: UUID? = null,
    val taxPointFrom: LocalDate? = null,
    val taxPointTo: LocalDate? = null,
    /**
     * Any of these payment states, with `unknown` for none (PRD L1). This filter and the four after it find confirmed
     * documents only.
     */
    val paymentStates: List<String> = emptyList(),
    /** The due date, inclusive on both ends. */
    val dueFrom: LocalDate? = null,
    val dueTo: LocalDate? = null,
    /** Unpaid or partly paid with something outstanding (PRD L3). */
    val unpaid: Boolean = false,
    /** Overdue on this day (PRD L3, IP4). */
    val overdueOn: LocalDate? = null,
    val order: InvoiceOrder = InvoiceOrder.NEWEST,
)

/**
 * The port every store has: `add` inserts a new record, `save` writes the changes of a loaded record back (and, for an
 * aggregate, of its children: added ones inserted, removed ones deleted), `flush` sends what was written to the database
 * now, where the order of statements matters. Every read and write happens in the current tenant.
 */
public interface UnitStore {
    public fun flush()
}

/** What the use cases of other modules' sources and of the credit limit read (PRD O2, CL3); a part of [InvoiceStore]. */
public interface InvoiceFigures {
    /**
     * The invoice with this source key, a draft included, also one added in this unit of work; null when there is none
     * or it was deleted in it.
     */
    public fun findBySource(sourceKey: String): Invoice?

    /** The sums of the confirmed invoices of a customer for the credit limit in [currency] (PRD CL3). */
    public fun creditFigures(
        customerCompanyId: UUID,
        currency: String,
    ): CreditFigures
}

/** The traces of what was sent by e-mail (PRD PD4). */
public interface InvoiceSendStore {
    public fun add(send: InvoiceSend)

    public fun find(id: UUID): InvoiceSend?

    /** Writes the status and the reason alone, so a removal of the addresses made meanwhile stays. */
    public fun setOutcome(
        id: UUID,
        status: String,
        failureReason: String?,
    )

    /** Writes no addresses; the status is left as it is. */
    public fun forgetRecipients(id: UUID)

    public fun listOfInvoice(
        invoiceId: UUID,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend>

    /** The sends that hold [address] as a whole address, without regard to case. */
    public fun listByRecipient(
        address: String,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend>

    /** Removes the addresses of every send of a document of this customer (PRD PD5). */
    public fun forgetRecipientsOfCustomer(customerCompanyId: UUID)
}

/** What the migration and the load of an old system read; a part of [InvoiceStore]. */
public interface LoadedInvoices {
    public fun findByLegacyId(
        legacyId: String,
        documentType: String,
    ): UUID?

    /** The confirmed invoices that wait for their first payment state (version 0 and no state), by id after [after]. */
    public fun listAwaitingPaymentState(
        limit: Int,
        after: UUID?,
    ): List<UUID>

    /** Invoices loaded by the migration, by id after [after], with lines and VAT rows. */
    public fun listLegacy(
        limit: Int,
        after: UUID?,
    ): List<Invoice>
}

public interface InvoiceStore :
    UnitStore,
    InvoiceFigures,
    LoadedInvoices {
    /** The document of [documentType] with its lines, VAT rows and instalments. A credit note is not found as an invoice. */
    public fun find(
        id: UUID,
        documentType: String = DocumentTypes.INVOICE,
    ): Invoice?

    /** The confirmed credit notes of an invoice with their lines and VAT rows, the first confirmed first. */
    public fun listConfirmedCreditNotes(invoiceId: UUID): List<Invoice>

    /** The document numbers of the documents with these ids, for those that have one. */
    public fun documentNumbers(ids: Collection<UUID>): Map<UUID, String>

    /** Gives the seller's confirmed invoices that have no accounting currency [currency] (PRD I1). */
    public fun stampAccountingCurrency(
        sellerId: UUID,
        currency: String,
    )

    /** The confirmed documents of [documentType] among [ids], with their VAT rows. */
    public fun findConfirmed(
        ids: Collection<UUID>,
        documentType: String,
    ): List<Invoice>

    public fun searchConfirmed(
        documentNumber: String,
        limit: Int,
        documentType: String,
    ): List<Invoice>

    /** Confirmed documents of [documentType] with a tax point date in the range, by id, after [after]. */
    public fun listConfirmedByTaxPoint(
        firstDay: LocalDate,
        lastDay: LocalDate,
        limit: Int,
        after: UUID?,
        documentType: String,
    ): List<Invoice>

    /** A page of the list in the order of the filter; the invoices carry their instalments and no lines. */
    public fun list(
        limit: Int,
        after: ListPosition?,
        filter: InvoiceFilter,
    ): Page<Invoice>

    public fun count(filter: InvoiceFilter): Long

    public fun documentNumberExists(
        sellerId: UUID,
        documentNumber: String,
    ): Boolean

    /** True when an invoice uses the bank account. */
    public fun bankAccountUsed(accountId: UUID): Boolean

    /** Inserts the invoice with its lines and VAT rows. */
    public fun add(invoice: Invoice)

    /** Writes the invoice, and inserts, updates and deletes its lines, VAT rows and instalments to match its lists. */
    public fun save(invoice: Invoice)

    /** Deletes a draft with its lines. */
    public fun remove(invoice: Invoice)
}

/** The stored PDFs of documents (PRD IS3) and what still lacks one or a copy (IS4). */
public interface IssuedFileStore {
    public fun find(documentId: UUID): IssuedFile?

    /** Adds the row and writes it at once, so that a second one for the document fails here. */
    public fun add(file: IssuedFile)

    /**
     * Confirmed invoices and credit notes without a versioned snapshot, then, with [withFiles], those without a stored
     * file; at most [limit], invoices before credit notes.
     */
    public fun listIncomplete(
        withFiles: Boolean,
        limit: Int,
    ): List<IncompleteDocument>

    public fun countIncomplete(withFiles: Boolean): Long

    /**
     * Writes the completed [snapshot] of a document whose snapshot has no version, and [accountingCurrency] where the
     * document has none. The document's version stays: nothing it says has changed.
     */
    public fun completeSnapshot(
        id: UUID,
        snapshot: String,
        accountingCurrency: String,
    )
}

public interface SellerStore : UnitStore {
    public fun find(id: UUID): Seller?

    public fun findByCompany(companyId: UUID): UUID?

    public fun list(includeDeactivated: Boolean): List<Seller>

    public fun add(seller: Seller)

    /** Writes the seller and its bank accounts and series (added ones inserted, removed ones deleted). */
    public fun save(seller: Seller)
}

public interface TaxRateStore : UnitStore {
    public fun find(id: UUID): TaxRate?

    public fun findMany(ids: Collection<UUID>): List<TaxRate>

    public fun findByName(name: String): UUID?

    /** The tax rate with the identifier it had in an old system, or null. */
    public fun findByLegacyId(legacyId: String): TaxRate?

    public fun list(includeDeactivated: Boolean): List<TaxRate>

    public fun add(taxRate: TaxRate)

    public fun save(taxRate: TaxRate)
}

/** The catalog: units, products, customer groups and settings, price lists and prices. */
@Suppress("TooManyFunctions") // One port for the whole catalog; its use cases read and write it together.
public interface CatalogStore : UnitStore {
    public fun findUnit(id: UUID): MeasurementUnit?

    public fun listUnits(includeDeactivated: Boolean): List<MeasurementUnit>

    public fun findUnitByName(name: String): UUID?

    public fun countActiveProductsOfUnit(unitId: UUID): Long

    public fun findProduct(id: UUID): Product?

    public fun listProducts(
        includeDeactivated: Boolean,
        text: String?,
        limit: Int,
    ): List<Product>

    public fun findProductBySku(sku: String): UUID?

    /** The product loaded with this legacy identifier, or null. */
    public fun findProductByLegacyId(legacyId: String): UUID?

    /** The units whose name, in lower case, is one of [names]: each name with its id. */
    public fun findUnitsByNames(names: Collection<String>): List<Pair<String, UUID>>

    /** The products whose SKU, in lower case, is one of [skus]: each SKU with its id. */
    public fun findProductsBySkus(skus: Collection<String>): List<Pair<String, UUID>>

    /** The price lists whose name, in lower case, is one of [names]: each name with its id. */
    public fun findPriceListsByNames(names: Collection<String>): List<Pair<String, UUID>>

    public fun findGroup(id: UUID): CustomerGroup?

    public fun listGroups(includeDeactivated: Boolean): List<CustomerGroup>

    public fun findGroupByName(name: String): UUID?

    /** True when a customer or a price list belongs to the group. */
    public fun groupIsUsed(groupId: UUID): Boolean

    public fun findSettings(customerCompanyId: UUID): CustomerSetting?

    public fun findPriceList(id: UUID): PriceList?

    public fun listPriceLists(includeDeactivated: Boolean): List<PriceList>

    public fun priceListHasPrices(priceListId: UUID): Boolean

    public fun findPrice(id: UUID): ProductPrice?

    public fun listPrices(priceListId: UUID): List<ProductPrice>

    public fun findPriceKey(
        priceListId: UUID,
        productId: UUID,
        currencyKey: String,
    ): UUID?

    /** Every price of the product with its price list: the candidates of the price resolution (PRD P4). */
    public fun listPricesOfProduct(productId: UUID): List<Pair<ProductPrice, PriceList>>

    public fun add(unit: MeasurementUnit)

    public fun add(product: Product)

    public fun add(group: CustomerGroup)

    public fun add(settings: CustomerSetting)

    public fun add(list: PriceList)

    public fun add(price: ProductPrice)

    public fun save(unit: MeasurementUnit)

    public fun save(product: Product)

    public fun save(group: CustomerGroup)

    public fun save(settings: CustomerSetting)

    public fun save(list: PriceList)

    public fun save(price: ProductPrice)

    public fun remove(list: PriceList)

    public fun remove(price: ProductPrice)
}

/** The print links (PRD I12). Tokens are never stored: [findByHash] takes the hash of the secret part of the URL. */
public interface PrintLinkStore {
    public fun add(link: PrintLink)

    /** Found without a tenant filter on purpose (ERD section 5): the secret is the credential. */
    public fun findByHash(tokenHash: ByteArray): StoredPrintLink?

    /** One atomic step: sets `usedAt` where it is null and the link has not expired, and says whether it changed a row (PRD I12c). */
    public fun tryConsume(
        id: UUID,
        now: Instant,
    ): Boolean

    /** Deletes the links that expired before [before]. */
    public fun purge(before: Instant)
}

/** A print link as found by its hash, with the tenant it belongs to. */
public data class StoredPrintLink(
    val link: PrintLink,
    val tenantId: UUID,
)
