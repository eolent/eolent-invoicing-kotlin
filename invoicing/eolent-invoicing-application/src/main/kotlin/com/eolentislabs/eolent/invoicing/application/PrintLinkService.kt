package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.PrintLink
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

public data class CreatedPrintLink(
    val token: String,
    val expiresAt: Instant,
)

/**
 * The print link of a confirmed invoice or credit note (PRD I12, CN12): a one-minute, single-use credential for the printable
 * page. The secret is 256 random bits and only its SHA-256 hash is stored.
 */
public class PrintLinkService(
    private val links: PrintLinkStore,
    private val invoices: InvoiceStore,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val tenants: TenantDirectory,
) {
    private val random = SecureRandom()

    /** The link of [invoice]; a draft has none (PRD I12a). */
    public fun create(invoice: Invoice): CreatedPrintLink {
        if (invoice.isDraft) {
            conflict(if (invoice.isCreditNote) "Invoicing.CreditNote.NotConfirmed" else "Invoicing.Invoice.NotConfirmed")
        }
        return unit.run { _ ->
            val now = clock.instant()
            links.purge(now.minus(RETENTION))
            val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            val link = PrintLink(ids.next(), invoice.id, hash(token), now, now.plus(PrintLink.LIFETIME))
            links.add(link)
            CreatedPrintLink(token, link.expiresAt)
        }
    }

    /**
     * The invoice the token opens, or null (the answer is `410`): the link is single-use (PRD I12c), so of two requests at once
     * exactly one gets the invoice. Whether the row still exists never changes the answer.
     */
    public fun open(token: String): Invoice? {
        if (token.isEmpty() || token.length > MAX_TOKEN) return null
        val found = links.findByHash(hash(token)) ?: return null
        val link = found.link
        if (link.usedAt != null || !link.expiresAt.isAfter(clock.instant())) return null
        // The request has no tenant resolution of its own: the tenant of the link must exist and be active, like for any request in it.
        if (tenants.findById(found.tenantId)?.status != TenantStatus.ACTIVE) return null
        return TenantContext.inTenant(found.tenantId) {
            // Of two requests at once both load the invoice; exactly one consumes the link (one statement) and gets the page.
            document(link.invoiceId)?.takeIf { !it.isDraft && unit.run { _ -> links.tryConsume(link.id, clock.instant()) } }
        }
    }

    // An invoice, or a credit note with the number of the invoice it corrects, which its printed page names.
    private fun document(id: UUID): Invoice? =
        invoices.find(id) ?: invoices.find(id, DocumentTypes.CREDIT_NOTE)?.also { note ->
            val corrected = note.correctsInvoiceId!!
            note.correctedDocumentNumber = invoices.documentNumbers(listOf(corrected))[corrected]
        }

    private fun hash(token: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII))

    private companion object {
        const val TOKEN_BYTES = 32
        const val MAX_TOKEN = 128
        val RETENTION: Duration = Duration.ofDays(1)
    }
}
