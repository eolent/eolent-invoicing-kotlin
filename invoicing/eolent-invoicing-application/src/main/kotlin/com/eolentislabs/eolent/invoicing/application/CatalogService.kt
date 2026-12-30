package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.invoicing.domain.CustomerGroup
import com.eolentislabs.eolent.invoicing.domain.CustomerSetting
import com.eolentislabs.eolent.invoicing.domain.MasterStatuses
import com.eolentislabs.eolent.invoicing.domain.MeasurementUnit
import com.eolentislabs.eolent.invoicing.domain.PriceList
import com.eolentislabs.eolent.invoicing.domain.PriceResolver
import com.eolentislabs.eolent.invoicing.domain.Product
import com.eolentislabs.eolent.invoicing.domain.ProductPrice
import com.eolentislabs.eolent.invoicing.domain.ResolvedPrice
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * The use cases of the catalog: units, products, customer groups and their settings, price lists and prices (PRD C1, C2, U1,
 * P1 to P5). Each change takes the version the caller saw through [precondition], which runs on the loaded record.
 */
@Suppress("TooManyFunctions")
public class CatalogService(
    private val store: CatalogStore,
    private val companies: CompanyLookup,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val sends: InvoiceSendStore,
    audit: AuditTrail? = null,
) {
    private val audit = InvoicingAudit(audit)

    private fun <T> tx(work: (Outbox) -> T): T = InvoicingTransactions.run(unit, work)

    // --- units ---------------------------------------------------------------------------------------------------------

    public fun createUnit(name: String?): MeasurementUnit =
        tx { outbox ->
            val text = cleanName(name, 100)
            refuse(store.findUnitByName(text), null, "Invoicing.Unit.NameExists")
            val created = MeasurementUnit(ids.next(), clock.instant())
            created.name = text
            created.version = newVersion()
            store.add(created)
            audit.change(outbox, "Unit", AuditKind.CREATE, created.id, null, snap(created))
            created
        }

    public fun getUnit(id: UUID): MeasurementUnit = store.findUnit(id) ?: notFound()

    public fun listUnits(includeDeactivated: Boolean): List<MeasurementUnit> = store.listUnits(includeDeactivated)

    public fun renameUnit(
        id: UUID,
        body: JsonNode?,
        precondition: (MeasurementUnit) -> Unit,
    ): MeasurementUnit =
        tx { outbox ->
            val target = getUnit(id).also(precondition)
            val patch = Patch.read(body, listOf("name"))
            patch.throwIfInvalid()
            val text = cleanName(patch.apply("name", target.name), 100)
            refuse(store.findUnitByName(text), target.id, "Invoicing.Unit.NameExists")
            val before = snap(target)
            target.name = text
            target.updatedAt = clock.instant()
            target.version = newVersion()
            store.save(target)
            audit.change(outbox, "Unit", AuditKind.UPDATE, target.id, before, snap(target))
            target
        }

    public fun setUnitActive(
        id: UUID,
        active: Boolean,
        precondition: (MeasurementUnit) -> Unit,
    ): MeasurementUnit =
        tx { outbox ->
            val target = getUnit(id).also(precondition)
            if (target.isActive != active) {
                if (!active && store.countActiveProductsOfUnit(target.id) > 0) Refusals.refuse("Invoicing.Unit.InUse", "unitId")
                val before = snap(target)
                target.status = status(active)
                target.updatedAt = clock.instant()
                target.version = newVersion()
                store.save(target)
                audit.change(outbox, "Unit", AuditKind.UPDATE, target.id, before, snap(target))
            }
            target
        }

    // --- products ------------------------------------------------------------------------------------------------------

    public fun createProduct(
        name: String?,
        sku: String?,
        unitId: UUID?,
    ): Product =
        tx { outbox ->
            val text = cleanName(name, 255)
            val skuText = sku(sku)
            requireUnit(unitId)
            if (skuText != null) refuse(store.findProductBySku(skuText), null, "Invoicing.Product.SkuExists", "sku")
            val product = Product(ids.next(), clock.instant())
            product.name = text
            product.sku = skuText
            product.unitId = unitId!!
            product.version = newVersion()
            store.add(product)
            audit.change(outbox, "Product", AuditKind.CREATE, product.id, null, snap(product))
            product
        }

    public fun getProduct(id: UUID): Product = store.findProduct(id) ?: notFound()

    public fun findProduct(id: UUID): Product? = store.findProduct(id)

    public fun listProducts(
        includeDeactivated: Boolean,
        text: String?,
        limit: Int,
    ): List<Product> = store.listProducts(includeDeactivated, text, limit)

    public fun updateProduct(
        id: UUID,
        body: JsonNode?,
        precondition: (Product) -> Unit,
    ): Product =
        tx { outbox ->
            val product = getProduct(id).also(precondition)
            val patch = Patch.read(body, listOf("name", "sku", "unitId"))
            patch.throwIfInvalid()
            val name = cleanName(patch.apply("name", product.name), 255)
            val sku = sku(patch.apply("sku", product.sku))
            val unitId = if (patch.has("unitId")) patch.id("unitId") else product.unitId
            if (unitId != product.unitId) requireUnit(unitId)
            if (sku != null && sku != product.sku) refuse(store.findProductBySku(sku), product.id, "Invoicing.Product.SkuExists", "sku")
            val before = snap(product)
            product.name = name
            product.sku = sku
            product.unitId = unitId!!
            product.updatedAt = clock.instant()
            product.version = newVersion()
            store.save(product)
            audit.change(outbox, "Product", AuditKind.UPDATE, product.id, before, snap(product))
            product
        }

    public fun setProductActive(
        id: UUID,
        active: Boolean,
        precondition: (Product) -> Unit,
    ): Product =
        tx { outbox ->
            val product = getProduct(id).also(precondition)
            if (product.isActive != active) {
                val before = snap(product)
                product.status = status(active)
                product.updatedAt = clock.instant()
                product.version = newVersion()
                store.save(product)
                audit.change(outbox, "Product", AuditKind.UPDATE, product.id, before, snap(product))
            }
            product
        }

    // --- customer groups and customer settings -------------------------------------------------------------------------

    public fun createGroup(name: String?): CustomerGroup =
        tx { outbox ->
            val text = cleanName(name, 255)
            refuse(store.findGroupByName(text), null, "Invoicing.CustomerGroup.NameExists")
            val group = CustomerGroup(ids.next(), clock.instant())
            group.name = text
            group.version = newVersion()
            store.add(group)
            audit.change(outbox, "CustomerGroup", AuditKind.CREATE, group.id, null, snap(group))
            group
        }

    public fun getGroup(id: UUID): CustomerGroup = store.findGroup(id) ?: notFound()

    public fun listGroups(includeDeactivated: Boolean): List<CustomerGroup> = store.listGroups(includeDeactivated)

    public fun renameGroup(
        id: UUID,
        body: JsonNode?,
        precondition: (CustomerGroup) -> Unit,
    ): CustomerGroup =
        tx { outbox ->
            val group = getGroup(id).also(precondition)
            val patch = Patch.read(body, listOf("name"))
            patch.throwIfInvalid()
            val text = cleanName(patch.apply("name", group.name), 255)
            refuse(store.findGroupByName(text), group.id, "Invoicing.CustomerGroup.NameExists")
            val before = snap(group)
            group.name = text
            group.updatedAt = clock.instant()
            group.version = newVersion()
            store.save(group)
            audit.change(outbox, "CustomerGroup", AuditKind.UPDATE, group.id, before, snap(group))
            group
        }

    public fun setGroupActive(
        id: UUID,
        active: Boolean,
        precondition: (CustomerGroup) -> Unit,
    ): CustomerGroup =
        tx { outbox ->
            val group = getGroup(id).also(precondition)
            if (group.isActive != active) {
                if (!active && store.groupIsUsed(group.id)) Refusals.refuse("Invoicing.CustomerGroup.InUse", "groupId")
                val before = snap(group)
                group.status = status(active)
                group.updatedAt = clock.instant()
                group.version = newVersion()
                store.save(group)
                audit.change(outbox, "CustomerGroup", AuditKind.UPDATE, group.id, before, snap(group))
            }
            group
        }

    public fun getSettings(customerCompanyId: UUID): CustomerSetting? = store.findSettings(customerCompanyId)

    /**
     * Sets the group and the invoicing e-mail of a customer; the first call creates the settings (PRD C1). With [terms]
     * the payment term and the credit limit are set too (CL1, CL2), otherwise they stay as they are; [terms] gets the
     * stored settings, so that a caller can keep the ones it does not change.
     */
    public fun setSettings(
        customerCompanyId: UUID,
        groupId: UUID?,
        email: String?,
        terms: ((CustomerSetting?) -> CustomerTerms)? = null,
        precondition: (CustomerSetting?) -> Unit = {},
    ): CustomerSetting =
        tx { outbox ->
            // Only for a company that exists and is not erased (PRD C1); a deactivated one may still be set up.
            val company = companies.get(customerCompanyId) ?: notFound()
            if (company.isErased) Refusals.refuse("Invoicing.Invoice.CustomerNotActive", "customerCompanyId")
            val address = email?.trim()?.takeIf { it.isNotEmpty() }
            if (address != null && (address.length > MAX_EMAIL || '@' !in address)) Refusals.invalid("invoicingEmail")
            if (groupId != null && store.findGroup(groupId)?.isActive != true) {
                Refusals.refuse("Invoicing.CustomerGroup.NotFound", "customerGroupId")
            }
            val existing = store.findSettings(customerCompanyId)
            precondition(existing)
            val changed = terms?.invoke(existing)?.also { it.validate() }
            val now = clock.instant()
            val settings = existing ?: CustomerSetting(ids.next(), customerCompanyId, now)
            val before = existing?.let { snap(it) }
            settings.customerGroupId = groupId
            settings.invoicingEmail = address
            if (changed != null) {
                settings.paymentTermDays = changed.paymentTermDays
                settings.creditLimit = changed.creditLimit
                settings.creditCurrency = changed.creditCurrency
            }
            settings.updatedAt = now
            settings.version = newVersion()
            if (existing == null) store.add(settings) else store.save(settings)
            audit.change(
                outbox,
                "CustomerSetting",
                if (existing == null) AuditKind.CREATE else AuditKind.UPDATE,
                settings.id,
                before,
                snap(settings),
                listOf("invoicingEmail"),
            )
            settings
        }

    /**
     * Removes the invoicing e-mail of an erased company and the addresses its documents were sent to, and keeps its group
     * (PRD C1, PD5); nothing to do is not an error.
     */
    public fun eraseCustomer(customerCompanyId: UUID) {
        tx { outbox ->
            sends.forgetRecipientsOfCustomer(customerCompanyId)
            val settings = store.findSettings(customerCompanyId)
            if (settings?.invoicingEmail != null) {
                val before = snap(settings)
                settings.invoicingEmail = null
                settings.updatedAt = clock.instant()
                settings.version = newVersion()
                store.save(settings)
                val after = snap(settings)
                audit.change(outbox, "CustomerSetting", AuditKind.UPDATE, settings.id, before, after, listOf("invoicingEmail"))
            }
        }
    }

    // --- price lists and prices ----------------------------------------------------------------------------------------

    public fun createPriceList(
        name: String?,
        groupId: UUID?,
        validFrom: LocalDate?,
        validTo: LocalDate?,
    ): PriceList =
        tx { outbox ->
            val text = cleanName(name, 255)
            requireGroup(groupId)
            checkPeriod(validFrom, validTo)
            val list = PriceList(ids.next(), clock.instant())
            list.name = text
            list.customerGroupId = groupId!!
            list.validFrom = validFrom
            list.validTo = validTo
            list.version = newVersion()
            store.add(list)
            audit.change(outbox, "PriceList", AuditKind.CREATE, list.id, null, snap(list))
            list
        }

    public fun getPriceList(id: UUID): PriceList = store.findPriceList(id) ?: notFound()

    public fun listPriceLists(includeDeactivated: Boolean): List<PriceList> = store.listPriceLists(includeDeactivated)

    public fun updatePriceList(
        id: UUID,
        body: JsonNode?,
        precondition: (PriceList) -> Unit,
    ): PriceList =
        tx { outbox ->
            val list = getPriceList(id).also(precondition)
            val patch = Patch.read(body, listOf("name", "customerGroupId", "validFrom", "validTo"))
            patch.throwIfInvalid()
            val name = cleanName(patch.apply("name", list.name), 255)
            val group = if (patch.has("customerGroupId")) patch.id("customerGroupId") else list.customerGroupId
            val from = if (patch.has("validFrom")) patch.date("validFrom") else list.validFrom
            val to = if (patch.has("validTo")) patch.date("validTo") else list.validTo
            if (group != list.customerGroupId) requireGroup(group)
            checkPeriod(from, to)
            val before = snap(list)
            list.name = name
            list.customerGroupId = group!!
            list.validFrom = from
            list.validTo = to
            list.updatedAt = clock.instant()
            list.version = newVersion()
            store.save(list)
            audit.change(outbox, "PriceList", AuditKind.UPDATE, list.id, before, snap(list))
            list
        }

    public fun setPriceListActive(
        id: UUID,
        active: Boolean,
        precondition: (PriceList) -> Unit,
    ): PriceList =
        tx { outbox ->
            val list = getPriceList(id).also(precondition)
            if (list.isActive != active) {
                val before = snap(list)
                list.status = status(active)
                list.updatedAt = clock.instant()
                list.version = newVersion()
                store.save(list)
                audit.change(outbox, "PriceList", AuditKind.UPDATE, list.id, before, snap(list))
            }
            list
        }

    public fun deletePriceList(
        id: UUID,
        precondition: (PriceList) -> Unit,
    ): Unit =
        tx { outbox ->
            val list = getPriceList(id).also(precondition)
            if (store.priceListHasPrices(list.id)) Refusals.refuse("Invoicing.PriceList.HasPrices", "priceListId")
            store.remove(list)
            audit.change(outbox, "PriceList", AuditKind.DELETE, list.id, snap(list), null)
        }

    public fun listPrices(priceListId: UUID): List<ProductPrice> = store.listPrices(priceListId)

    public fun createPrice(
        priceListId: UUID,
        productId: UUID?,
        currency: String?,
        unitPrice: BigDecimal?,
    ): ProductPrice =
        tx { outbox ->
            getPriceList(priceListId)
            val code = checkPrice(unitPrice, currency)
            if (productId == null || store.findProduct(productId) == null) Refusals.refuse("Invoicing.Price.ProductNotFound", "productId")
            refuse(
                store.findPriceKey(priceListId, productId, code ?: ProductPrice.ANY_CURRENCY),
                null,
                "Invoicing.Price.Exists",
                "currency",
            )
            val price = ProductPrice(ids.next(), priceListId, productId, clock.instant())
            price.unitPrice = unitPrice!!
            price.setCurrency(code)
            price.version = newVersion()
            store.add(price)
            audit.change(outbox, "ProductPrice", AuditKind.CREATE, price.id, null, snap(price))
            price
        }

    public fun getPrice(id: UUID): ProductPrice = store.findPrice(id) ?: notFound()

    public fun updatePrice(
        id: UUID,
        body: JsonNode?,
        precondition: (ProductPrice) -> Unit,
    ): ProductPrice =
        tx { outbox ->
            val price = getPrice(id).also(precondition)
            val patch = Patch.read(body, listOf("unitPrice", "currency"), numbers = listOf("unitPrice"))
            patch.throwIfInvalid()
            val amount = if (patch.has("unitPrice")) patch.number("unitPrice") else price.unitPrice
            val currency = checkPrice(amount, if (patch.has("currency")) patch.get("currency") else price.currency)
            if ((currency ?: ProductPrice.ANY_CURRENCY) != price.currencyKey) {
                refuse(
                    store.findPriceKey(price.priceListId, price.productId, currency ?: ProductPrice.ANY_CURRENCY),
                    price.id,
                    "Invoicing.Price.Exists",
                    "currency",
                )
            }
            val before = snap(price)
            price.unitPrice = amount!!
            price.setCurrency(currency)
            price.updatedAt = clock.instant()
            price.version = newVersion()
            store.save(price)
            audit.change(outbox, "ProductPrice", AuditKind.UPDATE, price.id, before, snap(price))
            price
        }

    public fun deletePrice(
        id: UUID,
        precondition: (ProductPrice) -> Unit,
    ): Unit =
        tx { outbox ->
            val price = getPrice(id).also(precondition)
            store.remove(price)
            audit.change(outbox, "ProductPrice", AuditKind.DELETE, price.id, snap(price), null)
        }

    /** The price list price for the customer's group on [day] (PRD P4, P5), or null when none applies. */
    public fun resolve(
        customerCompanyId: UUID,
        productId: UUID,
        day: LocalDate,
        currency: String,
    ): ResolvedPrice? {
        val group = store.findSettings(customerCompanyId)?.customerGroupId ?: return null
        return PriceResolver.resolve(store.listPricesOfProduct(productId), group, day, currency)
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    private fun status(active: Boolean) = if (active) MasterStatuses.ACTIVE else MasterStatuses.DEACTIVATED

    private fun cleanName(
        name: String?,
        max: Int,
    ): String {
        val text = name?.trim()
        if (text.isNullOrEmpty() || text.length > max) Refusals.invalid("name")
        return text
    }

    private fun sku(sku: String?): String? {
        val text = sku?.trim()
        if (text.isNullOrEmpty()) return null
        if (text.length > MAX_SKU) Refusals.invalid("sku")
        return text
    }

    private fun checkPrice(
        amount: BigDecimal?,
        currency: String?,
    ): String? {
        if (amount == null || amount.signum() < 0 || !AmountLimits.holds(amount) || !InvoicingRules.decimals(amount, 2)) {
            Refusals.invalid("unitPrice")
        }
        if (currency.isNullOrBlank()) return null
        if (!InvoicingRules.isCurrency(currency)) Refusals.invalid("currency")
        return currency
    }

    private fun checkPeriod(
        from: LocalDate?,
        to: LocalDate?,
    ) {
        if (from != null && to != null && from.isAfter(to)) Refusals.invalid("validTo")
    }

    private fun refuse(
        existing: UUID?,
        self: UUID?,
        code: String,
        field: String = "name",
    ) {
        if (existing != null && existing != self) Refusals.duplicate(code, field, existing)
    }

    private fun requireUnit(unitId: UUID?) {
        if (unitId == null || store.findUnit(unitId)?.isActive != true) Refusals.refuse("Invoicing.Product.UnitNotActive", "unitId")
    }

    private fun requireGroup(groupId: UUID?) {
        if (groupId == null ||
            store.findGroup(groupId)?.isActive != true
        ) {
            Refusals.refuse("Invoicing.CustomerGroup.NotFound", "customerGroupId")
        }
    }

    private companion object {
        const val MAX_EMAIL = 320
        const val MAX_SKU = 100

        fun snap(u: MeasurementUnit): ObjectNode =
            InvoicingAudit.node(
                "id" to u.id,
                "name" to u.name,
                "status" to u.status,
                "createdAt" to u.createdAt,
            )

        fun snap(p: Product): ObjectNode =
            InvoicingAudit.node(
                "id" to p.id,
                "name" to p.name,
                "sku" to p.sku,
                "unitId" to p.unitId,
                "status" to p.status,
                "createdAt" to p.createdAt,
            )

        fun snap(g: CustomerGroup): ObjectNode =
            InvoicingAudit.node("id" to g.id, "name" to g.name, "status" to g.status, "createdAt" to g.createdAt)

        fun snap(s: CustomerSetting): ObjectNode =
            InvoicingAudit.node(
                "id" to s.id,
                "customerCompanyId" to s.customerCompanyId,
                "customerGroupId" to s.customerGroupId,
                "invoicingEmail" to s.invoicingEmail,
                "paymentTermDays" to s.paymentTermDays,
                "creditLimit" to s.creditLimit?.toPlainString(),
                "creditCurrency" to s.creditCurrency,
                "createdAt" to s.createdAt,
            )

        fun snap(l: PriceList): ObjectNode =
            InvoicingAudit.node(
                "id" to l.id,
                "name" to l.name,
                "customerGroupId" to l.customerGroupId,
                "validFrom" to l.validFrom,
                "validTo" to l.validTo,
                "status" to l.status,
                "createdAt" to l.createdAt,
            )

        fun snap(p: ProductPrice): ObjectNode =
            InvoicingAudit.node(
                "id" to p.id,
                "priceListId" to p.priceListId,
                "productId" to p.productId,
                "currency" to p.currency,
                "unitPrice" to p.unitPrice.toPlainString(),
                "createdAt" to p.createdAt,
            )
    }
}
