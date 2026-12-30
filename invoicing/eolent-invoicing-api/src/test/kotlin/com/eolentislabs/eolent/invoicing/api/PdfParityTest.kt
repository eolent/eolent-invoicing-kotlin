package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.contracts.PrintedBlock
import com.eolentislabs.eolent.invoicing.contracts.PrintedDocument
import com.eolentislabs.eolent.invoicing.contracts.PrintedFacts
import com.eolentislabs.eolent.invoicing.contracts.PrintedParties
import com.eolentislabs.eolent.invoicing.contracts.PrintedTable
import com.eolentislabs.eolent.invoicing.contracts.PrintedText
import com.eolentislabs.eolent.invoicing.contracts.PrintedTextStyle
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceInstalment
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.InvoiceStatuses
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import com.eolentislabs.eolent.invoicing.pdf.InvoicingPdfAutoConfiguration
import com.eolentislabs.eolent.invoicing.pdf.InvoicingPdfProperties
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The PDF says what the print page says (PRD PD1: the same content as I11 and CN12). The two are built separately, so this
 * test reads both, word by word and in order: a fact added to, changed in or removed from one of them alone fails it.
 */
class PdfParityTest {
    private val snapshot =
        """{"seller":{"name":"Seller <s> & Co","registrationNumber":"12345678","taxNumber":"CZ12345678",""" +
            """"address":{"line1":"Main 1","city":"Prague","postalCode":"11000","country":"CZ"}},""" +
            """"customer":{"name":"Customer \"c\"","registrationNumber":null,"taxNumber":"","address":null},""" +
            """"bank":{"name":"Main account","iban":"CZ6508000000192000145399","accountNumber":"19-2000145399/0800",""" +
            """"swift":"GIBACZPX"}}"""

    private fun line(
        document: Invoice,
        position: Int,
        narration: String,
        discount: String,
    ) {
        val line = InvoiceLine(UUID.randomUUID(), document.id, document.createdAt)
        line.position = position
        line.narration = narration
        line.quantity = BigDecimal("12.5")
        line.unitPrice = if (position == 2) null else BigDecimal("1085.5")
        line.taxRatePercent = BigDecimal(if (position == 1) "12" else "21")
        line.discountPercent = BigDecimal(discount)
        line.lineTotal = BigDecimal("1234.56")
        document.lines += line
    }

    // A document that uses everything a document of its kind can show.
    private fun document(
        credit: Boolean,
        language: String,
    ): Invoice {
        val document = Invoice(UUID.randomUUID(), Instant.parse("2026-11-24T10:00:00Z"))
        if (credit) {
            document.documentType = DocumentTypes.CREDIT_NOTE
            document.correctedDocumentNumber = "20260001"
            document.reason = "Returned <goods> & more"
        }
        document.status = InvoiceStatuses.CONFIRMED
        document.documentNumber = if (credit) "CN2026001" else "20260001"
        document.printLanguage = language
        document.currency = "EUR"
        document.accountingCurrency = "CZK"
        document.conversionRate = BigDecimal("24.335")
        document.issueDate = LocalDate.of(2026, 11, 24)
        document.taxPointDate = LocalDate.of(2026, 11, 20)
        document.dueDate = LocalDate.of(2026, 12, 22)
        document.isReverseCharge = true
        document.note = "Thank you <b>&amp;</b> \"goodbye\".\nSecond line."
        document.discountPercent = BigDecimal("5")
        document.snapshot = snapshot
        document.grandTotal = BigDecimal("12345.6")
        document.grandTotalAccounting = BigDecimal("300432.18")
        line(document, 1, "Consulting & <development>", "10")
        line(document, 2, "A typed total", "0")
        for (rate in listOf("21", "12")) {
            val row = InvoiceVatRow(UUID.randomUUID(), document.id)
            row.ratePercent = BigDecimal(rate)
            row.discount = BigDecimal("64.98")
            row.base = BigDecimal("1234.56")
            row.vat = BigDecimal("259.26")
            row.total = BigDecimal("1493.82")
            row.baseAccounting = BigDecimal("30043.02")
            row.vatAccounting = BigDecimal("6309.03")
            row.totalAccounting = BigDecimal("36352.05")
            document.vatRows += row
        }
        for ((day, amount) in listOf(22 to "11345.6", 8 to "1000")) {
            val instalment = InvoiceInstalment(UUID.randomUUID(), document.id)
            instalment.dueDate = LocalDate.of(2026, 12, day)
            instalment.amount = BigDecimal(amount)
            document.instalments += instalment
        }
        return document
    }

