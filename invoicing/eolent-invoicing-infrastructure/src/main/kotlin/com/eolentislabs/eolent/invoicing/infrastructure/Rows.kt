package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.numbering.RequiresNumber
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

// The rows of the module's tables. Tenant-scoped (Hibernate adds the tenant to every statement) and open, like every member
// of an entity, so that Hibernate can make lazy proxies. No associations: a row names another by its id and the stores
// load what a use case needs, so no statement is a surprise. The print link is the one row without a tenant filter.

@Entity
@Table(name = "invoicing_seller")
internal open class SellerRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "company_id", nullable = false) open var companyId: UUID = UUID(0, 0),
    @field:Column(name = "default_currency", nullable = false, length = 3) open var defaultCurrency: String = "",
    @field:Column(name = "accounting_currency", nullable = false, length = 3) open var accountingCurrency: String = "",
    @field:Column(name = "default_payment_term_days", nullable = false) open var defaultPaymentTermDays: Int = 0,
    @field:Column(name = "default_print_language", length = 10) open var defaultPrintLanguage: String? = null,
    @field:Column(name = "default_payment_method", nullable = false, length = 20) open var defaultPaymentMethod: String = "",
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_seller_bank_account")
internal open class BankAccountRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "seller_id", nullable = false) open var sellerId: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var name: String = "",
    @field:Column(length = 34) open var iban: String? = null,
    @field:Column(length = 11) open var swift: String? = null,
    @field:Column(name = "account_number", length = 50) open var accountNumber: String? = null,
    @field:Column(name = "is_default", nullable = false) open var isDefault: Boolean = false,
    @field:Column(name = "default_marker") open var defaultMarker: Boolean? = null,
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

@Entity
@Table(name = "invoicing_number_series")
internal open class SeriesRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "seller_id", nullable = false) open var sellerId: UUID = UUID(0, 0),
    @field:Column(name = "document_type", nullable = false, length = 20) open var documentType: String = "",
    @field:Column(nullable = false, length = 100) open var format: String = "",
    @field:Column(name = "first_counter", nullable = false) open var firstCounter: Long = 0L,
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "active_marker") open var activeMarker: Boolean? = null,
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

@Entity
@Table(name = "invoicing_tax_rate")
internal open class TaxRateRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var name: String = "",
    @field:Column(name = "rate_percent", nullable = false) open var ratePercent: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "valid_from") open var validFrom: LocalDate? = null,
    @field:Column(name = "valid_to") open var validTo: LocalDate? = null,
    @field:Column(name = "is_standard", nullable = false) open var isStandard: Boolean = false,
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_unit")
internal open class UnitRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var name: String = "",
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_product")
internal open class ProductRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 255) open var name: String = "",
    @field:Column(length = 100) open var sku: String? = null,
    @field:Column(name = "unit_id", nullable = false) open var unitId: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_customer_group")
internal open class GroupRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 255) open var name: String = "",
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_customer_settings")
internal open class SettingsRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "customer_company_id", nullable = false) open var customerCompanyId: UUID = UUID(0, 0),
    @field:Column(name = "customer_group_id") open var customerGroupId: UUID? = null,
    @field:Column(name = "invoicing_email", length = 320) open var invoicingEmail: String? = null,
    @field:Column(name = "payment_term_days") open var paymentTermDays: Int? = null,
    @field:Column(name = "credit_limit") open var creditLimit: BigDecimal? = null,
    @field:Column(name = "credit_currency", length = 3) open var creditCurrency: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_price_list")
internal open class PriceListRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 255) open var name: String = "",
    @field:Column(name = "customer_group_id", nullable = false) open var customerGroupId: UUID = UUID(0, 0),
    @field:Column(name = "valid_from") open var validFrom: LocalDate? = null,
    @field:Column(name = "valid_to") open var validTo: LocalDate? = null,
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_product_price")
internal open class PriceRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "price_list_id", nullable = false) open var priceListId: UUID = UUID(0, 0),
    @field:Column(name = "product_id", nullable = false) open var productId: UUID = UUID(0, 0),
    @field:Column(length = 3) open var currency: String? = null,
    @field:Column(name = "currency_key", nullable = false, length = 3) open var currencyKey: String = "",
    @field:Column(name = "unit_price", nullable = false) open var unitPrice: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

