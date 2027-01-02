package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceLine
import com.eolentislabs.eolent.invoicing.domain.Rounding
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/** The language a document with the print language [of] is really printed in: a released one (PRD IS1). */
public interface PrintedLanguage {
    public fun of(tag: String?): String

    /** The words of the page in [language], a language [of] answers, by key. */
    public fun words(language: String): Map<String, String>
}

/**
 * What a confirmed or loaded document keeps of its own beside the parties and the bank account (PRD IS1, ADR 0057): the
 * snapshot's version, the language, the layout and the words it is printed with, the currencies, the number of the
 * corrected invoice and the names of what each line refers to.
 */
public class DocumentCopies(
    private val sellers: SellerStore,
    private val rates: TaxRateStore,
    private val catalog: CatalogStore,
    private val language: PrintedLanguage,
) {
    private val factory = JsonNodeFactory.instance
    private val json = JsonMapper.builder().build()

    /**
     * [snapshot] with what it lacks of the copy of [document]; a value it has is never changed. [invoice] is the corrected
     * invoice of a credit note, which gives the number and the names of the lines it credits. [completedLater] marks a copy
     * made after the document was issued (PRD IS4).
     */
    public fun complete(
        snapshot: String,
        document: Invoice,
        invoice: Invoice? = null,
        completedLater: Boolean = false,
    ): String {
        val copy = json.readTree(snapshot) as ObjectNode

        fun add(
            name: String,
            value: () -> JsonNode,
        ) {
            if (!copy.has(name)) copy.set(name, value())
        }
        add("version") { factory.numberNode(VERSION) }
        add("language") { factory.stringNode(language.of(document.printLanguage)) }
        add("labels") {
            val words = factory.objectNode()
            language.words(copy.get("language").asString()).forEach { (key, word) -> words.put(key, word) }
            words
        }
        add("layout") { factory.stringNode(LAYOUT) }
        add("currencyDecimals") { factory.numberNode(Rounding.DECIMALS) }
        add("accountingCurrency") { factory.stringNode(accountingCurrency(document)) }
        if (document.isCreditNote) {
            add("correctedDocumentNumber") { text(invoice?.documentNumber) }
        }
        add("lines") { lines(document, invoice) }
        if (completedLater) add("completedLater") { factory.booleanNode(true) }
        return copy.toString()
    }

    /** The accounting currency of a document: its own, else (a row older than the property) its seller's. */
    public fun accountingCurrency(document: Invoice): String =
        document.accountingCurrency ?: checkNotNull(sellers.find(document.sellerId)) { "A document has a seller." }.accountingCurrency

    private fun lines(
        document: Invoice,
        invoice: Invoice?,
    ): JsonNode {
        val invoiced =
            invoice
                ?.snapshot
                ?.let { json.readTree(it).get("lines") }
                ?.values()
                ?.associateBy { it.get("lineId").asString() }
                .orEmpty()
        val array = factory.arrayNode()
        for (line in document.lines.sortedBy { it.position }) {
            // A line credited by line says what the invoice said of it: a credit note reads nothing anew (PRD CN2).
            val credited = line.correctsLineId?.let { invoiced[it.toString()] }
            val entry = if (credited != null) (credited.deepCopy() as ObjectNode) else read(line, invoice, invoiced)
            entry.put("lineId", line.id.toString())
            array.add(entry)
        }
        return array
    }

    private fun read(
        line: InvoiceLine,
        invoice: Invoice?,
        invoiced: Map<String, JsonNode>,
    ): ObjectNode {
        val product = line.productId?.let(catalog::findProduct)
        // A credited rate takes the name the invoice has for it.
        val sameRate =
            invoice?.lines?.firstOrNull { it.taxRateId == line.taxRateId }?.let { invoiced[it.id.toString()] }
        return factory.objectNode().also {
            it.put("lineId", line.id.toString())
            it.put("productCode", product?.sku)
            it.put("productName", product?.name)
            it.put("unit", product?.let { p -> catalog.findUnit(p.unitId)?.name })
            val taxRateName = sameRate?.get("taxRateName")
            if (taxRateName != null) it.set("taxRateName", taxRateName) else it.put("taxRateName", rates.find(line.taxRateId)?.name)
        }
    }

    private fun text(value: String?): JsonNode = if (value == null) factory.nullNode() else factory.stringNode(value)

    public companion object {
        /** The version of the snapshot; one without a version is older than IS1. */
        public const val VERSION: Int = 2

        /** The layout of the printed page a document is issued with; a change of what the page shows is a new one. */
        public const val LAYOUT: String = "1"
    }
}
