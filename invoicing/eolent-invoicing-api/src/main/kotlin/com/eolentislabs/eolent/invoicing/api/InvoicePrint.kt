package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.Invoice
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * The printable invoice (PRD I11): one HTML page that the browser prints to PDF. It is built from the invoice and the snapshot
 * of the parties taken at confirmation, never from the live Parties records, in the language of the invoice, with the currency
 * of the invoice, the bank account of the invoice and the document number as the variable symbol. Every text that comes from
 * data is HTML-encoded.
 */
internal object InvoicePrint {
    private val json = JsonMapper.builder().build()

    private val labels: Map<String, Map<String, String>> =
        mapOf(
            "en" to
                mapOf(
                    "title" to "Invoice",
                    "seller" to "Seller",
                    "customer" to "Customer",
                    "regno" to "Registration no.",
                    "taxno" to "Tax no.",
                    "issued" to "Issued",
                    "taxpoint" to "Tax point",
                    "due" to "Due",
                    "vs" to "Variable symbol",
                    "bank" to "Bank account",
                    "narration" to "Description",
                    "qty" to "Quantity",
                    "price" to "Unit price",
                    "rate" to "VAT %",
                    "total" to "Total",
                    "base" to "Base",
                    "vat" to "VAT",
                    "grand" to "Total to pay",
                    "reverse" to "Reverse charge: the customer accounts for the VAT.",
                    "note" to "Note",
                    "accounting" to "In the accounting currency",
                ),
            "cs" to
                mapOf(
                    "title" to "Faktura",
                    "seller" to "Dodavatel",
                    "customer" to "Odběratel",
                    "regno" to "IČO",
                    "taxno" to "DIČ",
                    "issued" to "Datum vystavení",
                    "taxpoint" to "Datum zdanitelného plnění",
                    "due" to "Splatnost",
                    "vs" to "Variabilní symbol",
                    "bank" to "Bankovní účet",
                    "narration" to "Popis",
                    "qty" to "Množství",
                    "price" to "Cena za jednotku",
                    "rate" to "DPH %",
                    "total" to "Celkem",
                    "base" to "Základ",
                    "vat" to "DPH",
                    "grand" to "Celkem k úhradě",
                    "reverse" to "Daň odvede zákazník (přenesená daňová povinnost).",
                    "note" to "Poznámka",
                    "accounting" to "V účetní měně",
                ),
        )

    private const val STYLE =
        "body{font-family:sans-serif;margin:2rem;color:#111}table{border-collapse:collapse;width:100%;margin:1rem 0}" +
            "th,td{border-bottom:1px solid #ccc;padding:.3rem;text-align:left}td.n,th.n{text-align:right}" +
            ".parties{display:flex;gap:2rem}.parties div{flex:1}@media print{body{margin:0}}"

