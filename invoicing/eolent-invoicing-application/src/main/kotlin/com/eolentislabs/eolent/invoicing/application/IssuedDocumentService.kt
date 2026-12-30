package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** What a call completed and how many documents still wait (PRD IS4). */
public data class Completion(
    val completed: Int,
    val remaining: Long,
)

/** A confirmed document that lacks its copy or its stored file. */
public data class IncompleteDocument(
    val id: UUID,
    val documentType: String,
)

/** Completes documents issued before they kept their own copy (PRD IS4), a bounded batch at a time. */
public class IssuedDocumentService(
    private val invoices: InvoiceStore,
    private val issued: IssuedFileStore,
    private val copies: DocumentCopies,
    private val unit: UnitOfWork,
    audit: AuditTrail? = null,
) {
    private val audit = InvoicingAudit(audit)
    private val json = JsonMapper.builder().build()
    private val logger = System.getLogger(IssuedDocumentService::class.java.name)

    /**
     * Completes at most [MAX] documents: adds to each snapshot without a version what it lacks and, with [storeFile] (the
     * PDF package), stores the missing PDF. A value a document holds is never changed, and a second run changes nothing. A
     * document that fails is logged and stays for the next call.
     */
    public fun complete(storeFile: ((Invoice) -> Unit)?): Completion {
        val withFiles = storeFile != null
        var completed = 0
        for (item in issued.listIncomplete(withFiles, MAX)) {
            try {
                copy(item)
                storeFile?.invoke(load(item))
                completed++
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                logger.log(System.Logger.Level.WARNING, "Document ${item.id} could not be completed", failure)
            }
        }
        return Completion(completed, issued.countIncomplete(withFiles))
    }

    private fun load(item: IncompleteDocument): Invoice {
        val document = invoices.find(item.id, item.documentType) ?: notFound()
        document.correctsInvoiceId?.let { document.correctedDocumentNumber = invoices.documentNumbers(listOf(it))[it] }
        return document
    }

    private fun copy(item: IncompleteDocument) {
        InvoicingTransactions.run(unit) { outbox ->
            val document = load(item)
            val snapshot = checkNotNull(document.snapshot) { "A confirmed document has a snapshot." }
            if (!json.readTree(snapshot).has("version")) {
                val before = InvoiceAuditNodes.invoice(document)
                val invoice = document.correctsInvoiceId?.let { invoices.find(it) ?: notFound() }
                val currency = copies.accountingCurrency(document)
                val completed = copies.complete(snapshot, document, invoice, completedLater = true)
                document.accountingCurrency = currency
                document.snapshot = completed
                issued.completeSnapshot(document.id, completed, currency)
                audit.change(
                    outbox,
                    "Invoice",
                    AuditKind.UPDATE,
                    document.id,
                    before,
                    InvoiceAuditNodes.invoice(document),
                    InvoiceAuditNodes.SENSITIVE,
                )
            }
        }
    }

    public companion object {
        /** The most documents one call completes. */
        public const val MAX: Int = 100
    }
}
