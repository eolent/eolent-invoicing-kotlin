package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceSend
import com.eolentislabs.eolent.invoicing.domain.SendStatuses
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.mail.MailAttachment
import com.eolentislabs.eolent.kernel.mail.MailLimits
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailQueueResult
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.mail.UnavailableMailSender
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

/** What a caller asks: the addresses, or none for the customer's invoicing e-mail, and words before the standard text. */
public data class SendDocument(
    val recipients: List<String?>? = null,
    val message: String? = null,
)

/** The e-mail of a document: the words in its print language and its PDF. */
public class SendContent(
    public val subject: String,
    public val text: String,
    /** The seller's e-mail, or null when it has none that can be answered. */
    public val replyTo: String?,
    public val fileName: String,
    public val pdf: ByteArray,
)

/**
 * Sending a confirmed invoice or credit note by e-mail with its PDF (PRD PD3 to PD5). The trace and the message are saved
 * in one unit of work, so a send that fails to save sends nothing and leaves no trace.
 */
public class InvoiceSendService(
    private val sends: InvoiceSendStore,
    private val catalog: CatalogStore,
    private val mail: MailSender,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    audit: AuditTrail? = null,
) {
    private val audit = InvoicingAudit(audit)

    private fun <T> tx(work: (Outbox) -> T): T = InvoicingTransactions.run(unit, work)

    /**
     * Sends the confirmed [document]; the caller has refused a draft. [compose] makes the words and the PDF, and may refuse
     * as the download of the PDF does.
     */
    public fun send(
        document: Invoice,
        request: SendDocument,
        compose: () -> SendContent,
        sentBy: UUID,
    ): InvoiceSend {
        if (mail is UnavailableMailSender) conflict(NOT_AVAILABLE)
        val recipients = recipients(document, request.recipients)
        val message = message(request.message)
        val content = compose()
        if (content.pdf.size > MailLimits.MAX_ATTACHMENT_BYTES) conflict("Invoicing.Send.FileTooLarge")
        val text = if (message.isEmpty()) content.text else "$message\n\n${content.text}"
        return tx { outbox ->
            val send =
                InvoiceSend(
                    id = ids.next(),
                    invoiceId = document.id,
                    pdfSha256 = MessageDigest.getInstance("SHA-256").digest(content.pdf),
                    sentBy = sentBy,
                    // As both databases keep it, so the answer and the lists say the same.
                    createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS),
                    recipients = recipients,
                    replyTo = content.replyTo,
                )
            sends.add(send)
            val queued =
                mail.queue(
                    MailMessage(
                        key = KEY_PREFIX + send.id,
                        to = recipients,
                        subject = content.subject,
                        text = text,
                        replyTo = content.replyTo,
                        attachments = listOf(MailAttachment(content.fileName, "application/pdf", content.pdf)),
                    ),
                )
            if (queued == MailQueueResult.NOT_AVAILABLE) conflict(NOT_AVAILABLE)
            audit.change(outbox, ENTITY, AuditKind.CREATE, send.id, null, snap(send, send.status, null))
            send
        }
    }

    /** The traces of one invoice or credit note, newest first. */
    public fun listOfDocument(
        invoiceId: UUID,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend> = sends.listOfInvoice(invoiceId, limit, after)

    /** The traces that hold [address], a whole address without regard to case (PRD PD5), newest first. */
    public fun listByRecipient(
        address: String,
        limit: Int,
        after: ListPosition?,
    ): Page<InvoiceSend> = sends.listByRecipient(address, limit, after)

    /** Removes the addresses of a send; the rest of the trace stays, and a repeat changes nothing (PRD PD5). */
    public fun forgetRecipients(sendId: UUID): InvoiceSend =
        tx { _ ->
            sends.forgetRecipients(sendId)
            sends.find(sendId) ?: throw NotFoundException()
        }

    /** Records what the mail module did with a queued message; a repeated report changes nothing. */
    public fun recordOutcome(
        sendId: UUID,
        sent: Boolean,
        reason: String?,
    ) {
        tx { outbox ->
            val send = sends.find(sendId)?.takeIf { it.status == SendStatuses.QUEUED }
            if (send != null) {
                val status = if (sent) SendStatuses.SENT else SendStatuses.FAILED
                // The mail module reports codes. Anything else could quote the relay, and with it an address: it is not kept.
                val failure = if (sent) null else reason?.takeIf { REASON_CODE.matches(it) }
                sends.setOutcome(sendId, status, failure)
                audit.change(
                    outbox,
                    ENTITY,
                    AuditKind.UPDATE,
                    send.id,
                    snap(send, send.status, send.failureReason),
                    snap(send, status, failure),
                )
            }
        }
    }

    private fun recipients(
        document: Invoice,
        requested: List<String?>?,
    ): List<String> {
        val given: List<String?> =
            requested
                ?: listOfNotNull(catalog.findSettings(document.customerCompanyId)?.invoicingEmail?.takeUnless { it.isBlank() })
        if (given.isEmpty()) Refusals.refuse("Invoicing.Send.NoRecipient", "recipients")
        val checked =
            given.mapIndexed { index, address ->
                val trimmed = address.orEmpty().trim()
                if (!MailLimits.isAddress(trimmed)) Refusals.invalid("recipients/$index")
                trimmed
            }
        val distinct = checked.distinctBy { it.lowercase() }
        if (distinct.size > MAX_RECIPIENTS) Refusals.invalid("recipients")
        return distinct
    }

    private fun message(value: String?): String {
        val message = value.orEmpty().trim()
        if (message.length > MAX_MESSAGE_LENGTH || message.any { it.isISOControl() && it !in "\r\n\t" }) Refusals.invalid("message")
        return message
    }

    // Never the addresses: they are erased from the trace, which an audit log would keep.
    private fun snap(
        send: InvoiceSend,
        status: String,
        failureReason: String?,
    ): ObjectNode =
        InvoicingAudit.node(
            "id" to send.id,
            "invoiceId" to send.invoiceId,
            "pdfSha256" to Base64.getEncoder().encodeToString(send.pdfSha256),
            "status" to status,
            "failureReason" to failureReason,
            "sentBy" to send.sentBy,
            "createdAt" to send.createdAt,
        )

    public companion object {
        public const val MAX_RECIPIENTS: Int = 10
        public const val MAX_MESSAGE_LENGTH: Int = 2000

        /** What the key of a queued message starts with; the id of the send follows, and no personal data. */
        public const val KEY_PREFIX: String = "invoicing:send:"

        private val REASON_CODE = Regex("[a-z][a-z0-9-]{0,49}")
        private const val ENTITY = "InvoiceSend"
        private const val NOT_AVAILABLE = "Invoicing.Send.NotAvailable"
    }
}
