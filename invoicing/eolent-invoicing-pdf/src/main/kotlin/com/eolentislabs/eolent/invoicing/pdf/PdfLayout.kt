package com.eolentislabs.eolent.invoicing.pdf

import com.eolentislabs.eolent.invoicing.contracts.PrintedDocument
import com.eolentislabs.eolent.invoicing.contracts.PrintedFacts
import com.eolentislabs.eolent.invoicing.contracts.PrintedParties
import com.eolentislabs.eolent.invoicing.contracts.PrintedTable
import com.eolentislabs.eolent.invoicing.contracts.PrintedText
import com.eolentislabs.eolent.invoicing.contracts.PrintedTextStyle

/** A run of text at its place: the left end of its baseline, in points from the top left of the page. */
internal data class PlacedText(
    val x: Float,
    val y: Float,
    val size: Float,
    val run: TextRun,
)

/** A horizontal rule. */
internal data class PlacedRule(
    val left: Float,
    val right: Float,
    val y: Float,
)

/** What one page holds. */
internal class PdfPage {
    val texts = mutableListOf<PlacedText>()
    val rules = mutableListOf<PlacedRule>()
}

internal const val PAGE_WIDTH = 595f
internal const val PAGE_HEIGHT = 842f
private const val MARGIN = 42f
private const val CONTENT = PAGE_WIDTH - 2 * MARGIN
private const val BOTTOM = PAGE_HEIGHT - 56f
private const val SIZE = 9.5f
private const val GAP = 10f
private const val PAD = 4f
private const val HEADER = 20f
private const val FOOT = 30f
private const val RULE_RISE = 2f
private const val LABEL_SHARE = 0.4f
private const val LABEL_GAP = 12f

// What the growing column of a table keeps at least, and what it keeps when titles are given their whole width.
private const val LEAST_GROWING = 110f
private const val ROOMY_GROWING = 180f

private const val LEADING = 1.4f

// Sizes of the letters, in points.
private const val TITLE_SIZE = 16f
private const val TOTAL_SIZE = 13f
private const val HEADING_SIZE = 11f
private const val NAME_SIZE = 11f
private const val TABLE_SIZE = 9f
private const val CAPTION_SIZE = 8.5f
private const val SMALL_SIZE = 8f
private const val LEAST_SIZE = 5f
private const val SIZE_STEP = 0.5f

private fun lineHeight(size: Float) = size * LEADING

/**
 * Places the blocks of a document on A4 pages: what does not fit goes to the next page, a table repeats its column titles
 * there, and every page says which of how many it is.
 */
