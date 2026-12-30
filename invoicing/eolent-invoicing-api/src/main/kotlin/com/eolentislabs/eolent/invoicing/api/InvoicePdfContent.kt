package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.contracts.PrintedBlock
import com.eolentislabs.eolent.invoicing.contracts.PrintedColumn
import com.eolentislabs.eolent.invoicing.contracts.PrintedDocument
import com.eolentislabs.eolent.invoicing.contracts.PrintedFact
import com.eolentislabs.eolent.invoicing.contracts.PrintedFacts
import com.eolentislabs.eolent.invoicing.contracts.PrintedParties
import com.eolentislabs.eolent.invoicing.contracts.PrintedParty
import com.eolentislabs.eolent.invoicing.contracts.PrintedTable
import com.eolentislabs.eolent.invoicing.contracts.PrintedText
import com.eolentislabs.eolent.invoicing.contracts.PrintedTextStyle
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceVatRow
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

/**
 * What the PDF of an invoice (PRD PD1) or credit note says: the facts of the printable page ([InvoicePrint], I11 and
 * CN12), from the same snapshot, with the same words and number formats. A fact added to the page is added here too;
 * `PdfParityTest` compares the two. Nothing is encoded: the texts are the data itself.
 */
internal object InvoicePdfContent {
    private val json = JsonMapper.builder().build()

    fun of(invoice: Invoice): PrintedDocument {
        val snapshot = json.readTree(checkNotNull(invoice.snapshot) { "Only a confirmed invoice is printed." })
        val (code, t) = InvoicePrintLabels.forTag(printLanguage(snapshot, invoice))
        val credit = invoice.isCreditNote
        val title = "${t.getValue(if (credit) "creditNote.title" else "title")} ${invoice.documentNumber}"
        val blocks =
            mutableListOf<PrintedBlock>(
                PrintedParties(
                    listOf(
                        party(t.getValue("seller"), snapshot.get("seller"), t),
                        party(t.getValue("customer"), snapshot.get("customer"), t),
                    ),
                ),
            )
        blocks += facts(invoice, snapshot, t)
        lines(blocks, invoice, t)
        totals(blocks, invoice, snapshot, t)
        return PrintedDocument(code, title, blocks)
    }

    private fun facts(
        invoice: Invoice,
        snapshot: JsonNode,
        t: Map<String, String>,
    ): PrintedFacts {
        val credit = invoice.isCreditNote
        val facts = mutableListOf<PrintedFact>()

        fun fact(
            key: String,
            value: String,
        ) = facts.add(PrintedFact(t.getValue(key), value))
        fact("issued", invoice.issueDate.toString())
        fact(if (credit) "creditNote.date" else "taxpoint", invoice.taxPointDate.toString())
        val variableSymbol =
            if (credit) {
                val corrected = correctedNumber(snapshot, invoice)
                fact("creditNote.corrects", corrected)
                fact("creditNote.reason", invoice.reason.orEmpty())
                corrected
            } else {
                fact("due", invoice.dueDate.toString())
                invoice.documentNumber.orEmpty()
            }
        fact("vs", variableSymbol)
        if (!credit) {
            snapshot.get("bank")?.takeUnless { it.isNull }?.let { bank ->
                val text = listOf("name", "iban", "accountNumber", "swift").mapNotNull { printedText(bank, it) }
                fact("bank", text.filter { it.isNotBlank() }.joinToString(" "))
            }
            fact("method", t.getValue("method." + invoice.paymentMethod))
        }
        return PrintedFacts(facts)
    }

