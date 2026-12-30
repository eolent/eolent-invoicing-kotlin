package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

/**
 * The printable invoice (PRD I11) or credit note (CN12): one HTML page that the browser prints to PDF. It is built from the
 * document and the snapshot of the parties taken at confirmation, never from the live Parties records, in the language of the
 * invoice, with its currency, its bank account and the document number as the variable symbol. Every text that comes from
 * data is HTML-encoded.
 */
internal object InvoicePrint {
    private val json = JsonMapper.builder().build()

    private const val STYLE =
        "body{font-family:sans-serif;margin:2rem;color:#111}table{border-collapse:collapse;width:100%;margin:1rem 0}" +
            "th,td{border-bottom:1px solid #ccc;padding:.3rem;text-align:left}td.n,th.n{text-align:right}" +
            ".parties{display:flex;gap:2rem}.parties div{flex:1}@media print{body{margin:0}}"

    /**
     * The page for a confirmed invoice or credit note; a credit note prints as an invoice does, without what is only about
     * paying, and with what it corrects and why (PRD CN12). The language is the print language of the invoice when it is one
     * of the languages released for printing ([InvoicePrintLabels]), else English.
     */
    fun render(invoice: Invoice): String {
        val snapshot = json.readTree(checkNotNull(invoice.snapshot) { "Only a confirmed invoice is printed." })
        val (code, t) = InvoicePrintLabels.forTag(printLanguage(snapshot, invoice))
        return StringBuilder()
            .also { page ->
                head(page, invoice, code, t, snapshot)
                lines(page, invoice, t)
                vatTable(page, invoice, t) { listOf(it.base, it.vat, it.total) }
                totals(page, invoice, t, snapshot)
            }.append("</body></html>")
            .toString()
    }

    private fun head(
        page: StringBuilder,
        invoice: Invoice,
        code: String,
        t: Map<String, String>,
        snapshot: JsonNode,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        val number = encode(invoice.documentNumber)
        val title = l(if (invoice.isCreditNote) "creditNote.title" else "title")
        page
            .append("<!doctype html><html lang=\"")
            .append(encode(code))
            .append("\"><head><meta charset=\"utf-8\"><title>")
            .append(title)
            .append(' ')
            .append(number)
            .append("</title><style>")
            .append(STYLE)
            .append("</style></head><body><h1>")
            .append(title)
            .append(' ')
            .append(number)
            .append("</h1><div class=\"parties\">")
            .append(party(l("seller"), snapshot.get("seller"), t))
            .append(party(l("customer"), snapshot.get("customer"), t))
            .append("</div><p>")
            .append(l("issued"))
            .append(": ")
            .append(invoice.issueDate)
            .append(" &middot; ")
            .append(l(if (invoice.isCreditNote) "creditNote.date" else "taxpoint"))
            .append(": ")
            .append(invoice.taxPointDate)
        if (invoice.isCreditNote) correction(page, invoice, t, snapshot) else payment(page, invoice, t, snapshot)
        page.append("</p>")
    }

    // What a credit note corrects and why; the variable symbol is that of the corrected invoice.
    private fun correction(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
        snapshot: JsonNode,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        val corrected = encode(correctedNumber(snapshot, invoice))
        page
            .append("</p><p>")
            .append(l("creditNote.corrects"))
            .append(": <strong>")
            .append(corrected)
            .append("</strong></p><p>")
            .append(l("creditNote.reason"))
            .append(": ")
            .append(encode(invoice.reason))
            .append("</p><p>")
            .append(l("vs"))
            .append(": <strong>")
            .append(corrected)
            .append("</strong>")
    }

    private fun payment(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
        snapshot: JsonNode,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        page
            .append(" &middot; ")
            .append(l("due"))
            .append(": ")
            .append(invoice.dueDate)
            .append("</p><p>")
            .append(l("vs"))
            .append(": <strong>")
            .append(encode(invoice.documentNumber))
            .append("</strong>")
        snapshot.get("bank")?.takeUnless { it.isNull }?.let { bank ->
            val text = listOf("name", "iban", "accountNumber", "swift").mapNotNull { printedText(bank, it) }.filter { it.isNotBlank() }
            page
                .append(" &middot; ")
                .append(l("bank"))
                .append(": ")
                .append(encode(text.joinToString(" ")))
        }
        page
            .append(" &middot; ")
            .append(l("method"))
            .append(": ")
            .append(l("method." + invoice.paymentMethod))
    }