    // Everything that differs on purpose. Anything else that differs is a mistake.
    // 1. The page joins the facts of one paragraph with a middle dot; the PDF has a row for each.
    // 2. The page writes "label: value"; the PDF holds the label and the value of a fact apart, and its layout sets them in
    //    two columns. So a colon at the end of a word is not compared.
    // 3. The title of the browser window and the style of the page are not text of the document.
    private fun words(text: String) = text.split(Regex("\\s+")).filter { it.isNotEmpty() && it != "·" }.map { it.trimEnd(':') }

    private fun pageWords(html: String): List<String> {
        val body = html.substring(html.indexOf("<body>")).replace(Regex("<[^>]*>"), " ")
        val entities = listOf("&middot;" to "·", "&times;" to "×", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'")
        return words(entities.fold(body) { text, (entity, character) -> text.replace(entity, character) }.replace("&amp;", "&"))
    }

    private fun texts(block: PrintedBlock): List<String> =
        when (block) {
            is PrintedParties -> block.parties.flatMap { listOf(it.caption, it.name) + it.lines }
            is PrintedFacts -> block.facts.flatMap { listOf(it.label, it.value) }
            is PrintedTable -> block.columns.map { it.title } + block.rows.flatten()
            is PrintedText -> listOf(block.text)
        }

    private fun documentWords(document: PrintedDocument) = (listOf(document.title) + document.blocks.flatMap(::texts)).flatMap(::words)

    @Test
    @Trait("requirement", "PD1")
    fun `the PDF of an invoice and of a credit note says what the print page says`() {
        for (language in listOf("en", "cs")) {
            val documents = listOf(document(credit = false, language), document(credit = true, language))
            for (document in documents) {
                assertEquals(pageWords(InvoicePrint.render(document)), documentWords(InvoicePdfContent.of(document)), language)
            }
            // The two documents together show every word the print pages have, so no part of either page is left out of
            // the comparison. Not here: the other payment methods (a document has one) and "number", a label that neither
            // the page nor the PDF uses, and the words of the e-mail ("mail.").
            val shown = documents.flatMap { documentWords(InvoicePdfContent.of(it)) }.joinToString(" ")
            val unused =
                InvoicePrintLabels.tables
                    .getValue(language)
                    .filter { (key, value) ->
                        key != "number" && !key.startsWith("method.") && !key.startsWith("mail.") &&
                            words(value).joinToString(" ") !in shown
                    }.keys
            assertEquals(emptySet(), unused, language)
        }
    }

    @Test
    @Trait("requirement", "PD2")
    fun `the words of every released print language are printed with the bundled font`() {
        val renderer = InvoicingPdfAutoConfiguration().eolentInvoicePdfRenderer(InvoicingPdfProperties())
        for (language in InvoicePrintLabels.RELEASED_CULTURES) {
            val words = InvoicePrintLabels.tables.getValue(language).values
            val blocks = words.flatMap { listOf(PrintedText(it), PrintedText(it, PrintedTextStyle.STRONG)) }
            val text = PdfReading.text(renderer.render(PrintedDocument(language, "1", blocks)))
            for (word in words) assertTrue(word in text, "$language: $word")
        }
    }
}
