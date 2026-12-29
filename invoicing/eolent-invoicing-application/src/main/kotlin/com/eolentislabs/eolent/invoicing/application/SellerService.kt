package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.SellerInfo
import com.eolentislabs.eolent.invoicing.contracts.SellerLookup
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.MasterStatuses
import com.eolentislabs.eolent.invoicing.domain.NumberSeries
import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.invoicing.domain.SellerBankAccount
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.util.UUID

/** The data of the seller events (`invoicing.seller.*`). */
public data class SellerEventData(
    val sellerId: UUID,
    val companyId: UUID,
)

/** The use cases of sellers, their bank accounts and number series (PRD S1, S2, N1), and the seller lookup (K4). */
public class SellerService(
    private val store: SellerStore,
    private val invoices: InvoiceStore,
    private val companies: CompanyLookup,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    audit: AuditTrail? = null,
) : SellerLookup {
    private val audit = InvoicingAudit(audit)

    public fun create(request: CreateSeller): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            request.validate()
            val company = companies.get(request.companyId!!)
            if (company == null) Refusals.refuse("Invoicing.Seller.CompanyNotFound", "companyId")
            if (company.status != "active") Refusals.refuse("Invoicing.Seller.CompanyNotActive", "companyId")
            store.findByCompany(company.id)?.let { Refusals.duplicate("Invoicing.Seller.AlreadyRegistered", "companyId", it) }
            val now = clock.instant()
            val seller = Seller(ids.next(), now)
            seller.companyId = company.id
            seller.defaultCurrency = request.defaultCurrency!!
            seller.accountingCurrency = request.accountingCurrency ?: request.defaultCurrency
            seller.defaultPaymentTermDays = request.defaultPaymentTermDays ?: 0
            seller.defaultPrintLanguage = request.defaultPrintLanguage
            seller.defaultPaymentMethod = request.defaultPaymentMethod ?: PaymentMethods.BANK_TRANSFER
            seller.version = newVersion()
            store.add(seller)
            audit.change(outbox, "Seller", AuditKind.CREATE, seller.id, null, snapshot(seller))
            seller
        }

    public fun getRequired(id: UUID): Seller = store.find(id) ?: notFound()

    override fun get(id: UUID): SellerInfo? = store.find(id)?.let { SellerInfo(it.id, it.accountingCurrency, it.isActive) }

    public fun list(includeDeactivated: Boolean): List<Seller> = store.list(includeDeactivated)

    public fun update(
        id: UUID,
        body: JsonNode?,
        precondition: (Seller) -> Unit,
    ): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            val seller = load(id, precondition)
            val patch = Patch.read(body, PATCH_NAMES, numbers = listOf("defaultPaymentTermDays"))
            patch.throwIfInvalid()
            val currency = patch.apply("defaultCurrency", seller.defaultCurrency)
            val accounting = patch.apply("accountingCurrency", seller.accountingCurrency)
            val term =
                if (patch.has(
                        "defaultPaymentTermDays",
                    )
                ) {
                    patch.wholeNumber("defaultPaymentTermDays")
                } else {
                    seller.defaultPaymentTermDays
                }
            val language = patch.apply("defaultPrintLanguage", seller.defaultPrintLanguage)
            val method = patch.apply("defaultPaymentMethod", seller.defaultPaymentMethod)
            if (!InvoicingRules.isCurrency(currency)) Refusals.invalid("defaultCurrency")
            if (!InvoicingRules.isCurrency(accounting)) Refusals.invalid("accountingCurrency")
            if (term == null || term !in 0..MAX_TERM_DAYS) Refusals.invalid("defaultPaymentTermDays")
            if (language != null && language.length > MAX_LANGUAGE) Refusals.invalid("defaultPrintLanguage")
            if (!PaymentMethods.isValid(method)) Refusals.invalid("defaultPaymentMethod")
            val before = snapshot(seller)
            seller.defaultCurrency = currency!!
            // Invoices from before an invoice kept its accounting currency take the seller's: keep the old one on them (PRD I1).
            if (accounting != seller.accountingCurrency) invoices.stampAccountingCurrency(seller.id, seller.accountingCurrency)
            seller.accountingCurrency = accounting!!
            seller.defaultPaymentTermDays = term
            seller.defaultPrintLanguage = language?.takeIf { it.isNotBlank() }
            seller.defaultPaymentMethod = method!!
            touch(outbox, seller, before)
            seller
        }

    public fun deactivate(
        id: UUID,
        precondition: (Seller) -> Unit,
    ): Seller = setActive(id, false, precondition)

    public fun reactivate(
        id: UUID,
        precondition: (Seller) -> Unit,
    ): Seller = setActive(id, true, precondition)

    private fun setActive(
        id: UUID,
        active: Boolean,
        precondition: (Seller) -> Unit,
    ): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            val seller = load(id, precondition)
            if (seller.isActive != active) {
                val before = snapshot(seller)
                seller.status = if (active) MasterStatuses.ACTIVE else MasterStatuses.DEACTIVATED
                touch(outbox, seller, before)
                outbox.publish(if (active) REACTIVATED else DEACTIVATED, SellerEventData(seller.id, seller.companyId), seller.id.toString())
            }
            seller
        }

    /** Adds a bank account; the first one, or one sent as default, is the default account (PRD S2). Answers with the seller. */
    public fun addBankAccount(
        id: UUID,
        request: CreateBankAccount,
        precondition: (Seller) -> Unit,
    ): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            val seller = load(id, precondition)
            request.validate()
            val account = SellerBankAccount(ids.next(), seller.id, clock.instant())
            account.name = request.name!!.trim()
            account.iban =
                request.iban
                    ?.takeIf { it.isNotBlank() }
                    ?.replace(" ", "")
                    ?.uppercase()
            account.swift =
                request.swift
                    ?.takeIf { it.isNotBlank() }
                    ?.trim()
                    ?.uppercase()
            account.accountNumber = request.accountNumber?.takeIf { it.isNotBlank() }?.trim()
            val makeDefault = seller.bankAccounts.isEmpty() || request.isDefault
            clearDefault(seller, makeDefault)
            account.setDefault(makeDefault)
            seller.bankAccounts.add(account)
            audit.change(outbox, "SellerBankAccount", AuditKind.CREATE, account.id, null, snapshot(account))
            touch(outbox, seller, snapshot(seller), auditSeller = false)
            seller
        }

    public fun makeDefault(
        id: UUID,
        accountId: UUID,
        precondition: (Seller) -> Unit,
    ): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            val seller = load(id, precondition)
            val account = seller.bankAccounts.singleOrNull { it.id == accountId } ?: notFound()
            if (!account.isDefault) {
                clearDefault(seller, true)
                account.setDefault(true)
                touch(outbox, seller, snapshot(seller), auditSeller = false)
            }
            seller
        }

    public fun removeBankAccount(
        id: UUID,
        accountId: UUID,
        precondition: (Seller) -> Unit,
    ): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            val seller = load(id, precondition)
            val account = seller.bankAccounts.singleOrNull { it.id == accountId } ?: notFound()
            if (invoices.bankAccountUsed(accountId)) Refusals.refuse("Invoicing.Seller.BankAccountInUse", "accountId")
            val wasDefault = account.isDefault
            seller.bankAccounts.remove(account)
            audit.change(outbox, "SellerBankAccount", AuditKind.DELETE, account.id, snapshot(account), null)
            if (wasDefault && seller.bankAccounts.isNotEmpty()) {
                // The removal is saved first: the promoted account takes the flag only when the old row is gone.
                store.save(seller)
                store.flush()
                seller.bankAccounts
                    .sortedWith(compareBy({ it.createdAt }, { it.id }))
                    .first()
                    .setDefault(true)
            }
            touch(outbox, seller, snapshot(seller), auditSeller = false)
            seller
        }

    /** Adds a new series for the seller's invoices or credit notes and retires the active one of that type (PRD N1). */
    public fun addSeries(
        id: UUID,
        request: CreateSeries,
        precondition: (Seller) -> Unit,
    ): Seller =
        InvoicingTransactions.run(unit) { outbox ->
            val seller = load(id, precondition)
            request.validate()
            val type = request.documentType ?: DocumentTypes.INVOICE
            // The numbers of a format belong to one series for ever, whatever the types: a second series of the same seller with
            // the same format would start its own counter and reissue numbers, which the unique number forbids (PRD N1, N3).
            if (seller.series.any { it.format == request.format }) {
                Refusals.refuse("Invoicing.Series.FormatUsed", "format")
            }
            seller.activeSeries(type)?.let {
                it.retire()
                store.save(seller)
                store.flush()
            }
            val series = NumberSeries(ids.next(), seller.id, clock.instant())
            series.documentType = type
            series.format = request.format!!
            series.firstCounter = request.firstCounter!!
            seller.series.add(series)
            audit.change(outbox, "NumberSeries", AuditKind.CREATE, series.id, null, snapshot(series))
            touch(outbox, seller, snapshot(seller), auditSeller = false)
            seller
        }

    private fun clearDefault(
        seller: Seller,
        needed: Boolean,
    ) {
        val current = seller.bankAccounts.firstOrNull { it.isDefault }
        if (needed && current != null) {
            current.setDefault(false)
            store.save(seller)
            store.flush()
        }
    }

    private fun load(
        id: UUID,
        precondition: (Seller) -> Unit,
    ): Seller = getRequired(id).also(precondition)

    private fun touch(
        outbox: Outbox,
        seller: Seller,
        before: ObjectNode,
        auditSeller: Boolean = true,
    ) {
        seller.updatedAt = clock.instant()
        seller.version = newVersion()
        store.save(seller)
        if (auditSeller) audit.change(outbox, "Seller", AuditKind.UPDATE, seller.id, before, snapshot(seller))
    }

    public companion object {
        public const val DEACTIVATED: String = "invoicing.seller.deactivated"
        public const val REACTIVATED: String = "invoicing.seller.reactivated"
        private const val MAX_TERM_DAYS = 3650
        private const val MAX_LANGUAGE = 10
        private val PATCH_NAMES =
            listOf("defaultCurrency", "accountingCurrency", "defaultPaymentTermDays", "defaultPrintLanguage", "defaultPaymentMethod")

        internal fun snapshot(s: Seller): ObjectNode =
            InvoicingAudit.node(
                "id" to s.id,
                "companyId" to s.companyId,
                "defaultCurrency" to s.defaultCurrency,
                "accountingCurrency" to s.accountingCurrency,
                "defaultPaymentTermDays" to s.defaultPaymentTermDays,
                "defaultPrintLanguage" to s.defaultPrintLanguage,
                "defaultPaymentMethod" to s.defaultPaymentMethod,
                "status" to s.status,
                "createdAt" to s.createdAt,
            )

        internal fun snapshot(a: SellerBankAccount): ObjectNode =
            InvoicingAudit.node(
                "id" to a.id,
                "sellerId" to a.sellerId,
                "name" to a.name,
                "iban" to a.iban,
                "swift" to a.swift,
                "accountNumber" to a.accountNumber,
                "isDefault" to a.isDefault,
                "createdAt" to a.createdAt,
            )

        internal fun snapshot(n: NumberSeries): ObjectNode =
            InvoicingAudit.node(
                "id" to n.id,
                "sellerId" to n.sellerId,
                "documentType" to n.documentType,
                "format" to n.format,
                "firstCounter" to n.firstCounter,
                "status" to n.status,
                "createdAt" to n.createdAt,
            )
    }
}