    private fun lines(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        // The column of the line discount is there only when a line has one (PRD DC4).
        val discounted = invoice.lines.any { it.discountPercent.signum() != 0 }
        InvoicePrintTables.header(
            page,
            t,
            listOfNotNull(
                "narration" to false,
                "qty" to true,
                "price" to true,
                ("discount" to true).takeIf { discounted },
                "rate" to true,
                "total" to true,
            ),
        )
        for (line in invoice.lines.sortedBy { it.position }) {
            page
                .append("<tr><td>")
                .append(encode(line.narration))
                .append("</td><td class=\"n\">")
                .append(number(line.quantity, "0.####"))
                .append("</td><td class=\"n\">")
                .append(line.unitPrice?.let(::money).orEmpty())
            if (discounted) {
                page.append("</td><td class=\"n\">")
                if (line.discountPercent.signum() != 0) page.append(number(line.discountPercent, "0.##"))
            }
            page
                .append("</td><td class=\"n\">")
                .append(number(line.taxRatePercent, "0.##"))
                .append("</td><td class=\"n\">")
                .append(money(line.lineTotal))
                .append("</td></tr>")
        }
        page.append("</tbody></table>")
        if (invoice.discountPercent.signum() != 0) InvoicePrintTables.documentDiscount(page, invoice, t)
    }

    private fun vatTable(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
        amounts: (InvoiceVatRow) -> List<BigDecimal>,
    ) {
        InvoicePrintTables.header(page, t, listOf("rate" to false, "base" to true, "vat" to true, "total" to true))
        for (row in invoice.vatRows.sortedBy { it.ratePercent }) {
            page.append("<tr><td>").append(number(row.ratePercent, "0.##")).append("</td>")
            amounts(row).forEach { page.append("<td class=\"n\">").append(money(it)).append("</td>") }
            page.append("</tr>")
        }
        page.append("</tbody></table>")
    }

    private fun totals(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
        snapshot: JsonNode,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        page
            .append("<h2>")
            .append(l(if (invoice.isCreditNote) "creditNote.total" else "grand"))
            .append(": ")
            .append(money(invoice.grandTotal ?: BigDecimal.ZERO))
            .append(' ')
            .append(encode(invoice.currency))
            .append("</h2>")
        if (invoice.isCreditNote) {
            val accountingCurrency = accountingCurrency(snapshot, invoice)
            if (accountingCurrency != invoice.currency) accounting(page, invoice, t, accountingCurrency)
        } else if (invoice.conversionRate.compareTo(BigDecimal.ONE) != 0) {
            page
                .append("<p>")
                .append(l("accounting"))
                .append(": ")
                .append(money(invoice.grandTotalAccounting ?: BigDecimal.ZERO))
                .append(" (&times; ")
                .append(number(invoice.conversionRate, "0.######"))
                .append(")</p>")
        }
        InvoicePrintTables.instalments(page, invoice, t)
        if (invoice.isReverseCharge) page.append("<p><strong>").append(l("reverse")).append("</strong></p>")
        if (!invoice.note.isNullOrBlank()) {
            page
                .append("<p>")
                .append(l("note"))
                .append(": ")
                .append(encode(invoice.note))
                .append("</p>")
        }
    }

    // A credit note in another currency than the accounting one states the rate and every amount in that currency too.
    private fun accounting(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
        accountingCurrency: String?,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        val currency = encode(accountingCurrency)
        page
            .append("<p>")
            .append(l("creditNote.rate"))
            .append(": ")
            .append(number(invoice.conversionRate, "0.######"))
            .append("</p><p>")
            .append(l("accounting"))
            .append(": ")
            .append(currency)
            .append("</p>")
        vatTable(page, invoice, t) { listOf(it.baseAccounting, it.vatAccounting, it.totalAccounting) }
        page
            .append("<p><strong>")
            .append(l("creditNote.total"))
            .append(": ")
            .append(money(invoice.grandTotalAccounting ?: BigDecimal.ZERO))
            .append(' ')
            .append(currency)
            .append("</strong></p>")
    }

    private fun party(
        title: String,
        party: JsonNode,
        t: Map<String, String>,
    ): String {
        val text =
            StringBuilder(
                "<div><h3>",
            ).append(title).append("</h3><p><strong>").append(encode(printedText(party, "name"))).append("</strong>")
        party.get("address")?.takeUnless { it.isNull }?.let { address ->
            text
                .append("<br>")
                .append(encode(printedText(address, "line1")))
                .append(", ")
                .append(encode(printedText(address, "city")))
                .append(' ')
                .append(encode(printedText(address, "postalCode")))
                .append(' ')
                .append(encode(printedText(address, "country")))
        }
        printedText(party, "registrationNumber")?.takeIf { it.isNotEmpty() }?.let {
            text
                .append("<br>")
                .append(encode(t.getValue("regno")))
                .append(": ")
                .append(encode(it))
        }
        printedText(party, "taxNumber")?.takeIf { it.isNotEmpty() }?.let {
            text
                .append("<br>")
                .append(encode(t.getValue("taxno")))
                .append(": ")
                .append(encode(it))
        }
        return text.append("</p></div>").toString()
    }
}