internal class PdfLayout private constructor(
    private val text: PdfText,
    private val title: String,
) {
    private val pages = mutableListOf<PdfPage>()
    private var y = 0f

    private val page: PdfPage get() = pages.last()

    private fun newPage() {
        pages.add(PdfPage())
        y = MARGIN
        // A page after the first says whose page it is.
        if (pages.size > 1) {
            place(MARGIN, y + SMALL_SIZE, title, bold = false, size = SMALL_SIZE)
            y += HEADER
        }
    }

    private fun need(height: Float) {
        if (y + height > BOTTOM) newPage()
    }

    private fun place(
        x: Float,
        baseline: Float,
        line: String,
        bold: Boolean,
        size: Float,
    ) {
        var left = x
        for (run in text.runs(line, bold, size)) {
            page.texts.add(PlacedText(left, baseline, size, run))
            left += run.width
        }
    }

    // Writes lines from the current place down, going on to new pages.
    private fun paragraph(
        content: String,
        bold: Boolean,
        size: Float,
    ) {
        for (line in text.wrap(PdfText.clean(content), bold, size, CONTENT)) {
            need(lineHeight(size))
            place(MARGIN, y + size, line, bold, size)
            y += lineHeight(size)
        }
    }

    private fun styled(block: PrintedText) {
        val (bold, size) =
            when (block.style) {
                PrintedTextStyle.NORMAL -> false to SIZE
                PrintedTextStyle.STRONG -> true to SIZE
                PrintedTextStyle.HEADING -> true to HEADING_SIZE
                PrintedTextStyle.TOTAL -> true to TOTAL_SIZE
            }
        // A heading does not stay alone at the foot of a page.
        if (block.style == PrintedTextStyle.HEADING) {
            y += PAD
            need(HEADING_ROOM)
        }
        paragraph(block.text, bold, size)
        y += if (block.style == PrintedTextStyle.TOTAL) GAP else PAD
    }

    private fun parties(block: PrintedParties) {
        if (block.parties.isEmpty()) return
        val width = (CONTENT - GAP * (block.parties.size - 1)) / block.parties.size
        val columns =
            block.parties.map { party ->
                val parts =
                    listOf(Triple(party.caption, false, CAPTION_SIZE), Triple(party.name, true, NAME_SIZE)) +
                        party.lines.map { Triple(it, false, SIZE) }
                parts.flatMap { (content, bold, size) ->
                    text.wrap(PdfText.clean(content), bold, size, width).map { Triple(it, bold, size) }
                }
            }
        // The columns run side by side, row by row, so a very long name or address goes on to the next page like any text.
        for (row in 0 until columns.maxOf { it.size }) {
            val height = lineHeight(columns.maxOf { it.getOrNull(row)?.third ?: 0f })
            need(height)
            columns.forEachIndexed { i, column ->
                column.getOrNull(row)?.let { (line, bold, size) -> place(MARGIN + i * (width + GAP), y + size, line, bold, size) }
            }
            y += height
        }
        y += GAP
    }

    private fun facts(block: PrintedFacts) {
        if (block.facts.isEmpty()) return
        val labels = block.facts.map { PdfText.clean(it.label) + ":" }
        val column = minOf(CONTENT * LABEL_SHARE, labels.maxOf { text.width(it, false, SIZE) } + LABEL_GAP)
        labels.forEachIndexed { i, label ->
            val left = text.wrap(label, false, SIZE, column - LABEL_GAP / 2)
            val right = text.wrap(PdfText.clean(block.facts[i].value), true, SIZE, CONTENT - column)
            for (row in 0 until maxOf(left.size, right.size)) {
                need(lineHeight(SIZE))
                left.getOrNull(row)?.let { place(MARGIN, y + SIZE, it, false, SIZE) }
                right.getOrNull(row)?.let { place(MARGIN + column, y + SIZE, it, true, SIZE) }
                y += lineHeight(SIZE)
            }
        }
        y += GAP
    }

    private fun table(table: PrintedTable) {
        val (size, widths) = columns(table)
        val height = lineHeight(size)
        val titles =
            table.columns.mapIndexed { i, c -> text.wrap(PdfText.clean(c.title), true, size, widths[i] - 2 * PAD) }
        val titleHeight = titles.maxOf { it.size } * height + PAD
        val rows =
            table.rows.map { row ->
                table.columns.indices.map { i -> text.wrap(PdfText.clean(row[i]), false, size, widths[i] - 2 * PAD) }
            }

        fun cells(
            content: List<List<String>>,
            bold: Boolean,
            first: Int,
            count: Int,
        ) {
            var x = MARGIN
            for (i in widths.indices) {
                content[i].drop(first).take(count).forEachIndexed { line, value ->
                    val left = if (table.columns[i].isNumber) x + widths[i] - PAD - text.width(value, bold, size) else x + PAD
                    place(left, y + line * height + size, value, bold, size)
                }
                x += widths[i]
            }
        }

        fun heading() {
            cells(titles, true, 0, titles.maxOf { it.size })
            y += titleHeight
            page.rules.add(PlacedRule(MARGIN, MARGIN + CONTENT, y - RULE_RISE))
        }

        // The titles never stand without a row below them.
        need(titleHeight + if (rows.isEmpty()) 0f else height + PAD)
        heading()
        for (row in rows) {
            val lines = row.maxOf { it.size }
            val needed = lines * height + PAD
            // A row is kept on one page unless no page can hold it.
            if (y + needed > BOTTOM && needed <= BOTTOM - MARGIN - HEADER - titleHeight) {
                newPage()
                heading()
            }
            var done = 0
            while (done < lines) {
                val fit = ((BOTTOM - y - PAD) / height).toInt()
                if (fit < 1) {
                    newPage()
                    heading()
                    continue
                }
                val count = minOf(fit, lines - done)
                cells(row, false, done, count)
                y += count * height + PAD
                done += count
            }
            page.rules.add(PlacedRule(MARGIN, MARGIN + CONTENT, y - RULE_RISE))
        }
        y += GAP
    }

    // A column is as wide as its widest number or text; its title wraps between words when there is no room. The growing
    // column takes the rest. Large numbers make the letters smaller before the columns overlap.
    private fun columns(table: PrintedTable): Pair<Float, FloatArray> {
        var size = TABLE_SIZE
        val growing = table.columns.count { it.grows }
        while (true) {
            val widths =
                FloatArray(table.columns.size) { i ->
                    val column = table.columns[i]
                    val words = PdfText.clean(column.title).split(' ', '\n').map { text.width(it, true, size) }
                    val cells =
                        if (column.grows) emptyList() else table.rows.map { text.width(PdfText.clean(it[i]), false, size) }
                    ((words + cells).maxOrNull() ?: 0f) + 2 * PAD
                }
            var free = CONTENT - widths.sum()
            if (free >= growing * LEAST_GROWING || size <= LEAST_SIZE) {
                // A title stays on one line while the growing column keeps room enough.
                for (i in widths.indices) {
                    val whole = text.width(PdfText.clean(table.columns[i].title).replace('\n', ' '), true, size) + 2 * PAD
                    if (!table.columns[i].grows && whole > widths[i] && free - (whole - widths[i]) >= growing * ROOMY_GROWING) {
                        free -= whole - widths[i]
                        widths[i] = whole
                    }
                }
                val share = if (growing > 0) growing else widths.size
                for (i in widths.indices) {
                    if (growing == 0 || table.columns[i].grows) widths[i] += free / share
                }
                return size to widths
            }
            size -= SIZE_STEP
        }
    }

    private fun number() {
        pages.forEachIndexed { i, numbered ->
            val label = "${i + 1} / ${pages.size}"
            var x = (PAGE_WIDTH - text.width(label, false, SMALL_SIZE)) / 2
            for (run in text.runs(label, false, SMALL_SIZE)) {
                numbered.texts.add(PlacedText(x, PAGE_HEIGHT - FOOT, SMALL_SIZE, run))
                x += run.width
            }
        }
    }

    companion object {
        private const val HEADING_ROOM = 70f

        fun of(
            document: PrintedDocument,
            text: PdfText,
        ): List<PdfPage> {
            val layout = PdfLayout(text, PdfText.clean(document.title))
            layout.newPage()
            layout.paragraph(layout.title, bold = true, size = TITLE_SIZE)
            layout.y += GAP
            for (block in document.blocks) {
                when (block) {
                    is PrintedParties -> layout.parties(block)
                    is PrintedFacts -> layout.facts(block)
                    is PrintedTable -> layout.table(block)
                    is PrintedText -> layout.styled(block)
                }
            }
            layout.number()
            return layout.pages
        }
    }
}
