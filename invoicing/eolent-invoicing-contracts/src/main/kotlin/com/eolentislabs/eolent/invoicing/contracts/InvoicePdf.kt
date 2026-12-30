package com.eolentislabs.eolent.invoicing.contracts

/**
 * Makes the PDF of an issued invoice or credit note (PRD PD1, PD2). The module decides what the document says (the same
 * facts as its printable page, from the same snapshot, in the same language) and hands them over as a [PrintedDocument];
 * an implementation only lays them out. `eolent-invoicing-pdf` is the implementation the add-on ships; an application
 * without one answers `409 Invoicing.Pdf.NotAvailable`.
 */
public fun interface InvoicePdfRenderer {
    /**
     * The bytes of the PDF.
     *
     * @throws PdfCharacterNotSupportedException when a text of the document has a character that no font of the
     * implementation has.
     */
    public fun render(document: PrintedDocument): ByteArray
}

/**
 * A document to print: a title with the document number and blocks in reading order. Every text is already formatted and
 * in the language of the document.
 */
public data class PrintedDocument(
    /** The language tag of the words. */
    val language: String,
    val title: String,
    val blocks: List<PrintedBlock>,
)

/** A part of a printed document. */
public sealed interface PrintedBlock

/** The parties (the seller and the customer), side by side. */
public data class PrintedParties(
    val parties: List<PrintedParty>,
) : PrintedBlock

/** One party: what it is, its name, and the address and numbers, a line each. */
public data class PrintedParty(
    val caption: String,
    val name: String,
    val lines: List<String>,
)

/** Labelled values, a line each. */
public data class PrintedFacts(
    val facts: List<PrintedFact>,
) : PrintedBlock

/** A labelled value. */
public data class PrintedFact(
    val label: String,
    val value: String,
)

/** A table, a text per column in every row. A long one continues on further pages with its column titles repeated. */
public data class PrintedTable(
    val columns: List<PrintedColumn>,
    val rows: List<List<String>>,
) : PrintedBlock

/** A column of a table. */
public data class PrintedColumn(
    val title: String,
    /** Whether it holds numbers, which are set to the right. */
    val isNumber: Boolean = false,
    /** Whether it takes the width the other columns do not need, and wraps its text. */
    val grows: Boolean = false,
)

/** A line or a paragraph of text; a line break in it is kept. */
public data class PrintedText(
    val text: String,
    val style: PrintedTextStyle = PrintedTextStyle.NORMAL,
) : PrintedBlock

/** How a text of a printed document stands out: plain, to notice, a heading, or the total of the document. */
public enum class PrintedTextStyle { NORMAL, STRONG, HEADING, TOTAL }

/**
 * A text of the document has a character that no configured font has: the document is refused rather than printed with
 * gaps (PRD PD2).
 */
public class PdfCharacterNotSupportedException(
    /** The character, as a Unicode code point. */
    public val codePoint: Int,
) : RuntimeException("No configured font can print the character U+%04X.".format(codePoint))
