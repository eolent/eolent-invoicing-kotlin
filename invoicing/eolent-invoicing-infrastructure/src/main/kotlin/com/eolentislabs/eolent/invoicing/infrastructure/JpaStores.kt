package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CatalogStore
import com.eolentislabs.eolent.invoicing.application.CreditFigures
import com.eolentislabs.eolent.invoicing.application.IncompleteDocument
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.InvoiceOrder
import com.eolentislabs.eolent.invoicing.application.InvoiceSendStore
import com.eolentislabs.eolent.invoicing.application.InvoiceStore
import com.eolentislabs.eolent.invoicing.application.IssuedFileStore
import com.eolentislabs.eolent.invoicing.application.ListPosition
import com.eolentislabs.eolent.invoicing.application.Page
import com.eolentislabs.eolent.invoicing.application.PrintLinkStore
import com.eolentislabs.eolent.invoicing.application.SellerStore
import com.eolentislabs.eolent.invoicing.application.StoredPrintLink
import com.eolentislabs.eolent.invoicing.application.TaxRateStore
import com.eolentislabs.eolent.invoicing.domain.CustomerGroup
import com.eolentislabs.eolent.invoicing.domain.CustomerSetting
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceInstalment
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceSend
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.domain.IssuedFile
import com.eolentislabs.eolent.invoicing.domain.MasterStatuses
import com.eolentislabs.eolent.invoicing.domain.MeasurementUnit
import com.eolentislabs.eolent.invoicing.domain.NumberSeries
import com.eolentislabs.eolent.invoicing.domain.PaymentStates
import com.eolentislabs.eolent.invoicing.domain.PriceList
import com.eolentislabs.eolent.invoicing.domain.PrintLink
import com.eolentislabs.eolent.invoicing.domain.Product
import com.eolentislabs.eolent.invoicing.domain.ProductPrice
import com.eolentislabs.eolent.invoicing.domain.Rounding
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.SellerBankAccount
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val ACTIVE = MasterStatuses.ACTIVE

private const val UNPAID_STATE = "r.paymentState in ('${PaymentStates.UNPAID}', '${PaymentStates.PARTLY_PAID}')"

private const val OUTSTANDING = "r.grandTotal + r.creditedTotal - coalesce(r.paidAmount, 0)"

/** Runs a JPQL query with named parameters. */
private fun <T> EntityManager.query(
    jpql: String,
    type: Class<T>,
    vararg parameters: Pair<String, Any?>,
    limit: Int? = null,
): List<T> {
    val query = createQuery(jpql, type)
    parameters.forEach { (name, value) -> query.setParameter(name, value) }
    limit?.let { query.setMaxResults(it) }
    return query.resultList
}

private fun <T> EntityManager.one(
    jpql: String,
    type: Class<T>,
    vararg parameters: Pair<String, Any?>,
): T? = query(jpql, type, *parameters, limit = 1).firstOrNull()

private fun EntityManager.exists(
    jpql: String,
    vararg parameters: Pair<String, Any?>,
): Boolean = one(jpql, UUID::class.java, *parameters) != null

/** A `like` pattern that finds [text] anywhere, with `!` as the escape character so `%` and `_` of the text stay literal. */
private fun contains(text: String): String = "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"

private fun statusFilter(includeDeactivated: Boolean) = if (includeDeactivated) "" else " where r.status = '$ACTIVE'"

internal class JpaSellerStore(
    private val em: EntityManager,
) : SellerStore {
    override fun flush() = em.flush()

    private fun load(rows: List<SellerRow>): List<Seller> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.id }
        val accounts =
            em
                .query(
                    "select a from BankAccountRow a where a.sellerId in :ids",
                    BankAccountRow::class.java,
                    "ids" to ids,
                ).groupBy {
                    it.sellerId
                }
        val series =
            em
                .query(
                    "select s from SeriesRow s where s.sellerId in :ids",
                    SeriesRow::class.java,
                    "ids" to ids,
                ).groupBy { it.sellerId }
        return rows.map { toSeller(it, accounts[it.id].orEmpty(), series[it.id].orEmpty()) }
    }

    override fun find(id: UUID): Seller? = em.find(SellerRow::class.java, id)?.let { load(listOf(it)).single() }

    override fun findByCompany(companyId: UUID): UUID? =
        em.one("select r.id from SellerRow r where r.companyId = :c", UUID::class.java, "c" to companyId)

    override fun list(includeDeactivated: Boolean): List<Seller> =
        load(em.query("select r from SellerRow r${statusFilter(includeDeactivated)} order by r.createdAt, r.id", SellerRow::class.java))

    override fun add(seller: Seller) {
        val row = SellerRow(seller.id, createdAt = seller.createdAt)
        copy(seller, row)
        em.persist(row)
        seller.bankAccounts.forEach { em.persist(toRow(it)) }
        seller.series.forEach { em.persist(toRow(it)) }
    }

    override fun save(seller: Seller) {
        val row = em.find(SellerRow::class.java, seller.id) ?: throw ConcurrencyConflictException()
        copy(seller, row)
        val accounts =
            em
                .query(
                    "select a from BankAccountRow a where a.sellerId = :s",
                    BankAccountRow::class.java,
                    "s" to seller.id,
                ).associateBy {
                    it.id
                }
        val series =
            em
                .query(
                    "select s from SeriesRow s where s.sellerId = :s",
                    SeriesRow::class.java,
                    "s" to seller.id,
                ).associateBy { it.id }
        // The markers are unique: what gives a marker up is written and flushed before what takes it.
        val wantedAccounts = seller.bankAccounts.associateBy { it.id }
        val wantedSeries = seller.series.associateBy { it.id }
        accounts.filterKeys { it !in wantedAccounts }.values.forEach(em::remove)
        for (a in seller.bankAccounts) accounts[a.id]?.takeIf { a.defaultMarker == null }?.let { copy(a, it) }
        for (s in seller.series) series[s.id]?.takeIf { s.activeMarker == null }?.let { copy(s, it) }
        em.flush()
        for (a in seller.bankAccounts) {
            val current = accounts[a.id]
            if (current == null) {
                em.persist(toRow(a))
            } else if (a.defaultMarker != null) {
                copy(a, current)
            }
        }
        for (s in seller.series) {
            val current = series[s.id]
            if (current == null) {
                em.persist(toRow(s))
            } else if (s.activeMarker != null) {
                copy(s, current)
            }
        }
    }

    private fun copy(
        s: Seller,
        row: SellerRow,
    ) {
        row.companyId = s.companyId
        row.defaultCurrency = s.defaultCurrency
        row.accountingCurrency = s.accountingCurrency
        row.defaultPaymentTermDays = s.defaultPaymentTermDays
        row.defaultPrintLanguage = s.defaultPrintLanguage
        row.defaultPaymentMethod = s.defaultPaymentMethod
        row.status = s.status
        row.legacyId = s.legacyId
        row.etag = s.version
        row.updatedAt = s.updatedAt
    }

    private fun copy(
        a: SellerBankAccount,
        row: BankAccountRow,
    ) {
        row.name = a.name
        row.iban = a.iban
        row.swift = a.swift
        row.accountNumber = a.accountNumber
        row.isDefault = a.isDefault
        row.defaultMarker = a.defaultMarker
    }

    private fun copy(
        s: NumberSeries,
        row: SeriesRow,
    ) {
        row.documentType = s.documentType
        row.format = s.format
        row.firstCounter = s.firstCounter
        row.status = s.status
        row.activeMarker = s.activeMarker
    }

    private fun toRow(a: SellerBankAccount) = BankAccountRow(a.id, sellerId = a.sellerId, createdAt = a.createdAt).also { copy(a, it) }

    private fun toRow(s: NumberSeries) = SeriesRow(s.id, sellerId = s.sellerId, createdAt = s.createdAt).also { copy(s, it) }

    private fun toSeller(
        row: SellerRow,
        accounts: List<BankAccountRow>,
        series: List<SeriesRow>,
    ): Seller {
        val seller = Seller(row.id, row.createdAt)
        seller.companyId = row.companyId
        seller.defaultCurrency = row.defaultCurrency
        seller.accountingCurrency = row.accountingCurrency
        seller.defaultPaymentTermDays = row.defaultPaymentTermDays
        seller.defaultPrintLanguage = row.defaultPrintLanguage
        seller.defaultPaymentMethod = row.defaultPaymentMethod
        seller.status = row.status
        seller.legacyId = row.legacyId
        seller.version = row.etag
        seller.updatedAt = row.updatedAt
        accounts.sortedWith(compareBy({ it.createdAt }, { it.id })).forEach {
            val a = SellerBankAccount(it.id, it.sellerId, it.createdAt)
            a.name = it.name
            a.iban = it.iban
            a.swift = it.swift
            a.accountNumber = it.accountNumber
            a.setDefault(it.isDefault)
            seller.bankAccounts += a
        }
        series.sortedWith(compareBy({ it.createdAt }, { it.id })).forEach {
            val s = NumberSeries(it.id, it.sellerId, it.createdAt)
            s.documentType = it.documentType
            s.format = it.format
            s.firstCounter = it.firstCounter
            if (it.status != s.status) s.retire()
            seller.series += s
        }
        return seller
    }
}