@Entity
@Table(name = "invoicing_invoice_line")
internal open class LineRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "invoice_id", nullable = false) open var invoiceId: UUID = UUID(0, 0),
    @field:Column(nullable = false) open var position: Int = 0,
    @field:Column(name = "corrects_line_id") open var correctsLineId: UUID? = null,
    @field:Column(name = "product_id") open var productId: UUID? = null,
    @field:Column(nullable = false, length = 1000) open var narration: String = "",
    @field:Column(nullable = false) open var quantity: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "unit_price") open var unitPrice: BigDecimal? = null,
    @field:Column(name = "tax_rate_id", nullable = false) open var taxRateId: UUID = UUID(0, 0),
    @field:Column(name = "tax_rate_percent", nullable = false) open var taxRatePercent: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "discount_percent", nullable = false) open var discountPercent: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "agreed_price", nullable = false) open var agreedPrice: Boolean = false,
    @field:Column(name = "line_total", nullable = false) open var lineTotal: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

@Entity
@Table(name = "invoicing_invoice_vat_row")
internal open class VatRowRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "invoice_id", nullable = false) open var invoiceId: UUID = UUID(0, 0),
    @field:Column(name = "rate_percent", nullable = false) open var ratePercent: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false) open var discount: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false) open var base: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false) open var vat: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false) open var total: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "base_accounting", nullable = false) open var baseAccounting: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "vat_accounting", nullable = false) open var vatAccounting: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "total_accounting", nullable = false) open var totalAccounting: BigDecimal = BigDecimal.ZERO,
) : TenantScopedEntity()

@Entity
@Table(name = "invoicing_invoice_instalment")
internal open class InstalmentRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "invoice_id", nullable = false) open var invoiceId: UUID = UUID(0, 0),
    @field:Column(name = "due_date", nullable = false) open var dueDate: LocalDate = LocalDate.EPOCH,
    @field:Column(nullable = false) open var amount: BigDecimal = BigDecimal.ZERO,
) : TenantScopedEntity()