    // The lines, with the column of the line discount only when a line has one, and with a document discount the subtotal
    // and the discount of each rate (PRD DC4).
    private fun lines(
        blocks: MutableList<PrintedBlock>,
        invoice: Invoice,
        t: Map<String, String>,
    ) {
        val discounted = invoice.lines.any { it.discountPercent.signum() != 0 }
        val columns =
            listOfNotNull(
                PrintedColumn(t.getValue("narration"), grows = true),
                PrintedColumn(t.getValue("qty"), isNumber = true),
                PrintedColumn(t.getValue("price"), isNumber = true),
                PrintedColumn(t.getValue("discount"), isNumber = true).takeIf { discounted },
                PrintedColumn(t.getValue("rate"), isNumber = true),
                PrintedColumn(t.getValue("total"), isNumber = true),
            )
        blocks +=
            PrintedTable(
                columns,
                invoice.lines.sortedBy { it.position }.map { line ->
                    listOfNotNull(
                        line.narration,
                        number(line.quantity, "0.####"),
                        line.unitPrice?.let(::money).orEmpty(),
                        if (discounted) {
                            if (line.discountPercent.signum() == 0) "" else number(line.discountPercent, "0.##")
                        } else {
                            null
                        },
                        number(line.taxRatePercent, "0.##"),
                        money(line.lineTotal),
                    )
                },
            )
        if (invoice.discountPercent.signum() == 0) return
        blocks += PrintedText("${t.getValue("subtotal")}: ${money(invoice.vatRows.sumOf { it.base + it.discount })}")
        blocks += PrintedText("${t.getValue("discount.document")}: ${number(invoice.discountPercent, "0.##")} %")
        blocks +=
            PrintedTable(
                listOf(
                    PrintedColumn(t.getValue("rate")),
                    PrintedColumn(t.getValue("subtotal"), isNumber = true),
                    PrintedColumn(t.getValue("discount.document"), isNumber = true),
                ),
                invoice.vatRows.sortedBy { it.ratePercent }.map {
                    listOf(number(it.ratePercent, "0.##"), money(it.base + it.discount), money(it.discount.negate()))
                },
            )
    }

    private fun totals(
        blocks: MutableList<PrintedBlock>,
        invoice: Invoice,
        snapshot: JsonNode,
        t: Map<String, String>,
    ) {
        val credit = invoice.isCreditNote

        fun l(key: String) = t.getValue(key)
        blocks += recapitulation(invoice, t) { listOf(it.base, it.vat, it.total) }
        blocks +=
            PrintedText(
                "${l(if (credit) "creditNote.total" else "grand")}: ${money(invoice.grandTotal ?: BigDecimal.ZERO)} ${invoice.currency}",
                PrintedTextStyle.TOTAL,
            )
        val rate = number(invoice.conversionRate, "0.######")
        val accountingTotal = money(invoice.grandTotalAccounting ?: BigDecimal.ZERO)
        if (credit) {
            val accountingCurrency = accountingCurrency(snapshot, invoice)
            if (accountingCurrency != invoice.currency) {
                blocks += PrintedText("${l("creditNote.rate")}: $rate")
                blocks += PrintedText("${l("accounting")}: $accountingCurrency", PrintedTextStyle.HEADING)
                blocks += recapitulation(invoice, t) { listOf(it.baseAccounting, it.vatAccounting, it.totalAccounting) }
                blocks +=
                    PrintedText("${l("creditNote.total")}: $accountingTotal $accountingCurrency", PrintedTextStyle.STRONG)
            }
        } else if (invoice.conversionRate.compareTo(BigDecimal.ONE) != 0) {
            blocks += PrintedText("${l("accounting")}: $accountingTotal (× $rate)")
        }
        if (invoice.instalments.isNotEmpty()) {
            blocks += PrintedText(l("instalments"), PrintedTextStyle.HEADING)
            blocks +=
                PrintedTable(
                    listOf(PrintedColumn(l("due")), PrintedColumn(l("instalments.amount"), isNumber = true)),
                    invoice.instalments.sortedBy { it.dueDate }.map { listOf(it.dueDate.toString(), money(it.amount)) },
                )
        }
        if (invoice.isReverseCharge) blocks += PrintedText(l("reverse"), PrintedTextStyle.STRONG)
        if (!invoice.note.isNullOrBlank()) blocks += PrintedText("${l("note")}: ${invoice.note}")
    }

    private fun recapitulation(
        invoice: Invoice,
        t: Map<String, String>,
        amounts: (InvoiceVatRow) -> List<BigDecimal>,
    ) = PrintedTable(
        listOf(PrintedColumn(t.getValue("rate"))) +
            listOf("base", "vat", "total").map { PrintedColumn(t.getValue(it), isNumber = true) },
        invoice.vatRows.sortedBy { it.ratePercent }.map { row ->
            listOf(number(row.ratePercent, "0.##")) + amounts(row).map(::money)
        },
    )

    private fun party(
        caption: String,
        party: JsonNode,
        t: Map<String, String>,
    ): PrintedParty {
        val lines = mutableListOf<String>()
        party.get("address")?.takeUnless { it.isNull }?.let { address ->
            fun part(name: String) = printedText(address, name).orEmpty()
            lines += "${part("line1")}, ${part("city")} ${part("postalCode")} ${part("country")}"
        }
        printedText(party, "registrationNumber")?.takeIf { it.isNotEmpty() }?.let { lines += "${t.getValue("regno")}: $it" }
        printedText(party, "taxNumber")?.takeIf { it.isNotEmpty() }?.let { lines += "${t.getValue("taxno")}: $it" }
        return PrintedParty(caption, printedText(party, "name").orEmpty(), lines)
    }
}
