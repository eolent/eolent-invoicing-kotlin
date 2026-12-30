package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.InvoiceFilter
import com.eolentislabs.eolent.invoicing.contracts.InvoiceSource
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoice
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoiceLine
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoiceRequest
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The shop of [CreditNoteShop] (today is 2026-11-24) with what the tests of discounts, instalments and sources share. */
@SpringBootTest(classes = [InvoicingTestApp::class])
abstract class RulesDataShop(
    stores: InvoicingStores,
    unit: UnitOfWork,
    ids: IdGenerator,
    sequences: SequenceAdmin,
    jdbc: JdbcTemplate,
) : CreditNoteShop(stores, unit, ids, sequences, jdbc) {
    protected val today: LocalDate = LocalDate.of(2026, 11, 24)

    protected fun money(value: String) = BigDecimal(value).setScale(2)

    /** A draft of the customer with one line of [total] at 21 percent. */
    protected fun draft(
        total: String,
        request: CreateInvoice = CreateInvoice(sellerId, customer, today),
    ): Invoice {
        val invoice = s.invoices.create(request)
        s.invoices.addLine(invoice.id, CreateLine(standard, "Work", lineTotal = BigDecimal(total))) { }
        return s.invoices.getRequired(invoice.id)
    }

    protected fun confirmed(
        total: String,
        issue: LocalDate = today,
    ): Invoice = s.invoices.confirm(draft(total, CreateInvoice(sellerId, customer, issue)).id) { }

    protected fun order(
        source: String,
        vararg lines: SourcedInvoiceLine,
        seller: UUID = sellerId,
    ) = SourcedInvoiceRequest(
        InvoiceSource("Sales", "order", source, "SO-$source"),
        seller,
        customer,
        lines.toList().ifEmpty { listOf(SourcedInvoiceLine("Goods", BigDecimal("2"), standard, BigDecimal("50"))) },
        issueDate = today,
    )

    /** What a caller does: ask for the draft in its own unit of work. */
    protected fun create(request: SourcedInvoiceRequest): SourcedInvoice = unit.run { s.sourced.createDraft(request, it) }

    protected fun filter() = InvoiceFilter()

    protected fun patch(json: String) = JsonMapper.builder().build().readTree(json)

    /** The one refusal of [block]: its code and where it points. */
    protected fun refused(
        code: String,
        pointer: String,
        block: () -> Unit,
    ) {
        val item = assertFailsWith<ValidationException> { block() }.items.single()
        assertEquals(
            code to pointer,
            item.code.value to (item.location as? com.eolentislabs.eolent.kernel.errors.ProblemLocation.Pointer)?.pointer,
        )
    }
}
