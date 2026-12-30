package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

/**
 * The PDF of a confirmed invoice or credit note (`invoicingInvoicesPdf`, `invoicingCreditNotesPdf`, PRD PD1): the
 * stored file (IS3), never cached and never guessed to be anything else. Without the PDF package the answer is
 * `409 Invoicing.Pdf.NotAvailable`.
 */
@RestController
public class PdfController(
    private val invoices: InvoiceService,
    private val creditNotes: CreditNoteService,
    private val pdfs: DocumentPdfs,
) {
    @GetMapping("/api/v1/invoices/{invoiceId}/pdf")
    @EolentOperation("invoicingInvoicesPdf")
    @ApiResponse(responseCode = "200", content = [Content()])
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun invoice(
        @PathVariable invoiceId: String,
    ): ResponseEntity<ByteArray> {
        val invoice = invoices.getRequired(id(invoiceId))
        if (invoice.isDraft) throw refusal("Invoicing.Invoice.NotConfirmed")
        return file(invoice)
    }

    @GetMapping("/api/v1/credit-notes/{creditNoteId}/pdf")
    @EolentOperation("invoicingCreditNotesPdf")
    @ApiResponse(responseCode = "200", content = [Content()])
    @ApiResponse(
        responseCode = "409",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun creditNote(
        @PathVariable creditNoteId: String,
    ): ResponseEntity<ByteArray> {
        val note = creditNotes.getRequired(id(creditNoteId))
        if (note.isDraft) throw refusal("Invoicing.CreditNote.NotConfirmed")
        return file(note)
    }

    private fun file(document: Invoice): ResponseEntity<ByteArray> {
        val pdf = pdfs.bytes(document)
        val name = fileName(checkNotNull(document.documentNumber))
        val disposition = ContentDisposition.attachment()
        // A name outside ASCII is sent in the form of RFC 8187.
        if (name.all { it.code < ASCII_END }) disposition.filename(name) else disposition.filename(name, Charsets.UTF_8)
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_PDF)
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .cacheControl(CacheControl.noStore().cachePrivate())
            .body(pdf)
    }

    internal companion object {
        private const val ASCII_END = 128

        // Refused by a file system of Windows, macOS or Linux; control characters are refused too.
        private const val REFUSED = "/\\:*?\"<>|"

        /** The document number with what a file system refuses replaced by a dash, and `.pdf`. */
        fun fileName(documentNumber: String): String {
            val name =
                documentNumber
                    .map { if (it.isISOControl() || it in REFUSED) '-' else it }
                    .joinToString("")
                    .trim()
                    .trimEnd('.')
            return name.ifEmpty { "document" } + ".pdf"
        }
    }
}
