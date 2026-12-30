package com.eolentislabs.eolent.invoicing.domain

import java.time.Instant
import java.util.UUID

/** The states of a send (PRD PD4); the mail module reports the last two. */
public object SendStatuses {
    public const val QUEUED: String = "queued"
    public const val SENT: String = "sent"
    public const val FAILED: String = "failed"
}

/**
 * The trace of one sending of an invoice or credit note by e-mail (PRD PD4): who sent it, when, to whom, the SHA-256 of
 * the file and what became of it. The message itself and the file are not kept.
 */
public class InvoiceSend(
    public val id: UUID,
    /** The invoice or credit note. */
    public val invoiceId: UUID,
    public val pdfSha256: ByteArray,
    public val sentBy: UUID,
    public val createdAt: Instant,
    /** The addresses, personal data; null once removed (PRD PD5). */
    public val recipients: List<String>?,
    /** The seller's address that answers go to, if it has one. */
    public val replyTo: String?,
    public val status: String = SendStatuses.QUEUED,
    /** Why the mail module gave up, when [status] is failed. */
    public val failureReason: String? = null,
)