@Entity
@Table(name = "invoicing_invoice")
internal open class InvoiceRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "document_type", nullable = false, length = 20) open var documentType: String = "",
    @field:Column(name = "corrects_invoice_id") open var correctsInvoiceId: UUID? = null,
    @field:Column(length = 1000) open var reason: String? = null,
    @field:Column(name = "credited_total", nullable = false) open var creditedTotal: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "credited_total_accounting", nullable = false)
    open var creditedTotalAccounting: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "seller_id", nullable = false) open var sellerId: UUID = UUID(0, 0),
    @field:Column(name = "customer_company_id", nullable = false) open var customerCompanyId: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 3) open var currency: String = "",
    @field:Column(name = "issue_date", nullable = false) open var issueDate: LocalDate = LocalDate.EPOCH,
    @field:Column(name = "tax_point_date", nullable = false) open var taxPointDate: LocalDate = LocalDate.EPOCH,
    @field:Column(name = "due_date", nullable = false) open var dueDate: LocalDate = LocalDate.EPOCH,
    @field:Column(name = "payment_term_days", nullable = false) open var paymentTermDays: Int = 0,
    @field:Column(name = "print_language", length = 10) open var printLanguage: String? = null,
    @field:Column(name = "is_reverse_charge", nullable = false) open var isReverseCharge: Boolean = false,
    @field:Column(name = "bank_account_id") open var bankAccountId: UUID? = null,
    @field:Column(name = "payment_method", nullable = false, length = 20) open var paymentMethod: String = "",
    @field:Column(name = "paid_at_confirmation", nullable = false) open var paidAtConfirmation: Boolean = false,
    @field:Column(name = "payment_state", length = 20) open var paymentState: String? = null,
    @field:Column(name = "paid_amount") open var paidAmount: BigDecimal? = null,
    @field:Column(name = "payment_state_version") open var paymentStateVersion: Long? = null,
    @field:Column(name = "payment_state_as_of") open var paymentStateAsOf: Instant? = null,
    @field:Column(length = 2000) open var note: String? = null,
    @field:Column(name = "discount_percent", nullable = false) open var discountPercent: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "source_module", length = 100) open var sourceModule: String? = null,
    @field:Column(name = "source_type", length = 100) open var sourceType: String? = null,
    @field:Column(name = "source_id", length = 100) open var sourceId: String? = null,
    @field:Column(name = "source_label", length = 255) open var sourceLabel: String? = null,
    @field:Column(name = "source_key", length = 64) open var sourceKey: String? = null,
    @field:Column(name = "conversion_rate", nullable = false) open var conversionRate: BigDecimal = BigDecimal.ZERO,
    @field:Column(name = "accounting_currency", length = 3) open var accountingCurrency: String? = null,
    @field:Column(nullable = false, length = 20) open var status: String = "",
    @field:Column(name = "document_number", length = 255) open var documentNumber: String? = null,
    @field:Column(name = "confirmed_at") open var confirmedAt: Instant? = null,
    @field:Column(name = "total_lines") open var totalLines: BigDecimal? = null,
    @field:Column(name = "grand_total") open var grandTotal: BigDecimal? = null,
    @field:Column(name = "total_lines_accounting") open var totalLinesAccounting: BigDecimal? = null,
    @field:Column(name = "grand_total_accounting") open var grandTotalAccounting: BigDecimal? = null,
    @field:Column @field:JdbcTypeCode(SqlTypes.JSON) open var snapshot: String? = null,
    @field:Column(name = "snapshot_source", length = 20) open var snapshotSource: String? = null,
    @field:Column(name = "legacy_number", nullable = false) open var legacyNumber: Boolean = false,
    @field:Column(name = "legacy_id", length = 100) open var legacyId: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity(),
    RequiresNumber {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    /** The domain invoice that waits for its number, if any: the unit of work asks for the key and hands the counter back. */
    @field:jakarta.persistence.Transient
    open var waiting: com.eolentislabs.eolent.invoicing.domain.Invoice? = null

    override val numberSequenceKey: String?
        get() = waiting?.numberRequest?.sequenceKey

    override fun assignNumber(counter: Long) {
        val invoice = checkNotNull(waiting) { "No invoice waits for a number." }
        invoice.assignNumber(counter)
        documentNumber = invoice.documentNumber
    }
}

@Entity
@Table(name = "invoicing_invoice_send")
internal open class InvoiceSendRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "invoice_id", nullable = false) open var invoiceId: UUID = UUID(0, 0),
    /** Every address between line feeds, so that a whole address can be searched for; null once removed. */
    @field:Column(length = 3000) open var recipients: String? = null,
    @field:Column(name = "reply_to", length = 320) open var replyTo: String? = null,
    @field:Column(name = "pdf_sha256", nullable = false, length = 32) open var pdfSha256: ByteArray = ByteArray(0),
    @field:Column(nullable = false, length = 10) open var status: String = "",
    @field:Column(name = "failure_reason", length = 50) open var failureReason: String? = null,
    @field:Column(name = "sent_by", nullable = false) open var sentBy: UUID = UUID(0, 0),
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

/** The stored PDF of a document; the key in the database is the tenant and the document. */
@Entity
@Table(name = "invoicing_issued_file")
internal open class IssuedFileRow(
    @field:Id
    @field:Column(name = "document_id")
    open var documentId: UUID = UUID(0, 0),
    @field:Column(name = "file_id", nullable = false) open var fileId: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 32) open var sha256: ByteArray = ByteArray(0),
    @field:Column(nullable = false, length = 20) open var origin: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

/** The print link row: tenant column set by the store, no tenant filter, so the hash alone finds it (ERD section 5). */
@Entity
@Table(name = "invoicing_print_link")
internal open class PrintLinkRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "tenant_id", nullable = false) open var tenantId: UUID = UUID(0, 0),
    @field:Column(name = "invoice_id", nullable = false) open var invoiceId: UUID = UUID(0, 0),
    @field:Column(name = "token_hash", nullable = false, length = 32) open var tokenHash: ByteArray = ByteArray(0),
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "expires_at", nullable = false) open var expiresAt: Instant = Instant.EPOCH,
    @field:Column(name = "used_at") open var usedAt: Instant? = null,
)
