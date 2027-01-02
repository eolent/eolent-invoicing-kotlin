package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreditPosition
import com.eolentislabs.eolent.invoicing.application.DraftPreview
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.application.InvoiceOrder
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.PaymentStates
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListQueryParser
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** The invoice operations of the manifest (`invoicingInvoice*`). */
@RestController
public class InvoicesController(
    private val invoices: InvoiceService,
    private val cursors: ListCursors,
    clock: ObjectProvider<Clock>,
    private val pdfs: DocumentPdfs,
    private val environment: Environment,
) {
    // The most lines of a whole save (PRD I16), up to 2,000.
    private val maxLines: Int
        get() =
            environment.getProperty("eolent.invoicing.max-lines")?.toIntOrNull()?.takeIf { it > 0 }
                ?: InvoiceService.DEFAULT_MAX_LINES

    private val clock: Clock = clock.getIfAvailable { Clock.systemUTC() }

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
                ListFilter("paymentState"),
                ListFilter("dueDate", range = true),
                ListFilter("unpaid"),
                ListFilter("overdue"),
            ],
        sortable = ["createdAt", "dueDate"],
        defaultSort = "-createdAt",
        searchable = true,
    )
    public fun list(
        @Parameter(description = "The day filter[overdue] asks about (yyyy-MM-dd); today in UTC without it.")
        @RequestParam(name = "asOf", required = false) asOfDay: String?,
        @Parameter(hidden = true) http: HttpServletRequest,
    ): ListPage<InvoiceResponse> {
        val request = listRequest(http)
        val order = order(request)
        val day = asOf(http, clock)
        val status = request.single("status")?.toString()
        if (status != null && status != InvoiceStatuses.DRAFT && status != InvoiceStatuses.CONFIRMED) {
            throw invalidParameter("filter[status]")
        }
        val due = dueRange(request)
        val filter =
            InvoiceFilter(
                request.uuidFilter("sellerId"),
                request.uuidFilter("customerCompanyId"),
                status,
                request.dayFilter("issuedFrom"),
                request.dayFilter("issuedTo"),
                request.search,
                paymentStates = paymentStates(request),
                dueFrom = due.first,
                dueTo = due.second,
                unpaid = asked(request, "unpaid"),
                overdueOn = day.takeIf { asked(request, "overdue") },
                order = order,
            )
        val total = if (request.includeTotal) invoices.count(filter) else null
        // The cursor of the order by due date carries that day where the other carries the time of creation.
        val after =
            position(request)?.let {
                if (order == InvoiceOrder.NEWEST) it else it.copy(dueDate = LocalDate.ofInstant(it.createdAt, ZoneOffset.UTC))
            }
        val page = invoices.list(request.limit, after, filter)
        return cursors.page(
            page.items.map { show(it, day, withLines = false) },
            request,
            page.hasMore,
            {
                val key = if (order == InvoiceOrder.NEWEST) it.createdAt else it.dueDate.atStartOfDay().toInstant(ZoneOffset.UTC)
                cursorPosition(key, it.id)
            },
            total,
        )
    }

    // The list request as the kernel reads it for a handler that takes a ListRequest, but without `asOf`: its parser
    // refuses every parameter the declaration does not name.
    private fun listRequest(http: HttpServletRequest): ListRequest {
        val spec =
            InvoicesController::class.java
                .getMethod("list", String::class.java, HttpServletRequest::class.java)
                .getAnnotation(EolentList::class.java)
        val request = ListQueryParser.parse(http.parameterMap.filterKeys { it != "asOf" }.mapValues { it.value.toList() }, spec)
        // A repeated cursor is refused, not resolved to the first page; an empty one means the first page.
        val values = http.getParameterValues("cursor").orEmpty()
        if (values.size > 1) throw invalidParameter("cursor")
        val cursor = values.singleOrNull()?.takeIf { it.isNotEmpty() } ?: return request
        if (cursor.length > ListCursors.MAX_LENGTH) throw invalidParameter("cursor")
        return request.copy(after = cursors.decode(cursor, request, TenantContext.currentTenantId))
    }

    private fun order(request: ListRequest): InvoiceOrder {
        val sort = request.sort.singleOrNull() ?: throw invalidParameter("sort")
        return when {
            sort.property == "dueDate" && sort.descending -> InvoiceOrder.DUE_DATE_DESCENDING
            sort.property == "dueDate" -> InvoiceOrder.DUE_DATE
            sort.descending -> InvoiceOrder.NEWEST
            else -> throw invalidParameter("sort")
        }
    }

    private fun paymentStates(request: ListRequest): List<String> {
        val states =
            request.equal["paymentState"]
                .orEmpty()
                .map { it.toString() }
                .distinct()
        if (states.any { it !in KNOWN_STATES }) throw invalidParameter("filter[paymentState]")
        return states
    }

    // A view is either asked for or not: there is no list of what is not unpaid or not overdue.
    private fun asked(
        request: ListRequest,
        name: String,
    ): Boolean {
        val values = request.equal[name] ?: return false
        return values.singleOrNull() == "true" || throw invalidParameter("filter[$name]")
    }

    @PostMapping("/api/v1/invoices")
    @EolentOperation("invoicingInvoicesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateInvoiceBody,
        @Parameter(hidden = true) request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val day = asOf(request, clock)
        val lines = body.lines?.map { it ?: JsonNodeFactory.instance.nullNode() }
        val invoice =
            if (lines == null) invoices.create(body.toRequest()) else invoices.createWithLines(body.toRequest(), lines, maxLines)
        response.setHeader("Location", "/api/v1/invoices/${invoice.id}")
        return shown(invoice, day, response)
    }

    @GetMapping("/api/v1/invoices/{invoiceId}")
    @EolentOperation("invoicingInvoicesGet")
    public fun get(
        @PathVariable invoiceId: String,
        @Parameter(description = "The day amountDue and nextDueDate are of (yyyy-MM-dd); today in UTC without it.")
        @RequestParam(name = "asOf", required = false) asOfDay: String?,
        @Parameter(hidden = true) request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val invoice = invoices.getRequired(id(invoiceId))
        return shown(invoice, asOf(request, clock), response)
    }

    @PatchMapping("/api/v1/invoices/{invoiceId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingInvoicesUpdate", ifMatch = true)
    public fun update(
        @PathVariable invoiceId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = InvoicePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val day = asOf(request, clock)
        val invoiceId = id(invoiceId)
        val invoice =
            if (patch.has("lines")) {
                invoices.updateWithLines(invoiceId, patch, maxLines) { request.requireIfMatch(it.version) }
            } else {
                invoices.update(invoiceId, patch) { request.requireIfMatch(it.version) }
            }
        return shown(invoice, day, response)
    }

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
    ): InvoiceResponse {
        val day = asOf(request, clock)
        val invoice = invoices.confirm(id(invoiceId)) { request.requireIfMatch(it.version) }
        // After the confirmation committed: a file that cannot be stored does not undo it (PRD IS3).
        pdfs.storeIssued(invoice)
        return shown(invoice, day, response)
    }

    @PutMapping("/api/v1/invoices/{invoiceId}/instalments")
    @EolentOperation("invoicingInvoiceInstalmentsSet", ifMatch = true)
    public fun setInstalments(
        @PathVariable invoiceId: String,
        @RequestBody body: InstalmentsBody,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val day = asOf(request, clock)
        val instalments =
            body.instalments ?: throw ValidationException.of(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/instalments"))
        return shown(invoices.setInstalments(id(invoiceId), instalments) { request.requireIfMatch(it.version) }, day, response)
    }

    @GetMapping("/api/v1/customers/{customerCompanyId}/credit-position")
    @EolentOperation("invoicingCustomerCreditPosition")
    public fun creditPosition(
        @PathVariable customerCompanyId: String,
        @Parameter(description = "A draft of this customer whose total is counted too.")
        @RequestParam(name = "draftId", required = false) draftId: String?,
        @Parameter(hidden = true) request: HttpServletRequest,
    ): CreditPosition {
        val customer = id(customerCompanyId)
        val draft =
            request.getParameterValues("draftId")?.let { values ->
                values.singleOrNull()?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw invalidParameter("draftId")
            }
        return invoices.creditPosition(customer, draft)
    }

    @GetMapping("/api/v1/invoices/{invoiceId}/preview")
    @EolentOperation("invoicingInvoicesPreview")
    public fun preview(
        @PathVariable invoiceId: String,
    ): InvoicePreviewResponse = show(invoices.preview(invoices.getRequired(id(invoiceId))))

    @PostMapping("/api/v1/invoices/actions/preview")
    @EolentOperation("invoicingInvoicesPreviewUnsaved")
    public fun previewUnsaved(
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = InvoicePreviewBody::class))])
        @RequestBody body: JsonNode,
    ): DraftPreview = invoices.previewDraft(body, maxLines)

    @PostMapping("/api/v1/invoices/{invoiceId}/duplicate")
    @EolentOperation("invoicingInvoicesDuplicate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun duplicate(
        @PathVariable invoiceId: String,
        @Parameter(hidden = true) request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val day = asOf(request, clock)
        val copy = invoices.duplicate(id(invoiceId))
        response.setHeader("Location", "/api/v1/invoices/${copy.id}")
        return shown(copy, day, response)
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
        val day = asOf(request, clock)
        val invoice = invoices.addLine(id(invoiceId), body) { request.requireIfMatch(it.version) }
        response.setHeader("Location", "/api/v1/invoices/${invoice.id}/lines/${invoice.lines.last().id}")
        return shown(invoice, day, response)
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
    ): InvoiceResponse {
        val day = asOf(request, clock)
        return shown(invoices.updateLine(id(invoiceId), id(lineId), patch) { request.requireIfMatch(it.version) }, day, response)
    }

    @DeleteMapping("/api/v1/invoices/{invoiceId}/lines/{lineId}")
    @EolentOperation("invoicingInvoiceLinesDelete", ifMatch = true)
    public fun removeLine(
        @PathVariable invoiceId: String,
        @PathVariable lineId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): InvoiceResponse {
        val day = asOf(request, clock)
        return shown(invoices.removeLine(id(invoiceId), id(lineId)) { request.requireIfMatch(it.version) }, day, response)
    }

    private fun shown(
        invoice: Invoice,
        day: LocalDate,
        response: HttpServletResponse,
    ): InvoiceResponse {
        response.version(invoice.version)
        return show(invoice, day)
    }

    private companion object {
        val KNOWN_STATES = listOf(PaymentStates.UNPAID, PaymentStates.PARTLY_PAID, PaymentStates.PAID, PaymentStates.UNKNOWN)
    }
}
