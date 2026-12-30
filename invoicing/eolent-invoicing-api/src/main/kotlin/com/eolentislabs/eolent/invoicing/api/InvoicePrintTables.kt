package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.Invoice

/** The tables of the printed invoice that only some documents have: the document discount and the instalments. */
internal object InvoicePrintTables {
    fun header(
        page: StringBuilder,
        t: Map<String, String>,
        columns: List<Pair<String, Boolean>>,
    ) {
        page.append("<table><thead><tr>")
        for ((key, right) in columns) {
            page.append(if (right) "<th class=\"n\">" else "<th>").append(encode(t.getValue(key))).append("</th>")
        }
        page.append("</tr></thead><tbody>")
    }

    // With a document discount: the subtotal of the lines, the percent and the discount of each rate, before the bases and
    // the VAT (PRD DC4).
    fun documentDiscount(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        fun l(key: String) = encode(t.getValue(key))
        page
            .append("<p>")
            .append(l("subtotal"))
            .append(": ")
            .append(money(invoice.vatRows.sumOf { it.base + it.discount }))
            .append("</p><p>")
            .append(l("discount.document"))
            .append(": ")
            .append(number(invoice.discountPercent, "0.##"))
            .append(" %</p>")
        header(page, t, listOf("rate" to false, "subtotal" to true, "discount.document" to true))
        for (row in invoice.vatRows.sortedBy { it.ratePercent }) {
            page
                .append("<tr><td>")
                .append(number(row.ratePercent, "0.##"))
                .append("</td><td class=\"n\">")
                .append(money(row.base + row.discount))
                .append("</td><td class=\"n\">")
                .append(money(row.discount.negate()))
                .append("</td></tr>")
        }
        page.append("</tbody></table>")
    }

    // The instalments, after the totals (PRD IP1).
    fun instalments(
        page: StringBuilder,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        if (invoice.instalments.isEmpty()) return
        page.append("<h3>").append(encode(t.getValue("instalments"))).append("</h3>")
        header(page, t, listOf("due" to false, "instalments.amount" to true))
        for (instalment in invoice.instalments.sortedBy { it.dueDate }) {
            page
                .append("<tr><td>")
                .append(instalment.dueDate)
                .append("</td><td class=\"n\">")
                .append(money(instalment.amount))
                .append("</td></tr>")
        }
        page.append("</tbody></table>")
    }
}
