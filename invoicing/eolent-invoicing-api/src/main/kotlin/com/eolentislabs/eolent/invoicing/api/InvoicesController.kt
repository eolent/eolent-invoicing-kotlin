package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.InvoiceService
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

/** The invoice operations of the manifest (`invoicingInvoice*`). */
@RestController
public class InvoicesController(
    private val invoices: InvoiceService,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/invoices")
    @EolentOperation("invoicingInvoicesList")
    @EolentList(
        filters =
            [
                ListFilter("sellerId", ListFilterType.UUID),
                ListFilter("customerCompanyId", ListFilterType.UUID),
                ListFilter("status"),
                ListFilter("issuedFrom"),
                ListFilter("issuedTo"),
            ],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
        searchable = true,
    )
    public fun list(request: ListRequest): ListPage<InvoiceResponse> {
        requireNewestFirst(request)
        val status = request.single("status")?.toString()
        if (status != null && status != InvoiceStatuses.DRAFT && status != InvoiceStatuses.CONFIRMED) {
            throw invalidParameter("filter[status]")
        }
        val filter =
            InvoiceFilter(
                request.uuidFilter("sellerId"),
                request.uuidFilter("customerCompanyId"),
                status,
                request.dayFilter("issuedFrom"),
                request.dayFilter("issuedTo"),
                request.search,
            )
        val total = if (request.includeTotal) invoices.count(filter) else null
        val page = invoices.list(request.limit, position(request), filter)
        return cursors.page(
            page.items.map { show(it, withLines = false) },
            request,
            page.hasMore,
            { cursorPosition(it.createdAt, it.id) },
            total,
        )
    }

    @PostMapping("/api/v1/invoices")
    @EolentOperation("invoicingInvoicesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateInvoiceBody,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val invoice = invoices.create(body.toRequest())
        response.setHeader("Location", "/api/v1/invoices/${invoice.id}")
        return shown(invoice, response)
    }

    @GetMapping("/api/v1/invoices/{invoiceId}")
    @EolentOperation("invoicingInvoicesGet")
    public fun get(
        @PathVariable invoiceId: String,
        response: HttpServletResponse,
    ): InvoiceResponse = shown(invoices.getRequired(id(invoiceId)), response)

    @PatchMapping("/api/v1/invoices/{invoiceId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingInvoicesUpdate", ifMatch = true)
    public fun update(
        @PathVariable invoiceId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = InvoicePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse = shown(invoices.update(id(invoiceId), patch) { request.requireIfMatch(it.version) }, response)

    @DeleteMapping("/api/v1/invoices/{invoiceId}")
    @EolentOperation("invoicingInvoicesDelete", ifMatch = true)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun delete(
        @PathVariable invoiceId: String,
        request: HttpServletRequest,
    ) {
        invoices.deleteDraft(id(invoiceId)) { request.requireIfMatch(it.version) }
    }

    @PostMapping("/api/v1/invoices/{invoiceId}/confirm")
    @EolentOperation("invoicingInvoicesConfirm", idempotent = true, ifMatch = true)
    public fun confirm(
        @PathVariable invoiceId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse = shown(invoices.confirm(id(invoiceId)) { request.requireIfMatch(it.version) }, response)

    @GetMapping("/api/v1/invoices/{invoiceId}/preview")
    @EolentOperation("invoicingInvoicesPreview")
    public fun preview(
        @PathVariable invoiceId: String,
    ): InvoicePreviewResponse = show(invoices.preview(invoices.getRequired(id(invoiceId))))

    @PostMapping("/api/v1/invoices/{invoiceId}/duplicate")
    @EolentOperation("invoicingInvoicesDuplicate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun duplicate(
        @PathVariable invoiceId: String,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val copy = invoices.duplicate(id(invoiceId))
        response.setHeader("Location", "/api/v1/invoices/${copy.id}")
        return shown(copy, response)
    }

    @PostMapping("/api/v1/invoices/{invoiceId}/lines")
    @EolentOperation("invoicingInvoiceLinesCreate", idempotent = true, ifMatch = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun addLine(
        @PathVariable invoiceId: String,
        @RequestBody body: CreateLine,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val invoice = invoices.addLine(id(invoiceId), body) { request.requireIfMatch(it.version) }
        response.setHeader("Location", "/api/v1/invoices/${invoice.id}/lines/${invoice.lines.last().id}")
        return shown(invoice, response)
    }

    @PatchMapping("/api/v1/invoices/{invoiceId}/lines/{lineId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingInvoiceLinesUpdate", ifMatch = true)
    public fun updateLine(
        @PathVariable invoiceId: String,
        @PathVariable lineId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = LinePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse = shown(invoices.updateLine(id(invoiceId), id(lineId), patch) { request.requireIfMatch(it.version) }, response)

    @DeleteMapping("/api/v1/invoices/{invoiceId}/lines/{lineId}")
    @EolentOperation("invoicingInvoiceLinesDelete", ifMatch = true)
    public fun removeLine(
        @PathVariable invoiceId: String,
        @PathVariable lineId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse = shown(invoices.removeLine(id(invoiceId), id(lineId)) { request.requireIfMatch(it.version) }, response)

    private fun shown(
        invoice: Invoice,
        response: HttpServletResponse,
    ): InvoiceResponse {
        response.version(invoice.version)
        return show(invoice)
    }
}
