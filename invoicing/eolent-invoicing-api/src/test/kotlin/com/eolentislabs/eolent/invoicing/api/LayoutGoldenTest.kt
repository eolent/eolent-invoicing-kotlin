package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceInstalment
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

private const val PARTIES =
    """"seller":{"name":"Seller s.r.o.","registrationNumber":"12345678","taxNumber":"CZ12345678",""" +
        """"address":{"line1":"Long Street 1","city":"Praha","postalCode":"110 00","country":"CZ"}},""" +
        """"customer":{"name":"Customer <a.s.>","registrationNumber":null,"taxNumber":null,"address":null}"""

private const val INVOICE_SNAPSHOT =
    """{$PARTIES,"bank":{"name":"Bank","iban":"CZ6508000000192000145399","swift":"GIBACZPX","accountNumber":null},""" +
        """"version":2,"language":"cs","layout":"1","currencyDecimals":2,"accountingCurrency":"CZK"}"""

private const val CREDIT_NOTE_SNAPSHOT =
    """{$PARTIES,"bank":null,"version":2,"language":"en","layout":"1","currencyDecimals":2,""" +
        """"accountingCurrency":"CZK","correctedDocumentNumber":"20260001"}"""

/** The printed page of layout 1 (PRD IS1): a change of what it shows is a new layout version with its own golden file. */
class LayoutGoldenTest {
    private fun document(credit: Boolean): Invoice {
        val sign = if (credit) BigDecimal("-1") else BigDecimal.ONE
        val document = Invoice(UUID.randomUUID(), Instant.parse("2026-11-24T10:00:00Z"))
        if (credit) {
            document.documentType = DocumentTypes.CREDIT_NOTE
            document.correctsInvoiceId = UUID.randomUUID()
            document.reason = "Returned goods"
        }
        document.status = InvoiceStatuses.CONFIRMED
        document.documentNumber = if (credit) "CN2026001" else "20260001"
        // What the copy says wins over these: the page must not show them.
        document.printLanguage = "de"
        document.accountingCurrency = "PLN"
        document.correctedDocumentNumber = if (credit) "other" else null
        document.currency = "EUR"
        document.conversionRate = BigDecimal("25")
        document.issueDate = LocalDate.of(2026, 11, 24)
        document.taxPointDate = LocalDate.of(2026, 11, 20)
        document.dueDate = LocalDate.of(2026, 12, 8)
        document.isReverseCharge = true
        document.discountPercent = BigDecimal("10")
        document.note = "Thank you"
        document.snapshot = if (credit) CREDIT_NOTE_SNAPSHOT else INVOICE_SNAPSHOT
        document.grandTotal = BigDecimal("2178.00") * sign
        document.grandTotalAccounting = BigDecimal("54450.00") * sign
        val line = InvoiceLine(UUID.randomUUID(), document.id, document.createdAt)
        line.narration = "Consulting & support"
        line.quantity = BigDecimal("2.5") * sign
        line.unitPrice = BigDecimal("1000")
        line.discountPercent = BigDecimal("20")
        line.taxRatePercent = BigDecimal("21")
        line.lineTotal = BigDecimal("2000") * sign
        document.lines += line
        val row = InvoiceVatRow(UUID.randomUUID(), document.id)
        row.ratePercent = BigDecimal("21")
        row.discount = BigDecimal("200") * sign
        row.base = BigDecimal("1800") * sign
        row.vat = BigDecimal("378") * sign
        row.total = BigDecimal("2178") * sign
        row.baseAccounting = BigDecimal("45000") * sign
        row.vatAccounting = BigDecimal("9450") * sign
        row.totalAccounting = BigDecimal("54450") * sign
        document.vatRows += row
        if (!credit) {
            for ((day, amount) in listOf(1 to "1000", 8 to "1178")) {
                val instalment = InvoiceInstalment(UUID.randomUUID(), document.id)
                instalment.dueDate = LocalDate.of(2026, 12, day)
                instalment.amount = BigDecimal(amount)
                document.instalments += instalment
            }
        }
        return document
    }

    private fun golden(name: String): String = javaClass.getResource("/golden/$name")!!.readText().trimEnd('\n')

    @Test
    @Trait("requirement", "IS1")
    fun `layout 1 of an invoice`() {
        assertEquals(golden("layout-1-invoice.html"), InvoicePrint.render(document(credit = false)))
    }

    @Test
    @Trait("requirement", "IS1")
    fun `layout 1 of a credit note`() {
        assertEquals(golden("layout-1-credit-note.html"), InvoicePrint.render(document(credit = true)))
    }
}