    /** The page for a confirmed invoice; the language is the part of the print language before a dash when supported, else English. */
    fun render(invoice: Invoice): String {
        val snapshot = json.readTree(checkNotNull(invoice.snapshot) { "Only a confirmed invoice is printed." })
        val code = (invoice.printLanguage ?: "en").substringBefore('-').lowercase()
        val t = labels[code] ?: labels.getValue("en")
        return StringBuilder()
            .also { page ->
                head(page, invoice, code, t, snapshot)
                lines(page, invoice, t)
                vatRows(page, invoice, t)
                totals(page, invoice, t)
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
        page
            .append("<!doctype html><html lang=\"")
            .append(encode(code))
            .append("\"><head><meta charset=\"utf-8\"><title>")
            .append(l("title"))
            .append(' ')
            .append(number)
            .append("</title><style>")
            .append(STYLE)
            .append("</style></head><body><h1>")
            .append(l("title"))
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
            .append(l("taxpoint"))
            .append(": ")
            .append(invoice.taxPointDate)
            .append(" &middot; ")
            .append(l("due"))
            .append(": ")
            .append(invoice.dueDate)
            .append("</p><p>")
            .append(l("vs"))
            .append(": <strong>")
            .append(number)
            .append("</strong>")
        snapshot.get("bank")?.takeUnless { it.isNull }?.let { bank ->
            val text = listOf("name", "iban", "accountNumber", "swift").mapNotNull { text(bank, it) }.filter { it.isNotBlank() }
            page
                .append(" &middot; ")
                .append(l("bank"))
                .append(": ")
                .append(encode(text.joinToString(" ")))
        }
        page.append("</p>")
    }

    private fun lines(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        page.append("<table><thead><tr>")
        for ((key, right) in listOf("narration" to false, "qty" to true, "price" to true, "rate" to true, "total" to true)) {
            page.append(if (right) "<th class=\"n\">" else "<th>").append(encode(t.getValue(key))).append("</th>")
        }
        page.append("</tr></thead><tbody>")
        for (line in invoice.lines.sortedBy { it.position }) {
            page
                .append("<tr><td>")
                .append(encode(line.narration))
                .append("</td><td class=\"n\">")
                .append(number(line.quantity, "0.####"))
                .append("</td><td class=\"n\">")
                .append(line.unitPrice?.let(::money).orEmpty())
                .append("</td><td class=\"n\">")
                .append(number(line.taxRatePercent, "0.##"))
                .append("</td><td class=\"n\">")
                .append(money(line.lineTotal))
                .append("</td></tr>")
        }
        page.append("</tbody></table>")
    }

    private fun vatRows(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        page.append("<table><thead><tr>")
        for ((key, right) in listOf("rate" to false, "base" to true, "vat" to true, "total" to true)) {
            page.append(if (right) "<th class=\"n\">" else "<th>").append(encode(t.getValue(key))).append("</th>")
        }
        page.append("</tr></thead><tbody>")
        for (row in invoice.vatRows.sortedBy { it.ratePercent }) {
            page
                .append("<tr><td>")
                .append(number(row.ratePercent, "0.##"))
                .append("</td><td class=\"n\">")
                .append(money(row.base))
                .append("</td><td class=\"n\">")
                .append(money(row.vat))
                .append("</td><td class=\"n\">")
                .append(money(row.total))
                .append("</td></tr>")
        }
        page.append("</tbody></table>")
    }

    private fun totals(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        page
            .append("<h2>")
            .append(l("grand"))
            .append(": ")
            .append(money(invoice.grandTotal ?: BigDecimal.ZERO))
            .append(' ')
            .append(encode(invoice.currency))
            .append("</h2>")
        if (invoice.conversionRate.compareTo(BigDecimal.ONE) != 0) {
            page
                .append("<p>")
                .append(l("accounting"))
                .append(": ")
                .append(money(invoice.grandTotalAccounting ?: BigDecimal.ZERO))
                .append(" (&times; ")
                .append(number(invoice.conversionRate, "0.######"))
                .append(")</p>")
        }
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

    private fun party(
        title: String,
        party: JsonNode,
        t: Map<String, String>,
    ): String {
        val text =
            StringBuilder(
                "<div><h3>",
            ).append(title).append("</h3><p><strong>").append(encode(text(party, "name"))).append("</strong>")
        party.get("address")?.takeUnless { it.isNull }?.let { address ->
            text
                .append("<br>")
                .append(encode(text(address, "line1")))
                .append(", ")
                .append(encode(text(address, "city")))
                .append(' ')
                .append(encode(text(address, "postalCode")))
                .append(' ')
                .append(encode(text(address, "country")))
        }
        text(party, "registrationNumber")?.takeIf { it.isNotEmpty() }?.let {
            text
                .append("<br>")
                .append(encode(t.getValue("regno")))
                .append(": ")
                .append(encode(it))
        }
        text(party, "taxNumber")?.takeIf { it.isNotEmpty() }?.let {
            text
                .append("<br>")
                .append(encode(t.getValue("taxno")))
                .append(": ")
                .append(encode(it))
        }
        return text.append("</p></div>").toString()
    }

    private fun text(
        node: JsonNode,
        name: String,
    ): String? = node.get(name)?.takeIf { it.isString }?.stringValue()

    private fun format(pattern: String) =
        DecimalFormat(pattern, DecimalFormatSymbols(Locale.ROOT)).also { it.roundingMode = RoundingMode.HALF_UP }

    private fun number(
        value: BigDecimal,
        pattern: String,
    ): String = format(pattern).format(value)

    /** Two decimals, a space between the thousands (the .NET module writes the same). */
    private fun money(value: BigDecimal): String = format("#,##0.00").format(value).replace(',', ' ')

    /** HTML-encoding of everything that comes from data: `& < > " '`. */
    private fun encode(text: String?): String =
        buildString {
            for (c in text.orEmpty()) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(c)
                }
            }
        }
}