internal class JpaTaxRateStore(
    private val em: EntityManager,
) : TaxRateStore {
    override fun flush() = em.flush()

    override fun find(id: UUID): TaxRate? = em.find(TaxRateRow::class.java, id)?.let(::toDomain)

    override fun findMany(ids: Collection<UUID>): List<TaxRate> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            em
                .query(
                    "select r from TaxRateRow r where r.id in :ids",
                    TaxRateRow::class.java,
                    "ids" to ids,
                ).map(::toDomain)
        }

    override fun findByName(name: String): UUID? = em.one("select r.id from TaxRateRow r where r.name = :n", UUID::class.java, "n" to name)

    override fun findByLegacyId(legacyId: String): TaxRate? =
        em.query("select r from TaxRateRow r where r.legacyId = :l", TaxRateRow::class.java, "l" to legacyId).firstOrNull()?.let(::toDomain)

    override fun list(includeDeactivated: Boolean): List<TaxRate> =
        em
            .query(
                "select r from TaxRateRow r${statusFilter(includeDeactivated)} order by r.ratePercent, r.name",
                TaxRateRow::class.java,
            ).map(::toDomain)

    override fun add(taxRate: TaxRate) {
        val row = TaxRateRow(taxRate.id, createdAt = taxRate.createdAt)
        copy(taxRate, row)
        em.persist(row)
    }

    override fun save(taxRate: TaxRate) = copy(taxRate, em.find(TaxRateRow::class.java, taxRate.id) ?: throw ConcurrencyConflictException())

    private fun copy(
        t: TaxRate,
        row: TaxRateRow,
    ) {
        row.name = t.name
        row.ratePercent = t.ratePercent
        row.validFrom = t.validFrom
        row.validTo = t.validTo
        row.isStandard = t.isStandard
        row.status = t.status
        row.legacyId = t.legacyId
        row.etag = t.version
        row.updatedAt = t.updatedAt
    }

    private fun toDomain(row: TaxRateRow): TaxRate {
        val t = TaxRate(row.id, row.createdAt)
        t.name = row.name
        t.ratePercent = row.ratePercent
        t.validFrom = row.validFrom
        t.validTo = row.validTo
        t.isStandard = row.isStandard
        t.status = row.status
        t.legacyId = row.legacyId
        t.version = row.etag
        t.updatedAt = row.updatedAt
        return t
    }
}

