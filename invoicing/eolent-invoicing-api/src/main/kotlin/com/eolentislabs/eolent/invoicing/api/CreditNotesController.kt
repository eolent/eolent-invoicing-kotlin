package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** The credit note operations of the manifest (`invoicingCreditNotes*`). */
@RestController
public class CreditNotesController(
    private val creditNotes: CreditNoteService,
    private val cursors: ListCursors,
    private val pdfs: DocumentPdfs,
) {
    @PostMapping("/api/v1/invoices/{invoiceId}/credit-notes")
    @EolentOperation("invoicingCreditNotesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @PathVariable invoiceId: String,
        @RequestBody body: CreateCreditNoteBody,
        response: HttpServletResponse,
    ): CreditNoteResponse {
        val note = creditNotes.create(id(invoiceId), body.toRequest())
        response.setHeader("Location", "/api/v1/credit-notes/${note.id}")
        return shown(note, response)
    }

    @GetMapping("/api/v1/credit-notes")
    @EolentOperation("invoicingCreditNotesList")
    @EolentList(
        filters =
            [
                ListFilter("correctedInvoiceId", ListFilterType.UUID),
                ListFilter("sellerId", ListFilterType.UUID),
                ListFilter("customerCompanyId", ListFilterType.UUID),
                ListFilter("status"),
                ListFilter("issuedFrom"),
                ListFilter("issuedTo"),
                ListFilter("taxPointFrom"),
                ListFilter("taxPointTo"),
            ],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
        searchable = true,
    )
    public fun list(request: ListRequest): ListPage<CreditNoteResponse> {
        requireNewestFirst(request)
        val status = request.single("status")?.toString()
        if (status != null && status != InvoiceStatuses.DRAFT && status != InvoiceStatuses.CONFIRMED) {
            throw invalidParameter("filter[status]")
        }
        val filter =
            InvoiceFilter(
                sellerId = request.uuidFilter("sellerId"),
                customerCompanyId = request.uuidFilter("customerCompanyId"),
                status = status,
                issuedFrom = request.dayFilter("issuedFrom"),
                issuedTo = request.dayFilter("issuedTo"),
                documentNumber = request.search,
                correctsInvoiceId = request.uuidFilter("correctedInvoiceId"),
                taxPointFrom = request.dayFilter("taxPointFrom"),
                taxPointTo = request.dayFilter("taxPointTo"),
            )
        val total = if (request.includeTotal) creditNotes.count(filter) else null
        val page = creditNotes.list(request.limit, position(request), filter)
        return cursors.page(
            page.items.map { show(it, draft = null, withLines = false) },
            request,
            page.hasMore,
            { cursorPosition(it.createdAt, it.id) },
            total,
        )
    }

    @GetMapping("/api/v1/credit-notes/{creditNoteId}")
    @EolentOperation("invoicingCreditNotesGet")
    public fun get(
        @PathVariable creditNoteId: String,
        response: HttpServletResponse,
    ): CreditNoteResponse = shown(creditNotes.getRequired(id(creditNoteId)), response)

    @PatchMapping("/api/v1/credit-notes/{creditNoteId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingCreditNotesUpdate", ifMatch = true)
    public fun update(
        @PathVariable creditNoteId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = CreditNotePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): CreditNoteResponse = shown(creditNotes.update(id(creditNoteId), patch) { request.requireIfMatch(it.version) }, response)

    @DeleteMapping("/api/v1/credit-notes/{creditNoteId}")
    @EolentOperation("invoicingCreditNotesDelete", ifMatch = true)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun delete(
        @PathVariable creditNoteId: String,
        request: HttpServletRequest,
    ) {
        creditNotes.deleteDraft(id(creditNoteId)) { request.requireIfMatch(it.version) }
    }

    @PostMapping("/api/v1/credit-notes/{creditNoteId}/confirm")
    @EolentOperation("invoicingCreditNotesConfirm", idempotent = true, ifMatch = true)
    public fun confirm(
        @PathVariable creditNoteId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): CreditNoteResponse {
        val note = creditNotes.confirm(id(creditNoteId)) { request.requireIfMatch(it.version) }
        // After the confirmation committed: a file that cannot be stored does not undo it (PRD IS3).
        pdfs.storeIssued(note)
        return shown(note, response)
    }

    // A draft is shown with what a confirmation now would store (CN10).
    private fun shown(
        note: Invoice,
        response: HttpServletResponse,
    ): CreditNoteResponse {
        response.version(note.version)
        return show(note, if (note.isDraft) creditNotes.calculate(note) else null)
    }
}
