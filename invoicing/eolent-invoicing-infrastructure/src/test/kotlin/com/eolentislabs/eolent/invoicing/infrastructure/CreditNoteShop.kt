package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateCreditNote
import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.invoicing.application.CreateLine
import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.CreateTaxRate
import com.eolentislabs.eolent.invoicing.application.CreditNoteLineRequest
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal val DAY = LocalDate.of(2026, 11, 24)
internal val mapper = JsonMapper.builder().build()

/** A shop on the real stores for the tests of credit notes: a seller, a customer, two tax rates and a fixed day. */
@SpringBootTest(classes = [InvoicingTestApp::class])
abstract class CreditNoteShop(
    protected val stores: InvoicingStores,
    protected val unit: UnitOfWork,
    ids: IdGenerator,
    sequences: SequenceAdmin,
    protected val jdbc: JdbcTemplate,
) {
    protected val companies = FakeCompanies()
    protected val clock = Clock.fixed(Instant.parse("2026-11-24T10:00:00Z"), ZoneOffset.UTC)
    protected val s = InvoicingServices(stores, unit, ids, sequences, companies, clock)
    protected val tenant = UUID.randomUUID()

    protected lateinit var sellerId: UUID
    protected lateinit var customer: UUID
    protected lateinit var standard: UUID
    protected lateinit var reduced: UUID

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
    }

    protected fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant) { block() }

    @BeforeEach
    fun shop() =
        inTenant {
            customer = companies.put("Customer")
            sellerId = s.sellers.create(CreateSeller(companies.put("Seller"), "CZK", "CZK", 14)).id
            s.sellers.addSeries(sellerId, CreateSeries("{yyyy}{counter:0000}", 1)) { }
            standard = s.rates.create(CreateTaxRate("Standard ${UUID.randomUUID()}", BigDecimal("21"))).id
            reduced = s.rates.create(CreateTaxRate("Reduced ${UUID.randomUUID()}", BigDecimal("12"))).id
        }

    protected fun creditSeries() {
        s.sellers.addSeries(sellerId, CreateSeries("CN{yyyy}{counter:000}", 1, DocumentTypes.CREDIT_NOTE)) { }
    }

    protected fun number(value: String) = BigDecimal(value)

    protected fun same(
        expected: String,
        actual: BigDecimal?,
    ) = assertEquals(0, number(expected).compareTo(actual), "expected $expected, was $actual")

    protected fun draft(
        currency: String = "CZK",
        rate: BigDecimal? = null,
        bankAccountId: UUID? = null,
    ): UUID =
        s.invoices
            .create(
                CreateInvoice(
                    sellerId,
                    customer,
                    DAY,
                    currency,
                    note = "Thank you",
                    conversionRate = rate,
                    bankAccountId = bankAccountId,
                ),
            ).id

    protected fun goods(
        invoice: UUID,
        rate: UUID,
        quantity: String,
        price: String,
    ) {
        s.invoices.addLine(invoice, CreateLine(rate, "Goods", number(quantity), number(price))) { }
    }

    protected fun typed(
        invoice: UUID,
        rate: UUID,
        total: String,
    ) {
        s.invoices.addLine(invoice, CreateLine(rate, "Delivery", lineTotal = number(total))) { }
    }

    // 2 x 50 at 21 % and a typed 10 at 12 %: 100 + 21 and 10 + 1.20.
    protected fun sold(
        currency: String = "CZK",
        rate: String? = null,
        bankAccountId: UUID? = null,
    ): Invoice {
        val id = draft(currency, rate?.let(::number), bankAccountId)
        goods(id, standard, "2", "50")
        typed(id, reduced, "10")
        return s.invoices.confirm(id) { }
    }

    protected fun request(
        lines: List<CreditNoteLineRequest>? = null,
        reason: String? = "Goods returned",
    ) = CreateCreditNote(DAY, reason, lines = lines)

    protected fun byLine(
        invoice: Invoice,
        position: Int,
        quantity: String? = null,
    ) = CreditNoteLineRequest(invoice.lines.single { it.position == position }.id, quantity?.let(::number))

    protected fun byRate(
        percent: String,
        amount: String,
    ) = CreditNoteLineRequest(ratePercent = number(percent), narration = "Rebate", amount = number(amount))

    protected fun credit(
        invoice: Invoice,
        vararg lines: CreditNoteLineRequest,
    ): Invoice {
        val note = s.creditNotes.create(invoice.id, request(lines.toList().ifEmpty { null }))
        return s.creditNotes.confirm(note.id) { }
    }

    protected fun note(id: UUID) = s.creditNotes.getRequired(id)

    protected fun invoice(id: UUID) = s.invoices.getRequired(id)

    protected fun refused(action: () -> Unit): String =
        assertFailsWith<ValidationException> { action() }
            .items
            .single()
            .code.value

    protected fun conflict(action: () -> Unit): String = assertFailsWith<ModuleException> { action() }.type.code.value

    protected fun json(text: String): JsonNode = mapper.readTree(text)

    protected fun update(
        id: UUID,
        body: String,
    ) = s.creditNotes.update(id, json(body)) { }

    protected fun replaceLines(
        id: UUID,
        percent: String,
        amount: String,
    ) = update(id, """{ "lines": [ { "ratePercent": $percent, "narration": "Rebate", "amount": $amount } ] }""")

    // The events of this tenant's credit notes and invoices, in the order they were written.
    protected fun events(): List<JsonNode> =
        jdbc
            .queryForList(
                "select json from eolent_outbox where tenant_id = ? order by id",
                String::class.java,
                InvoicingDatabase.bind(tenant),
            ).map { json(it!!) }
}
