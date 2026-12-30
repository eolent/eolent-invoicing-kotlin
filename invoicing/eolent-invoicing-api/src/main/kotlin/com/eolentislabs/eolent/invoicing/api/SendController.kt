package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.InvoiceSendService
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.application.ListPosition
import com.eolentislabs.eolent.invoicing.application.Page
import com.eolentislabs.eolent.invoicing.application.SendDocument
import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceSend
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.mail.MailLimits
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** What to send and to whom; everything may be left out, and then the customer's invoicing e-mail is used. */
public data class SendDocumentBody(
    val recipients: List<String>? = null,
    val message: String? = null,
)

/**
 * The trace of a send (PRD PD4). [recipients] is null once they were removed; `sent` means the relay accepted the message,
 * not that it arrived.
 */
public data class InvoiceSendResponse(
    val id: UUID,
    val invoiceId: UUID,
    val sentAt: Instant,
    val sentBy: UUID,
    val recipients: List<String>?,
    val pdfSha256: String,
    val status: String,
    val failureReason: String?,
)

/** The envelope of a list of sends, newest first; it has no total count, as in the .NET module. */
public data class InvoiceSendListResponse(
    val items: List<InvoiceSendResponse>,
    val nextCursor: String?,
)

private const val IDEMPOTENCY_KEY = "Idempotency-Key"

/** Sending documents by e-mail and its traces (PRD PD3 to PD5): `invoicing*Send*` of the manifest. */
@RestController
public class SendController(
    private val invoices: InvoiceService,
    private val creditNotes: CreditNoteService,
    private val sends: InvoiceSendService,
    private val renderer: ObjectProvider<InvoicePdfRenderer>,
    private val cursors: ListCursors,
) {
    @PostMapping("/api/v1/invoices/{invoiceId}/actions/send")
    @EolentOperation("invoicingInvoicesSend", idempotent = true)
    @ResponseStatus(HttpStatus.ACCEPTED)
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun sendInvoice(
        @PathVariable invoiceId: String,
        @SwaggerRequestBody(required = true) @RequestBody(required = false) body: SendDocumentBody?,
        request: HttpServletRequest,
    ): InvoiceSendResponse {
        val invoice = invoices.getRequired(id(invoiceId))
        if (invoice.isDraft) throw draft("Invoicing.Invoice.NotConfirmed")
        return send(invoice, body, request)
    }

    @PostMapping("/api/v1/credit-notes/{creditNoteId}/actions/send")
    @EolentOperation("invoicingCreditNotesSend", idempotent = true)
    @ResponseStatus(HttpStatus.ACCEPTED)
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun sendCreditNote(
        @PathVariable creditNoteId: String,
        @SwaggerRequestBody(required = true) @RequestBody(required = false) body: SendDocumentBody?,
        request: HttpServletRequest,
    ): InvoiceSendResponse {
        val note = creditNotes.getRequired(id(creditNoteId))
        if (note.isDraft) throw draft("Invoicing.CreditNote.NotConfirmed")
        return send(note, body, request)
    }

    @GetMapping("/api/v1/invoices/{invoiceId}/sends")
    @EolentOperation("invoicingInvoicesSendsList")
    @EolentList(sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun invoiceSends(
        @PathVariable invoiceId: String,
        request: ListRequest,
    ): InvoiceSendListResponse = documentSends(invoices.getRequired(id(invoiceId)).id, request)

    @GetMapping("/api/v1/credit-notes/{creditNoteId}/sends")
    @EolentOperation("invoicingCreditNotesSendsList")
    @EolentList(sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun creditNoteSends(
        @PathVariable creditNoteId: String,
        request: ListRequest,
    ): InvoiceSendListResponse = documentSends(creditNotes.getRequired(id(creditNoteId)).id, request)

    @GetMapping("/api/v1/invoice-sends")
    @EolentOperation("invoicingInvoiceSendsList")
    @EolentList(filters = [ListFilter("recipient")], sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun find(request: ListRequest): InvoiceSendListResponse {
        val address = request.single("recipient")?.toString()?.trim()
        if (address == null || !MailLimits.isAddress(address)) throw invalidParameter("filter[recipient]")
        requireNewestFirst(request)
        // The filter is part of what a cursor is bound to.
        return page(RECIPIENT_LIST, request) { after -> sends.listByRecipient(address, request.limit, after) }
    }

    @PostMapping("/api/v1/invoice-sends/{sendId}/actions/forget-recipients")
    @EolentOperation("invoicingInvoiceSendsForgetRecipients")
    public fun forgetRecipients(
        @PathVariable sendId: String,
    ): InvoiceSendResponse = show(sends.forgetRecipients(id(sendId)))

    private fun send(
        document: Invoice,
        body: SendDocumentBody?,
        request: HttpServletRequest,
    ): InvoiceSendResponse {
        // The kernel makes the key optional; a repeated e-mail cannot be taken back, so here it is required.
        if (request.getHeader(IDEMPOTENCY_KEY) == null) throw invalidParameter(IDEMPOTENCY_KEY)
        val asked = SendDocument(body?.recipients, body?.message)
        val caller = checkNotNull(TenantContext.currentCaller) { "A send has a caller." }
        return show(sends.send(document, asked, { InvoiceMail.compose(document, renderer) }, caller.id))
    }

    private fun documentSends(
        documentId: UUID,
        request: ListRequest,
    ): InvoiceSendListResponse {
        requireNewestFirst(request)
        return page(documentId.toString(), request) { after -> sends.listOfDocument(documentId, request.limit, after) }
    }

    // A cursor belongs to the list it came from, so its position names the list: the document, or the search.
    private fun page(
        list: String,
        request: ListRequest,
        load: (ListPosition?) -> Page<InvoiceSend>,
    ): InvoiceSendListResponse {
        val after =
            request.after.takeIf { it.isNotEmpty() }?.let { values ->
                if (values.size != CURSOR_PARTS || values[0] != list) throw invalidParameter("cursor")
                runCatching { ListPosition(Instant.parse(values[1]), UUID.fromString(values[2])) }.getOrNull()
                    ?: throw invalidParameter("cursor")
            }
        val page = load(after)
        val next =
            page.items.lastOrNull()?.takeIf { page.hasMore }?.let {
                cursors.encode(listOf(list) + cursorPosition(it.createdAt, it.id), request, TenantContext.currentTenantId)
            }
        return InvoiceSendListResponse(page.items.map(::show), next)
    }

    private fun show(send: InvoiceSend) =
        InvoiceSendResponse(
            send.id,
            send.invoiceId,
            send.createdAt,
            send.sentBy,
            send.recipients,
            HexFormat.of().formatHex(send.pdfSha256),
            send.status,
            send.failureReason,
        )

    private fun draft(code: String) = ModuleException(ErrorType(ErrorCode(code), 409))

    private companion object {
        const val RECIPIENT_LIST = "recipient"
        const val CURSOR_PARTS = 3
    }
}