@Suppress("TooManyFunctions") // The port is the whole catalog.
internal class JpaCatalogStore(
    private val em: EntityManager,
) : CatalogStore {
    override fun flush() = em.flush()

    private fun missing(): Nothing = throw ConcurrencyConflictException()

    override fun findUnit(id: UUID) = em.find(UnitRow::class.java, id)?.let(::toDomain)

    override fun listUnits(includeDeactivated: Boolean) =
        em.query("select r from UnitRow r${statusFilter(includeDeactivated)} order by r.name", UnitRow::class.java).map(::toDomain)

    override fun findUnitByName(name: String): UUID? = em.one("select r.id from UnitRow r where r.name = :n", UUID::class.java, "n" to name)

    override fun countActiveProductsOfUnit(unitId: UUID): Long =
        em
            .query(
                "select count(r) from ProductRow r where r.unitId = :u and r.status = '$ACTIVE'",
                Long::class.javaObjectType,
                "u" to unitId,
            ).single()

    override fun findProduct(id: UUID) = em.find(ProductRow::class.java, id)?.let(::toDomain)

    override fun listProducts(
        includeDeactivated: Boolean,
        text: String?,
        limit: Int,
    ): List<Product> {
        val conditions = mutableListOf<String>()
        val parameters = mutableListOf<Pair<String, Any?>>()
        if (!includeDeactivated) conditions += "r.status = '$ACTIVE'"
        if (!text.isNullOrBlank()) {
            conditions += "(lower(r.name) like :t escape '!' or (r.sku is not null and lower(r.sku) like :t escape '!'))"
            parameters += "t" to contains(text.trim().lowercase())
        }
        val where = if (conditions.isEmpty()) "" else " where " + conditions.joinToString(" and ")
        return em
            .query(
                "select r from ProductRow r$where order by r.name, r.id",
                ProductRow::class.java,
                *parameters.toTypedArray(),
                limit = limit,
            ).map(::toDomain)
    }

    // Lower case in the database, so that the match does not depend on its collation.
    override fun findUnitsByNames(names: Collection<String>) = byName("UnitRow", "name", names)

    override fun findProductsBySkus(skus: Collection<String>) = byName("ProductRow", "sku", skus)

    override fun findPriceListsByNames(names: Collection<String>) = byName("PriceListRow", "name", names)

    private fun byName(
        entity: String,
        property: String,
        names: Collection<String>,
    ): List<Pair<String, UUID>> =
        em
            .query("select r.$property, r.id from $entity r where lower(r.$property) in :n", Array<Any>::class.java, "n" to names)
            .map { it[0] as String to it[1] as UUID }

    override fun findProductBySku(sku: String): UUID? =
        em.one(
            "select r.id from ProductRow r where r.sku = :s",
            UUID::class.java,
            "s" to sku,
        )

    override fun findProductByLegacyId(legacyId: String): UUID? =
        em.one("select r.id from ProductRow r where r.legacyId = :l", UUID::class.java, "l" to legacyId)

    override fun findGroup(id: UUID) = em.find(GroupRow::class.java, id)?.let(::toDomain)

    override fun listGroups(includeDeactivated: Boolean) =
        em.query("select r from GroupRow r${statusFilter(includeDeactivated)} order by r.name", GroupRow::class.java).map(::toDomain)

    override fun findGroupByName(name: String): UUID? =
        em.one(
            "select r.id from GroupRow r where r.name = :n",
            UUID::class.java,
            "n" to name,
        )

    override fun groupIsUsed(groupId: UUID): Boolean =
        em.exists("select r.id from SettingsRow r where r.customerGroupId = :g", "g" to groupId) ||
            em.exists("select r.id from PriceListRow r where r.customerGroupId = :g", "g" to groupId)

    override fun findSettings(customerCompanyId: UUID): CustomerSetting? =
        em
            .one(
                "select r from SettingsRow r where r.customerCompanyId = :c",
                SettingsRow::class.java,
                "c" to customerCompanyId,
            )?.let(::toDomain)

    override fun findPriceList(id: UUID) = em.find(PriceListRow::class.java, id)?.let(::toDomain)

    override fun listPriceLists(includeDeactivated: Boolean) =
        em
            .query(
                "select r from PriceListRow r${statusFilter(includeDeactivated)} order by r.name, r.id",
                PriceListRow::class.java,
            ).map(::toDomain)

    override fun priceListHasPrices(priceListId: UUID): Boolean =
        em.exists(
            "select r.id from PriceRow r where r.priceListId = :l",
            "l" to priceListId,
        )

    override fun findPrice(id: UUID) = em.find(PriceRow::class.java, id)?.let(::toDomain)

    override fun listPrices(priceListId: UUID) =
        em
            .query(
                "select r from PriceRow r where r.priceListId = :l order by r.productId, r.currencyKey",
                PriceRow::class.java,
                "l" to priceListId,
            ).map(::toDomain)

    override fun findPriceKey(
        priceListId: UUID,
        productId: UUID,
        currencyKey: String,
    ): UUID? =
        em.one(
            "select r.id from PriceRow r where r.priceListId = :l and r.productId = :p and r.currencyKey = :c",
            UUID::class.java,
            "l" to priceListId,
            "p" to productId,
            "c" to currencyKey,
        )

    override fun listPricesOfProduct(productId: UUID): List<Pair<ProductPrice, PriceList>> {
        val prices = em.query("select r from PriceRow r where r.productId = :p", PriceRow::class.java, "p" to productId)
        if (prices.isEmpty()) return emptyList()
        val lists =
            em
                .query(
                    "select r from PriceListRow r where r.id in :ids",
                    PriceListRow::class.java,
                    "ids" to prices.map { it.priceListId }.distinct(),
                ).associate { it.id to toDomain(it) }
        return prices.mapNotNull { p -> lists[p.priceListId]?.let { toDomain(p) to it } }
    }

    override fun add(unit: MeasurementUnit) {
        em.persist(UnitRow(unit.id, createdAt = unit.createdAt).also { copy(unit, it) })
    }

    override fun add(product: Product) {
        em.persist(ProductRow(product.id, createdAt = product.createdAt).also { copy(product, it) })
    }

    override fun add(group: CustomerGroup) {
        em.persist(GroupRow(group.id, createdAt = group.createdAt).also { copy(group, it) })
    }

    override fun add(settings: CustomerSetting) {
        em.persist(
            SettingsRow(settings.id, customerCompanyId = settings.customerCompanyId, createdAt = settings.createdAt).also {
                copy(settings, it)
            },
        )
    }

    override fun add(list: PriceList) {
        em.persist(PriceListRow(list.id, createdAt = list.createdAt).also { copy(list, it) })
    }

    override fun add(price: ProductPrice) {
        em.persist(
            PriceRow(price.id, priceListId = price.priceListId, productId = price.productId, createdAt = price.createdAt).also {
                copy(price, it)
            },
        )
    }

    override fun save(unit: MeasurementUnit) = copy(unit, em.find(UnitRow::class.java, unit.id) ?: missing())

    override fun save(product: Product) = copy(product, em.find(ProductRow::class.java, product.id) ?: missing())

    override fun save(group: CustomerGroup) = copy(group, em.find(GroupRow::class.java, group.id) ?: missing())

    override fun save(settings: CustomerSetting) = copy(settings, em.find(SettingsRow::class.java, settings.id) ?: missing())

    override fun save(list: PriceList) = copy(list, em.find(PriceListRow::class.java, list.id) ?: missing())

    override fun save(price: ProductPrice) = copy(price, em.find(PriceRow::class.java, price.id) ?: missing())

    override fun remove(list: PriceList) {
        em.remove(em.find(PriceListRow::class.java, list.id) ?: missing())
    }

    override fun remove(price: ProductPrice) {
        em.remove(em.find(PriceRow::class.java, price.id) ?: missing())
    }

    private fun copy(
        u: MeasurementUnit,
        row: UnitRow,
    ) {
        row.name = u.name
        row.status = u.status
        row.legacyId = u.legacyId
        row.etag = u.version
        row.updatedAt = u.updatedAt
    }

    private fun copy(
        p: Product,
        row: ProductRow,
    ) {
        row.name = p.name
        row.sku = p.sku
        row.unitId = p.unitId
        row.status = p.status
        row.legacyId = p.legacyId
        row.etag = p.version
        row.updatedAt = p.updatedAt
    }

    private fun copy(
        g: CustomerGroup,
        row: GroupRow,
    ) {
        row.name = g.name
        row.status = g.status
        row.legacyId = g.legacyId
        row.etag = g.version
        row.updatedAt = g.updatedAt
    }

    private fun copy(
        s: CustomerSetting,
        row: SettingsRow,
    ) {
        row.customerGroupId = s.customerGroupId
        row.invoicingEmail = s.invoicingEmail
        row.paymentTermDays = s.paymentTermDays
        row.creditLimit = s.creditLimit
        row.creditCurrency = s.creditCurrency
        row.etag = s.version
        row.updatedAt = s.updatedAt
    }

    private fun copy(
        l: PriceList,
        row: PriceListRow,
    ) {
        row.name = l.name
        row.customerGroupId = l.customerGroupId
        row.validFrom = l.validFrom
        row.validTo = l.validTo
        row.status = l.status
        row.legacyId = l.legacyId
        row.etag = l.version
        row.updatedAt = l.updatedAt
    }

    private fun copy(
        p: ProductPrice,
        row: PriceRow,
    ) {
        row.currency = p.currency
        row.currencyKey = p.currencyKey
        row.unitPrice = p.unitPrice
        row.legacyId = p.legacyId
        row.etag = p.version
        row.updatedAt = p.updatedAt
    }

    private fun toDomain(r: UnitRow) =
        MeasurementUnit(r.id, r.createdAt).also {
            it.name = r.name
            it.status = r.status
            it.legacyId = r.legacyId
            it.version = r.etag
            it.updatedAt = r.updatedAt
        }

    private fun toDomain(r: ProductRow) =
        Product(r.id, r.createdAt).also {
            it.name = r.name
            it.sku = r.sku
            it.unitId = r.unitId
            it.status = r.status
            it.legacyId = r.legacyId
            it.version = r.etag
            it.updatedAt = r.updatedAt
        }

    private fun toDomain(r: GroupRow) =
        CustomerGroup(r.id, r.createdAt).also {
            it.name = r.name
            it.status = r.status
            it.legacyId = r.legacyId
            it.version = r.etag
            it.updatedAt = r.updatedAt
        }

    private fun toDomain(r: SettingsRow) =
        CustomerSetting(r.id, r.customerCompanyId, r.createdAt).also {
            it.customerGroupId = r.customerGroupId
            it.invoicingEmail = r.invoicingEmail
            it.paymentTermDays = r.paymentTermDays
            it.creditLimit = r.creditLimit
            it.creditCurrency = r.creditCurrency
            it.version = r.etag
            it.updatedAt = r.updatedAt
        }

    private fun toDomain(r: PriceListRow) =
        PriceList(r.id, r.createdAt).also {
            it.name = r.name
            it.customerGroupId = r.customerGroupId
            it.validFrom = r.validFrom
            it.validTo = r.validTo
            it.status = r.status
            it.legacyId = r.legacyId
            it.version = r.etag
            it.updatedAt = r.updatedAt
        }

    private fun toDomain(r: PriceRow) =
        ProductPrice(r.id, r.priceListId, r.productId, r.createdAt).also {
            it.setCurrency(r.currency)
            it.unitPrice = r.unitPrice
            it.legacyId = r.legacyId
            it.version = r.etag
            it.updatedAt = r.updatedAt
        }
}

