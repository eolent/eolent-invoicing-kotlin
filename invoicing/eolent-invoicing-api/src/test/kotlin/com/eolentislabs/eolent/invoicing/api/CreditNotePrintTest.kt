package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SNAPSHOT =
    """{"seller":{"name":"Seller","taxNumber":"CZ12345678"},"customer":{"name":"Customer"},"bank":null}"""

/** The printed credit note (PRD CN12). */
class CreditNotePrintTest {
    private fun note(
        language: String,
        currency: String,
        rate: String,
        reverseCharge: Boolean = false,
    ): Invoice {
        val note = Invoice(UUID.randomUUID(), Instant.parse("2026-11-24T10:00:00Z"))
        note.documentType = DocumentTypes.CREDIT_NOTE
        note.status = InvoiceStatuses.CONFIRMED
        note.documentNumber = "CN2026001"
        note.correctsInvoiceId = UUID.randomUUID()
        note.correctedDocumentNumber = "20260001"
        note.reason = "Returned <b>"
        note.note = "Sorry"
        note.printLanguage = language
        note.currency = currency
        note.accountingCurrency = "CZK"
        note.conversionRate = BigDecimal(rate)
        note.issueDate = LocalDate.of(2026, 11, 24)
        note.taxPointDate = LocalDate.of(2026, 11, 20)
        note.dueDate = note.issueDate
        note.isReverseCharge = reverseCharge
        note.snapshot = SNAPSHOT
        note.grandTotal = BigDecimal("-60.50")
        note.grandTotalAccounting = BigDecimal("-1512.50")
        val line = InvoiceLine(UUID.randomUUID(), note.id, note.createdAt)
        line.narration = "Goods"
        line.quantity = BigDecimal("-1")
        line.unitPrice = BigDecimal("50")
        line.taxRatePercent = BigDecimal("21")
        line.lineTotal = BigDecimal("-50")
        note.lines += line
        val row = InvoiceVatRow(UUID.randomUUID(), note.id)
        row.ratePercent = BigDecimal("21")
        row.base = BigDecimal("-50")
        row.vat = BigDecimal("-10.5")
        row.total = BigDecimal("-60.5")
        row.baseAccounting = BigDecimal("-1250")
        row.vatAccounting = BigDecimal("-262.5")
        row.totalAccounting = BigDecimal("-1512.5")
        note.vatRows += row
        return note
    }

    private fun words(language: String) = InvoicePrintLabels.forTag(language).second

    @Test
    @Trait("requirement", "CN12")
    fun `a credit note prints as a correction of its invoice`() {
        listOf(
            listOf("cs", "Opravný daňový doklad", "Datum opravy", "Variabilní symbol"),
            listOf("en", "Credit note", "Date of correction", "Variable symbol"),
        ).forEach { (language, title, correctionDate, symbol) ->
            val page = InvoicePrint.render(note(language, "EUR", "25"))
            val t = words(language)
            listOf(
                "<h1>$title CN2026001</h1>",
                "${t["creditNote.corrects"]}: <strong>20260001",
                "${t["creditNote.reason"]}: Returned &lt;b&gt;",
                "$correctionDate: 2026-11-20",
                "${t["issued"]}: 2026-11-24",
                "$symbol: <strong>20260001",
                "CZ12345678",
                "<td>21</td><td class=\"n\">-50.00</td><td class=\"n\">-10.50</td><td class=\"n\">-60.50</td>",
                "<td>21</td><td class=\"n\">-1 250.00</td><td class=\"n\">-262.50</td><td class=\"n\">-1 512.50</td>",
                "${t["creditNote.total"]}: -60.50 EUR",
                "${t["creditNote.rate"]}: 25",
                "${t["creditNote.total"]}: -1 512.50 CZK",
                "Sorry",
            ).forEach { assertTrue(it in page, "$language: $it in $page") }
            listOf("due", "bank", "method", "reverse").forEach { assertFalse(t.getValue(it) in page, "$language: $it") }
        }
    }

    @Test
    @Trait("requirement", "CN12")
    fun `a credit note in the accounting currency shows no conversion and a reverse charge is stated`() {
        val page = InvoicePrint.render(note("de", "CZK", "1", reverseCharge = true))
        val t = words("de")
        assertTrue("<html lang=\"en\">" in page)
        assertTrue(t.getValue("reverse") in page)
        assertFalse(t.getValue("creditNote.rate") in page)
        assertFalse(t.getValue("accounting") in page)
    }

    @Test
    @Trait("requirement", "CN12")
    fun `every language has the words of a credit note`() {
        InvoicePrintLabels.tables.values.forEach { table -> assertEquals(6, table.keys.count { it.startsWith("creditNote.") }) }
    }
}
