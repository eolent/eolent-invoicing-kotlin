package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.application.PrintLinkService
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.support.ServletUriComponentsBuilder

/**
 * The printable invoice and credit note and their print links (`invoicingInvoicesPrint`, `invoicingInvoicesPrintLinkCreate`,
 * `invoicingCreditNotesPrint`, `invoicingCreditNotesPrintLinkCreate`, `invoicingPrintLinksOpen`).
 */
@RestController
public class PrintController(
    private val invoices: InvoiceService,
    private val creditNotes: CreditNoteService,
    private val links: PrintLinkService,
    @Value("\${eolent.invoicing.public-base-url:}") private val publicBaseUrl: String,
) {
    private val html = MediaType("text", "html", Charsets.UTF_8)

    @GetMapping("/api/v1/invoices/{invoiceId}/print")
    @EolentOperation("invoicingInvoicesPrint")
    @ApiResponse(responseCode = "200", content = [Content()])
    public fun print(
        @PathVariable invoiceId: String,
    ): ResponseEntity<String> {
        val invoice = invoices.getRequired(id(invoiceId))
        if (invoice.isDraft) throw ModuleException(ErrorType(ErrorCode("Invoicing.Invoice.NotConfirmed"), 409))
        return ResponseEntity.ok().contentType(html).body(InvoicePrint.render(invoice))
    }

    @PostMapping("/api/v1/invoices/{invoiceId}/print-link")
    @EolentOperation("invoicingInvoicesPrintLinkCreate")
    @ResponseStatus(HttpStatus.CREATED)
    public fun createLink(
        @PathVariable invoiceId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PrintLinkResponse = created(invoices.getRequired(id(invoiceId)), request, response)

    @GetMapping("/api/v1/credit-notes/{creditNoteId}/print")
    @EolentOperation("invoicingCreditNotesPrint")
    @ApiResponse(responseCode = "200", content = [Content()])
    public fun printCreditNote(
        @PathVariable creditNoteId: String,
    ): ResponseEntity<String> {
        val note = creditNotes.getRequired(id(creditNoteId))
        if (note.isDraft) throw ModuleException(ErrorType(ErrorCode("Invoicing.CreditNote.NotConfirmed"), 409))
        return ResponseEntity.ok().contentType(html).body(InvoicePrint.render(note))
    }

    @PostMapping("/api/v1/credit-notes/{creditNoteId}/print-link")
    @EolentOperation("invoicingCreditNotesPrintLinkCreate")
    @ResponseStatus(HttpStatus.CREATED)
    public fun createCreditNoteLink(
        @PathVariable creditNoteId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PrintLinkResponse = created(creditNotes.getRequired(id(creditNoteId)), request, response)

    private fun created(
        document: Invoice,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): PrintLinkResponse {
        val link = links.create(document)
        // The public address of the API: configured behind a proxy that does not forward the host reliably, else the request's own.
        val origin =
            publicBaseUrl.trim().takeIf { it.isNotEmpty() }?.trimEnd('/')
                ?: ServletUriComponentsBuilder.fromContextPath(request).build().toUriString()
        response.setHeader("Cache-Control", CacheControl.noStore().headerValue)
        return PrintLinkResponse("$origin/api/v1/print/${link.token}", link.expiresAt)
    }

    // The page of a print link (PRD I12): no credential but the link, no script, no frames, no outside resources, never cached,
    // no referrer. Nothing here logs the link.
    @GetMapping("/api/v1/print/{token}")
    @EolentOperation("invoicingPrintLinksOpen")
    @ApiResponse(responseCode = "200", content = [Content()])
    @ApiResponse(
        responseCode = "410",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun open(
        @PathVariable token: String,
    ): ResponseEntity<String> {
        val invoice = links.open(token) ?: return gone()
        return ResponseEntity
            .ok()
            .contentType(html)
            .cacheControl(CacheControl.noStore())
            .header("Content-Security-Policy", CSP)
            .header("Referrer-Policy", "no-referrer")
            .body(InvoicePrint.render(invoice))
    }

    // The kernel's module errors are 409 or 422 only; a link that is used, expired or unknown is 410, in the same problem format.
    private fun gone(): ResponseEntity<String> =
        ResponseEntity.status(HttpStatus.GONE).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(GONE)

    private companion object {
        const val CSP =
            "default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
        const val GONE = """{"status":410,"title":"Gone","code":"Invoicing.PrintLink.Gone"}"""
    }
}