@Suppress("TooManyFunctions") // The port is every read the invoice use cases need.
internal class JpaInvoiceStore(
    private val em: EntityManager,
) : InvoiceStore {
    override fun flush() = em.flush()

    private fun load(
        rows: List<InvoiceRow>,
        withLines: Boolean,
    ): List<Invoice> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.id }
        val lines =
            if (withLines) {
                em.query("select l from LineRow l where l.invoiceId in :ids", LineRow::class.java, "ids" to ids).groupBy { it.invoiceId }
            } else {
                emptyMap()
            }
        val vat =
            em
                .query(
                    "select v from VatRowRow v where v.invoiceId in :ids",
                    VatRowRow::class.java,
                    "ids" to ids,
                ).groupBy { it.invoiceId }
        val instalments =
            em
                .query("select i from InstalmentRow i where i.invoiceId in :ids", InstalmentRow::class.java, "ids" to ids)
                .groupBy { it.invoiceId }
        return rows.map { toInvoice(it, lines[it.id].orEmpty(), vat[it.id].orEmpty(), instalments[it.id].orEmpty()) }
    }

    override fun find(
        id: UUID,
        documentType: String,
    ): Invoice? = em.find(InvoiceRow::class.java, id)?.takeIf { it.documentType == documentType }?.let { load(listOf(it), true).single() }

    override fun listConfirmedCreditNotes(invoiceId: UUID): List<Invoice> =
        load(
            em.query(
                "select r from InvoiceRow r where r.correctsInvoiceId = :i and r.status = '${InvoiceStatuses.CONFIRMED}' " +
                    "order by r.confirmedAt, r.id",
                InvoiceRow::class.java,
                "i" to invoiceId,
            ),
            true,
        )

    override fun documentNumbers(ids: Collection<UUID>): Map<UUID, String> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            em
                .query("select r from InvoiceRow r where r.id in :ids", InvoiceRow::class.java, "ids" to ids)
                .mapNotNull { row -> row.documentNumber?.let { row.id to it } }
                .toMap()
        }

    override fun stampAccountingCurrency(
        sellerId: UUID,
        currency: String,
    ) {
        // A JPQL bulk statement: Hibernate confines it to the tenant like every other.
        em
            .createQuery(
                "update InvoiceRow r set r.accountingCurrency = :c where r.sellerId = :s " +
                    "and r.status = '${InvoiceStatuses.CONFIRMED}' and r.accountingCurrency is null",
            ).setParameter("c", currency)
            .setParameter("s", sellerId)
            .executeUpdate()
    }

    override fun findConfirmed(
        ids: Collection<UUID>,
        documentType: String,
    ): List<Invoice> =
        if (ids.isEmpty()) {
            emptyList()
        } else {
            load(
                em.query(
                    "select r from InvoiceRow r where r.status = '${InvoiceStatuses.CONFIRMED}' and r.documentType = :type " +
                        "and r.id in :ids order by r.id",
                    InvoiceRow::class.java,
                    "type" to documentType,
                    "ids" to ids,
                ),
                false,
            )
        }

    override fun searchConfirmed(
        documentNumber: String,
        limit: Int,
        documentType: String,
    ): List<Invoice> =
        load(
            em.query(
                "select r from InvoiceRow r where r.status = '${InvoiceStatuses.CONFIRMED}' and r.documentType = :type " +
                    "and r.documentNumber like :n escape '!' order by r.documentNumber, r.id",
                InvoiceRow::class.java,
                "type" to documentType,
                "n" to contains(documentNumber),
                limit = limit,
            ),
            false,
        )

    override fun listConfirmedByTaxPoint(
        firstDay: LocalDate,
        lastDay: LocalDate,
        limit: Int,
        after: UUID?,
        documentType: String,
    ): List<Invoice> {
        val parameters = mutableListOf<Pair<String, Any?>>("a" to firstDay, "b" to lastDay, "type" to documentType)
        var anchor = ""
        if (after != null) {
            val row = em.find(InvoiceRow::class.java, after)
            if (row != null) {
                anchor = " and (r.taxPointDate > :d or (r.taxPointDate = :d and r.id > :i))"
                parameters += "d" to row.taxPointDate
                parameters += "i" to after
            }
        }
        return load(
            em.query(
                "select r from InvoiceRow r where r.status = '${InvoiceStatuses.CONFIRMED}' " +
                    "and r.documentType = :type and r.taxPointDate >= :a and r.taxPointDate <= :b$anchor " +
                    "order by r.taxPointDate, r.id",
                InvoiceRow::class.java,
                *parameters.toTypedArray(),
                limit = limit,
            ),
            false,
        )
    }

    private fun conditions(filter: InvoiceFilter): Pair<List<String>, List<Pair<String, Any?>>> {
        val c = mutableListOf<String>()
        val p = mutableListOf<Pair<String, Any?>>()
        c += "r.documentType = :type"
        p += "type" to filter.documentType
        filter.correctsInvoiceId?.let {
            c += "r.correctsInvoiceId = :corrects"
            p += "corrects" to it
        }
        filter.taxPointFrom?.let {
            c += "r.taxPointDate >= :taxFrom"
            p += "taxFrom" to it
        }
        filter.taxPointTo?.let {
            c += "r.taxPointDate <= :taxTo"
            p += "taxTo" to it
        }
        filter.sellerId?.let {
            c += "r.sellerId = :seller"
            p += "seller" to it
        }
        filter.customerCompanyId?.let {
            c += "r.customerCompanyId = :customer"
            p += "customer" to it
        }
        filter.status?.let {
            c += "r.status = :status"
            p += "status" to it
        }
        filter.issuedFrom?.let {
            c += "r.issueDate >= :from"
            p += "from" to it
        }
        filter.issuedTo?.let {
            c += "r.issueDate <= :to"
            p += "to" to it
        }
        filter.documentNumber?.let {
            c += "r.documentNumber like :number escape '!'"
            p += "number" to contains(it)
        }
        paymentConditions(filter, c, p)
        return c to p
    }

    // The filters about paying (PRD L1, L3): confirmed documents only. The unpaid and overdue ones are the definitions of
    // Invoice.isUnpaid and Invoice.isOverdue, as the database can read them.
    private fun paymentConditions(
        filter: InvoiceFilter,
        c: MutableList<String>,
        p: MutableList<Pair<String, Any?>>,
    ) {
        val overdueOn = filter.overdueOn
        val unpaid = filter.unpaid || overdueOn != null
        if (filter.paymentStates.isEmpty() && filter.dueFrom == null && filter.dueTo == null && !unpaid) return
        c += "r.status = '${InvoiceStatuses.CONFIRMED}'"
        if (filter.paymentStates.isNotEmpty()) {
            val states = filter.paymentStates.filter { it != PaymentStates.UNKNOWN }
            val any = mutableListOf<String>()
            if (PaymentStates.UNKNOWN in filter.paymentStates) any += "r.paymentState is null"
            if (states.isNotEmpty()) {
                any += "r.paymentState in :states"
                p += "states" to states
            }
            c += any.joinToString(" or ", "(", ")")
        }
        filter.dueFrom?.let {
            c += "r.dueDate >= :dueFrom"
            p += "dueFrom" to it
        }
        filter.dueTo?.let {
            c += "r.dueDate <= :dueTo"
            p += "dueTo" to it
        }
        if (unpaid) c += "$UNPAID_STATE and $OUTSTANDING > 0"
        if (overdueOn != null) {
            // Of an invoice in instalments, what is dated before the day must exceed what is paid (PRD IP4).
            c +=
                "((r.dueDate < :day and not exists (select x.id from InstalmentRow x where x.invoiceId = r.id)) or " +
                "(select coalesce(sum(y.amount), 0) from InstalmentRow y where y.invoiceId = r.id and y.dueDate < :day) " +
                "> coalesce(r.paidAmount, 0))"
            p += "day" to overdueOn
        }
    }

    override fun findBySource(sourceKey: String): Invoice? =
        // The query flushes what this unit of work has added and removed, so that both count.
        em
            .one("select r from InvoiceRow r where r.sourceKey = :k", InvoiceRow::class.java, "k" to sourceKey)
            ?.let { load(listOf(it), false).single() }

    override fun creditFigures(
        customerCompanyId: UUID,
        currency: String,
    ): CreditFigures {
        val confirmed =
            "from InvoiceRow r where r.customerCompanyId = :c and r.documentType = '${DocumentTypes.INVOICE}' " +
                "and r.status = '${InvoiceStatuses.CONFIRMED}'"

        fun sum(
            value: String,
            condition: String,
        ): BigDecimal {
            val total: BigDecimal? =
                em
                    .createQuery("select sum($value) $confirmed and r.currency = :cur and $condition", BigDecimal::class.java)
                    .setParameter("c", customerCompanyId)
                    .setParameter("cur", currency)
                    .singleResult
            return Rounding.money(total ?: BigDecimal.ZERO)
        }

        val other =
            em.query(
                "select r.id $confirmed and r.currency <> :cur",
                UUID::class.java,
                "c" to customerCompanyId,
                "cur" to currency,
                limit = 1,
            )
        return CreditFigures(
            sum(OUTSTANDING, "$UNPAID_STATE and $OUTSTANDING > 0"),
            sum("r.grandTotal + r.creditedTotal", "r.paymentState is null"),
            other.isNotEmpty(),
        )
    }

    override fun list(
        limit: Int,
        after: ListPosition?,
        filter: InvoiceFilter,
    ): Page<Invoice> {
        val (c, p) = conditions(filter)
        val all = c.toMutableList()
        val values = p.toMutableList()
        // The column the order is by, and its direction; the id breaks ties in the same direction.
        val (column, direction) =
            when (filter.order) {
                InvoiceOrder.NEWEST -> "r.createdAt" to "desc"
                InvoiceOrder.DUE_DATE -> "r.dueDate" to "asc"
                InvoiceOrder.DUE_DATE_DESCENDING -> "r.dueDate" to "desc"
            }
        if (after != null) {
            val beyond = if (direction == "asc") ">" else "<"
            all += "($column $beyond :afterKey or ($column = :afterKey and r.id $beyond :afterId))"
            values += "afterKey" to if (filter.order == InvoiceOrder.NEWEST) after.createdAt else requireNotNull(after.dueDate)
            values += "afterId" to after.id
        }
        val where = if (all.isEmpty()) "" else " where " + all.joinToString(" and ")
        val rows =
            em.query(
                "select r from InvoiceRow r$where order by $column $direction, r.id $direction",
                InvoiceRow::class.java,
                *values.toTypedArray(),
                limit =
                    limit + 1,
            )
        return Page(load(rows.take(limit), false), rows.size > limit)
    }

    override fun count(filter: InvoiceFilter): Long {
        val (c, p) = conditions(filter)
        val where = if (c.isEmpty()) "" else " where " + c.joinToString(" and ")
        return em.query("select count(r) from InvoiceRow r$where", Long::class.javaObjectType, *p.toTypedArray()).single()
    }

    override fun findByLegacyId(
        legacyId: String,
        documentType: String,
    ): UUID? =
        em.one(
            "select r.id from InvoiceRow r where r.legacyId = :l and r.documentType = :type",
            UUID::class.java,
            "l" to legacyId,
            "type" to documentType,
        )

    override fun listAwaitingPaymentState(
        limit: Int,
        after: UUID?,
    ): List<UUID> =
        em.query(
            "select r.id from InvoiceRow r where r.paymentStateVersion = 0 and r.paymentState is null " +
                "and r.status = '${InvoiceStatuses.CONFIRMED}'${if (after != null) " and r.id > :a" else ""} order by r.id",
            UUID::class.java,
            *(if (after != null) arrayOf("a" to after) else emptyArray()),
            limit = limit,
        )

    override fun documentNumberExists(
        sellerId: UUID,
        documentNumber: String,
    ): Boolean =
        em.exists("select r.id from InvoiceRow r where r.sellerId = :s and r.documentNumber = :n", "s" to sellerId, "n" to documentNumber)

    override fun bankAccountUsed(accountId: UUID): Boolean =
        em.exists(
            "select r.id from InvoiceRow r where r.bankAccountId = :a",
            "a" to accountId,
        )

    override fun listLegacy(
        limit: Int,
        after: UUID?,
    ): List<Invoice> =
        load(
            em.query(
                "select r from InvoiceRow r where r.legacyNumber = true${if (after != null) " and r.id > :a" else ""} order by r.id",
                InvoiceRow::class.java,
                *(if (after != null) arrayOf("a" to after) else emptyArray()),
                limit = limit,
            ),
            true,
        )

    override fun add(invoice: Invoice) {
        val row = InvoiceRow(invoice.id, createdAt = invoice.createdAt)
        copy(invoice, row)
        em.persist(row)
        invoice.lines.forEach { em.persist(toRow(invoice, it)) }
        invoice.vatRows.forEach { em.persist(toRow(it)) }
        invoice.instalments.forEach { em.persist(toRow(it)) }
    }

    override fun save(invoice: Invoice) {
        val row = em.find(InvoiceRow::class.java, invoice.id) ?: throw ConcurrencyConflictException()
        // The children are read before the row is changed, so no query flushes a confirmed invoice that has no number yet: the
        // unit of work takes the number just before it flushes, and the database refuses a confirmed invoice without one.
        val lines = em.query("select l from LineRow l where l.invoiceId = :i", LineRow::class.java, "i" to invoice.id).associateBy { it.id }
        val vat =
            em
                .query(
                    "select v from VatRowRow v where v.invoiceId = :i",
                    VatRowRow::class.java,
                    "i" to invoice.id,
                ).associateBy { it.id }
        val instalments = instalmentRows(invoice.id).associateBy { it.id }
        copy(invoice, row)
        syncLines(invoice, lines)
        syncVatRows(invoice, vat)
        syncInstalments(invoice, instalments)
    }

    private fun instalmentRows(invoiceId: UUID) =
        em.query("select i from InstalmentRow i where i.invoiceId = :i", InstalmentRow::class.java, "i" to invoiceId)

    private fun syncInstalments(
        invoice: Invoice,
        existing: Map<UUID, InstalmentRow>,
    ) {
        val wanted = invoice.instalments.associateBy { it.id }
        val removed = existing.filterKeys { it !in wanted }.values
        removed.forEach(em::remove)
        // One per day: what goes is deleted before what comes is inserted.
        if (removed.isNotEmpty()) em.flush()
        for (instalment in invoice.instalments) {
            val current = existing[instalment.id]
            if (current == null) em.persist(toRow(instalment)) else current.amount = instalment.amount
        }
    }

    private fun syncLines(
        invoice: Invoice,
        existing: Map<UUID, LineRow>,
    ) {
        val wanted = invoice.lines.associateBy { it.id }
        val removed = existing.filterKeys { it !in wanted }.values
        removed.forEach(em::remove)
        // Positions are unique per invoice and each statement is checked on its own: lines that move go through a negative position first.
        val moved = invoice.lines.filter { existing[it.id]?.let { row -> row.position != it.position } == true }
        moved.forEach { existing.getValue(it.id).position = -it.position }
        if (removed.isNotEmpty() || moved.isNotEmpty()) em.flush()
        for (line in invoice.lines) {
            val current = existing[line.id]
            if (current == null) em.persist(toRow(invoice, line)) else copy(line, current)
        }
    }

    private fun syncVatRows(
        invoice: Invoice,
        existing: Map<UUID, VatRowRow>,
    ) {
        val wanted = invoice.vatRows.associateBy { it.id }
        val removed = existing.filterKeys { it !in wanted }.values
        removed.forEach(em::remove)
        if (removed.isNotEmpty()) em.flush()
        for (vat in invoice.vatRows) {
            val current = existing[vat.id]
            if (current == null) em.persist(toRow(vat)) else copy(vat, current)
        }
    }

    override fun remove(invoice: Invoice) {
        val row = em.find(InvoiceRow::class.java, invoice.id) ?: throw ConcurrencyConflictException()
        em.query("select v from VatRowRow v where v.invoiceId = :i", VatRowRow::class.java, "i" to invoice.id).forEach(em::remove)
        em.query("select l from LineRow l where l.invoiceId = :i", LineRow::class.java, "i" to invoice.id).forEach(em::remove)
        instalmentRows(invoice.id).forEach(em::remove)
        em.flush()
        em.remove(row)
    }

    private fun copy(
        i: Invoice,
        row: InvoiceRow,
    ) {
        row.documentType = i.documentType
        row.correctsInvoiceId = i.correctsInvoiceId
        row.reason = i.reason
        row.creditedTotal = i.creditedTotal
        row.creditedTotalAccounting = i.creditedTotalAccounting
        row.sellerId = i.sellerId
        row.customerCompanyId = i.customerCompanyId
        row.currency = i.currency
        row.issueDate = i.issueDate
        row.taxPointDate = i.taxPointDate
        row.dueDate = i.dueDate
        row.paymentTermDays = i.paymentTermDays
        row.printLanguage = i.printLanguage
        row.isReverseCharge = i.isReverseCharge
        row.bankAccountId = i.bankAccountId
        row.paymentMethod = i.paymentMethod
        row.paidAtConfirmation = i.paidAtConfirmation
        row.paymentState = i.paymentState
        row.paidAmount = i.paidAmount
        row.paymentStateVersion = i.paymentStateVersion
        row.paymentStateAsOf = i.paymentStateAsOf
        row.note = i.note
        row.discountPercent = i.discountPercent
        row.sourceModule = i.sourceModule
        row.sourceType = i.sourceType
        row.sourceId = i.sourceId
        row.sourceLabel = i.sourceLabel
        row.sourceKey = i.sourceKey
        row.conversionRate = i.conversionRate
        row.accountingCurrency = i.accountingCurrency
        row.status = i.status
        row.documentNumber = i.documentNumber
        row.confirmedAt = i.confirmedAt
        row.totalLines = i.totalLines
        row.grandTotal = i.grandTotal
        row.totalLinesAccounting = i.totalLinesAccounting
        row.grandTotalAccounting = i.grandTotalAccounting
        row.snapshot = i.snapshot
        row.snapshotSource = i.snapshotSource
        row.legacyNumber = i.legacyNumber
        row.legacyId = i.legacyId
        row.etag = i.version
        row.updatedAt = i.updatedAt
        row.waiting = i.takeIf { it.numberRequest != null }
    }

    private fun copy(
        l: InvoiceLine,
        row: LineRow,
    ) {
        row.position = l.position
        row.correctsLineId = l.correctsLineId
        row.productId = l.productId
        row.narration = l.narration
        row.quantity = l.quantity
        row.unitPrice = l.unitPrice
        row.taxRateId = l.taxRateId
        row.taxRatePercent = l.taxRatePercent
        row.discountPercent = l.discountPercent
        row.agreedPrice = l.agreedPrice
        row.lineTotal = l.lineTotal
    }

    private fun copy(
        v: InvoiceVatRow,
        row: VatRowRow,
    ) {
        row.ratePercent = v.ratePercent
        row.discount = v.discount
        row.base = v.base
        row.vat = v.vat
        row.total = v.total
        row.baseAccounting = v.baseAccounting
        row.vatAccounting = v.vatAccounting
        row.totalAccounting = v.totalAccounting
    }

    private fun toRow(
        invoice: Invoice,
        l: InvoiceLine,
    ) = LineRow(l.id, invoiceId = invoice.id, createdAt = l.createdAt).also { copy(l, it) }

    private fun toRow(v: InvoiceVatRow) = VatRowRow(v.id, invoiceId = v.invoiceId).also { copy(v, it) }

    private fun toRow(i: InvoiceInstalment) = InstalmentRow(i.id, i.invoiceId, i.dueDate, i.amount)

    private fun toInvoice(
        r: InvoiceRow,
        lines: List<LineRow>,
        vat: List<VatRowRow>,
        instalments: List<InstalmentRow>,
    ): Invoice {
        val i = Invoice(r.id, r.createdAt)
        i.documentType = r.documentType
        i.correctsInvoiceId = r.correctsInvoiceId
        i.reason = r.reason
        i.creditedTotal = r.creditedTotal
        i.creditedTotalAccounting = r.creditedTotalAccounting
        i.sellerId = r.sellerId
        i.customerCompanyId = r.customerCompanyId
        i.currency = r.currency
        i.issueDate = r.issueDate
        i.taxPointDate = r.taxPointDate
        i.dueDate = r.dueDate
        i.paymentTermDays = r.paymentTermDays
        i.printLanguage = r.printLanguage
        i.isReverseCharge = r.isReverseCharge
        i.bankAccountId = r.bankAccountId
        i.paymentMethod = r.paymentMethod
        i.paidAtConfirmation = r.paidAtConfirmation
        i.paymentState = r.paymentState
        i.paidAmount = r.paidAmount
        i.paymentStateVersion = r.paymentStateVersion
        i.paymentStateAsOf = r.paymentStateAsOf
        i.note = r.note
        i.discountPercent = r.discountPercent
        i.sourceModule = r.sourceModule
        i.sourceType = r.sourceType
        i.sourceId = r.sourceId
        i.sourceLabel = r.sourceLabel
        i.sourceKey = r.sourceKey
        i.conversionRate = r.conversionRate
        i.accountingCurrency = r.accountingCurrency
        i.status = r.status
        i.documentNumber = r.documentNumber
        i.confirmedAt = r.confirmedAt
        i.totalLines = r.totalLines
        i.grandTotal = r.grandTotal
        i.totalLinesAccounting = r.totalLinesAccounting
        i.grandTotalAccounting = r.grandTotalAccounting
        i.snapshot = r.snapshot
        i.snapshotSource = r.snapshotSource
        i.legacyNumber = r.legacyNumber
        i.legacyId = r.legacyId
        i.version = r.etag
        i.updatedAt = r.updatedAt
        lines.sortedBy { it.position }.forEach {
            val l = InvoiceLine(it.id, it.invoiceId, it.createdAt)
            l.position = it.position
            l.correctsLineId = it.correctsLineId
            l.productId = it.productId
            l.narration = it.narration
            l.quantity = it.quantity
            l.unitPrice = it.unitPrice
            l.taxRateId = it.taxRateId
            l.taxRatePercent = it.taxRatePercent
            l.discountPercent = it.discountPercent
            l.agreedPrice = it.agreedPrice
            l.lineTotal = it.lineTotal
            i.lines += l
        }
        vat.sortedBy { it.ratePercent }.forEach {
            val v = InvoiceVatRow(it.id, it.invoiceId)
            v.ratePercent = it.ratePercent
            v.discount = it.discount
            v.base = it.base
            v.vat = it.vat
            v.total = it.total
            v.baseAccounting = it.baseAccounting
            v.vatAccounting = it.vatAccounting
            v.totalAccounting = it.totalAccounting
            i.vatRows += v
        }
        instalments.sortedBy { it.dueDate }.forEach {
            val instalment = InvoiceInstalment(it.id, it.invoiceId)
            instalment.dueDate = it.dueDate
            instalment.amount = it.amount
            i.instalments += instalment
        }
        return i
    }
}

internal class JpaIssuedFileStore(
    private val em: EntityManager,
) : IssuedFileStore {
    override fun find(documentId: UUID): IssuedFile? =
        em
            .one("select r from IssuedFileRow r where r.documentId = :id", IssuedFileRow::class.java, "id" to documentId)
            ?.let { IssuedFile(it.documentId, it.fileId, it.sha256, it.origin, it.createdAt) }

    override fun add(file: IssuedFile) {
        em.persist(IssuedFileRow(file.documentId, file.fileId, file.sha256, file.origin, file.createdAt))
        em.flush()
    }

    override fun listIncomplete(
        withFiles: Boolean,
        limit: Int,
    ): List<IncompleteDocument> {
        val found = select(UNVERSIONED, limit)
        if (!withFiles || found.size >= limit) return found
        return found + select("$VERSIONED and $NO_FILE", limit - found.size)
    }

    override fun countIncomplete(withFiles: Boolean): Long =
        em
            .createQuery(
                "select count(r) from InvoiceRow r where $CONFIRMED and " +
                    if (withFiles) "($VERSIONLESS or $NO_FILE)" else VERSIONLESS,
                Long::class.javaObjectType,
            ).setParameter("version", VERSION_KEY)
            .singleResult

    private fun select(
        condition: String,
        limit: Int,
    ): List<IncompleteDocument> =
        em
            .createQuery(
                "select r from InvoiceRow r where $condition order by r.documentType desc, r.id",
                InvoiceRow::class.java,
            ).setParameter("version", VERSION_KEY)
            .setMaxResults(limit)
            .resultList
            .map { IncompleteDocument(it.id, it.documentType) }

    override fun completeSnapshot(
        id: UUID,
        snapshot: String,
        accountingCurrency: String,
    ) {
        // A JPQL bulk statement, confined to the tenant like every other; only a snapshot without a version is written.
        em
            .createQuery(
                "update InvoiceRow r set r.snapshot = :snapshot, " +
                    "r.accountingCurrency = coalesce(r.accountingCurrency, :currency) where r.id = :id and $VERSIONLESS",
            ).setParameter("snapshot", snapshot)
            .setParameter("currency", accountingCurrency)
            .setParameter("id", id)
            .setParameter("version", VERSION_KEY)
            .executeUpdate()
    }

    private companion object {
        const val CONFIRMED = "r.status = '${InvoiceStatuses.CONFIRMED}'"

        // The key of the version in the JSON text; inside a string value its quotes would be escaped.
        const val VERSION_KEY = "%\"version\":%"
        const val NO_FILE = "not exists (select 1 from IssuedFileRow f where f.documentId = r.id)"
        const val VERSIONLESS = "cast(r.snapshot as String) not like :version"
        val UNVERSIONED = "$CONFIRMED and $VERSIONLESS"
        val VERSIONED = "$CONFIRMED and cast(r.snapshot as String) like :version"
    }
}

internal class JpaInvoiceSendStore(
    private val em: EntityManager,
) : InvoiceSendStore {
    override fun add(send: InvoiceSend) {
        em.persist(
            InvoiceSendRow(
                send.id,
                send.invoiceId,
                send.recipients?.joinToString("\n", "\n", "\n"),
                send.replyTo,
                send.pdfSha256,
                send.status,
                send.failureReason,
                send.sentBy,
                send.createdAt,
            ),
        )
    }

    override fun find(id: UUID): InvoiceSend? =
        em.one("select r from InvoiceSendRow r where r.id = :id", InvoiceSendRow::class.java, "id" to id)?.let(::toDomain)

    override fun setOutcome(
        id: UUID,
        status: String,
        failureReason: String?,
    ) {
        em
            .createQuery("update InvoiceSendRow r set r.status = :status, r.failureReason = :reason where r.id = :id")
            .setParameter("status", status)
            .setParameter("reason", failureReason)
            .setParameter("id", id)
            .executeUpdate()
    }

    override fun forgetRecipients(id: UUID) {
        em.createQuery("update InvoiceSendRow r set r.recipients = null where r.id = :id").setParameter("id", id).executeUpdate()
    }

    override fun forgetRecipientsOfCustomer(customerCompanyId: UUID) {
        em
            .createQuery(
                "update InvoiceSendRow r set r.recipients = null where r.recipients is not null and r.invoiceId in " +
                    "(select i.id from InvoiceRow i where i.customerCompanyId = :customer)",
            ).setParameter("customer", customerCompanyId)
            .executeUpdate()
    }

    override fun listOfInvoice(
        invoiceId: UUID,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend> = page("r.invoiceId = :invoice", "invoice" to invoiceId, limit, after)

    override fun listByRecipient(
        address: String,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend> = page(HOLDS, "address" to whole(address), limit, after)

    private fun whole(address: String) = "\n${address.lowercase()}\n"

    private fun page(
        condition: String,
        parameter: Pair<String, Any>,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend> {
        val values = mutableListOf<Pair<String, Any?>>(parameter)
        var where = condition
        if (after != null) {
            where += " and (r.createdAt < :afterKey or (r.createdAt = :afterKey and r.id < :afterId))"
            values += "afterKey" to after.createdAt
            values += "afterId" to after.id
        }
        val rows =
            em.query(
                "select r from InvoiceSendRow r where $where order by r.createdAt desc, r.id desc",
                InvoiceSendRow::class.java,
                *values.toTypedArray(),
                limit = limit + 1,
            )
        return Page(rows.take(limit).map(::toDomain), rows.size > limit)
    }

    private fun toDomain(row: InvoiceSendRow) =
        InvoiceSend(
            id = row.id,
            invoiceId = row.invoiceId,
            pdfSha256 = row.pdfSha256,
            sentBy = row.sentBy,
            createdAt = row.createdAt,
            recipients = row.recipients?.split('\n')?.filter { it.isNotEmpty() },
            replyTo = row.replyTo,
            status = row.status,
            failureReason = row.failureReason,
        )

    private companion object {
        const val HOLDS = "locate(:address, lower(r.recipients)) > 0"
    }
}

internal class JpaPrintLinkStore(
    private val em: EntityManager,
) : PrintLinkStore {
    override fun add(link: PrintLink) {
        em.persist(
            PrintLinkRow(
                link.id,
                TenantContext.requireTenantId(),
                link.invoiceId,
                link.tokenHash,
                link.createdAt,
                link.expiresAt,
                link.usedAt,
            ),
        )
    }

    override fun findByHash(tokenHash: ByteArray): StoredPrintLink? =
        em.one("select r from PrintLinkRow r where r.tokenHash = :h", PrintLinkRow::class.java, "h" to tokenHash)?.let {
            val link = PrintLink(it.id, it.invoiceId, it.tokenHash, it.createdAt, it.expiresAt)
            link.usedAt = it.usedAt
            StoredPrintLink(link, it.tenantId)
        }

    override fun tryConsume(
        id: UUID,
        now: Instant,
    ): Boolean =
        em
            .createQuery("update PrintLinkRow r set r.usedAt = :now where r.id = :id and r.usedAt is null and r.expiresAt > :now")
            .setParameter("now", now)
            .setParameter("id", id)
            .executeUpdate() == 1

    override fun purge(before: Instant) {
        em.createQuery("delete from PrintLinkRow r where r.expiresAt < :before").setParameter("before", before).executeUpdate()
    }
}
