package com.eolentislabs.eolent.invoicing.pdf

import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import com.eolentislabs.eolent.invoicing.contracts.PdfCharacterNotSupportedException
import com.eolentislabs.eolent.invoicing.contracts.PrintedBlock
import com.eolentislabs.eolent.invoicing.contracts.PrintedColumn
import com.eolentislabs.eolent.invoicing.contracts.PrintedDocument
import com.eolentislabs.eolent.invoicing.contracts.PrintedTable
import com.eolentislabs.eolent.invoicing.contracts.PrintedText
import com.eolentislabs.eolent.invoicing.contracts.PrintedTextStyle
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The layout and the fonts of the PDF artifact (PRD PD2). */
class PdfRendererTest {
    private fun renderer(vararg files: Path): InvoicePdfRenderer = PdfBoxInvoicePdfRenderer(files.toList())

    private fun document(vararg blocks: PrintedBlock) = PrintedDocument("cs", "Faktura 20260001", blocks.toList())

    private fun pages(pdf: ByteArray): List<String> =
        Loader.loadPDF(pdf).use { document ->
            (1..document.numberOfPages).map { page ->
                PDFTextStripper()
                    .apply {
                        startPage = page
                        endPage = page
                    }.getText(document)
            }
        }

    private fun text(pdf: ByteArray) = pages(pdf).joinToString("\n")

    // The names of the fonts of the file, each of them embedded.
    private fun fonts(pdf: ByteArray): List<String> =
        Loader.loadPDF(pdf).use { document ->
            document.pages.flatMap { page ->
                page.resources.fontNames.map { name ->
                    val font = page.resources.getFont(name)
                    assertTrue(font.isEmbedded, "${font.name} is not embedded")
                    font.name
                }
            }
        }

    private fun lines(count: Int) =
        PrintedTable(
            listOf(PrintedColumn("Popis", grows = true), PrintedColumn("Množství", isNumber = true), PrintedColumn("Celkem", true)),
            (1..count).map { listOf("Položka %03d ".format(it) + if (it % 10 == 0) "x".repeat(200) else "služba", "1", "$it.00") },
        )

    @Test
    @Trait("requirement", "PD2")
    fun `a long document continues on further pages with the column titles repeated and page numbers`() {
        val pages = pages(renderer().render(document(lines(120), PrintedText("Celkem k úhradě: 7 260.00 CZK", PrintedTextStyle.TOTAL))))

        assertTrue(pages.size >= 3, "${pages.size} pages")
        pages.forEachIndexed { i, page ->
            for (expected in listOf("Popis", "Množství", "${i + 1} / ${pages.size}", "Faktura 20260001")) {
                assertTrue(expected in page, "$expected is not on page ${i + 1}:\n$page")
            }
        }
        val all = pages.joinToString("\n")
        for (i in 1..120) assertTrue("Položka %03d".format(i) in all, "line $i")
        assertTrue("Celkem k úhradě: 7 260.00 CZK" in pages.last())
        // A word with no space is broken, not cut off.
        assertEquals(12 * 200, all.count { it == 'x' })
    }

    @Test
    @Trait("requirement", "PD2")
    fun `a text longer than a page and a cell longer than a page are printed whole`() {
        val note = (1..90).joinToString("\n") { "řádek %02d".format(it) }
        val cell = (1..90).joinToString("\n") { "bod %02d".format(it) }

        val all =
            text(
                renderer().render(
                    document(PrintedTable(listOf(PrintedColumn("Popis", grows = true)), listOf(listOf(cell))), PrintedText(note)),
                ),
            )

        for (i in 1..90) {
            assertTrue("řádek %02d".format(i) in all, "row $i")
            assertTrue("bod %02d".format(i) in all, "point $i")
        }
    }

    @Test
    @Trait("requirement", "PD2")
    fun `the font is embedded as a subset and Greek and Cyrillic are printed`() {
        val pdf =
            renderer().render(
                document(PrintedText("Ελληνικά Кириллица Zürich łódź ğ"), PrintedText("tučně", PrintedTextStyle.STRONG)),
            )

        assertTrue("Ελληνικά Кириллица Zürich łódź ğ" in text(pdf), text(pdf))
        for (name in fonts(pdf)) assertTrue(Regex("^[A-Z]{6}\\+NotoSans.*").matches(name), name)
        // The two font files are 620 kB each.
        assertTrue(pdf.size in 1_000..150_000, "${pdf.size} bytes")
    }

    @Test
    @Trait("requirement", "PD2")
    fun `letters that a font would join into one are printed one by one and can be read back`() {
        val words = "office affluent fjord fi fl ffi Th"

        assertTrue(words in text(renderer().render(document(PrintedText(words)))))
    }

    @Test
    @Trait("requirement", "PD2")
    fun `a character no font has or that needs shaping is refused`() {
        for ((content, codePoint) in listOf("茶" to 0x8336, "\uD83D\uDE00" to 0x1F600, "שלום" to 0x05E9, "مرحبا" to 0x0645, "क" to 0x0915)) {
            val refused = assertFailsWith<PdfCharacterNotSupportedException> { renderer().render(document(PrintedText("a $content"))) }
            assertEquals(codePoint, refused.codePoint)
        }
    }

    @Test
    @Trait("requirement", "PD2")
    fun `composed and invisible characters do not make a document refused`() {
        // A decomposed r with a caron, a soft hyphen, a zero width space, a byte order mark and a tab.
        val printed = text(renderer().render(document(PrintedText("R\u030cehor\u030c\u00ad\u200b\ufeff\ta\r\nb"))))

        assertTrue("Řehoř a" in printed, printed)
    }

    @Test
    @Trait("requirement", "PD2")
    fun `documents made at the same time are each whole`() {
        val renderer = renderer()
        Executors.newFixedThreadPool(4).use { pool ->
            val made = (1..16).map { i -> i to pool.submit<ByteArray> { renderer.render(document(PrintedText("doklad číslo $i ŽŠČŘ"))) } }
            for ((i, pdf) in made) assertTrue("doklad číslo $i ŽŠČŘ" in text(pdf.get()), "document $i")
        }
    }

    @Test
    @Trait("requirement", "PD2")
    fun `a font file of the deployment prints what the bundled font does not have`() {
        val file = Files.createTempFile("eolent-test-", ".ttf")
        try {
            Files.write(file, fontWithOnly(PRIVATE_USE))
            val document = document(PrintedText("A \uE000"))
            assertFailsWith<PdfCharacterNotSupportedException> { renderer().render(document) }

            val pdf = renderer(file).render(document)

            assertTrue("\uE000" in text(pdf), text(pdf))
            assertTrue(pdf.size in 1_000..150_000, "${pdf.size} bytes")
        } finally {
            Files.delete(file)
        }
    }

    @Test
    @Trait("requirement", "PD2")
    fun `a font file that is missing or is no font stops the application with its name`() {
        val missing = assertFailsWith<IllegalStateException> { renderer(Path.of("no-such-font.ttf")) }
        assertTrue("no-such-font.ttf" in missing.message.orEmpty(), missing.message)

        val text = Files.createTempFile("eolent-test-", ".ttf")
        try {
            // Not a font, and an OpenType font with PostScript outlines.
            for (content in listOf(
                "not a font at all, only words".toByteArray(),
                "OTTO\u0000\u0001\u0000\u0000\u0000\u0000\u0000\u0000CFF ".toByteArray() + ByteArray(12),
            )) {
                Files.write(text, content)
                val refused = assertFailsWith<IllegalStateException> { renderer(text) }
                assertTrue(text.toString() in refused.message.orEmpty(), refused.message)
            }
        } finally {
            Files.delete(text)
        }
    }

    // The bundled Noto Sans with another character map, which names one code point of the private use area and gives it the
    // outline of the letter A. Readers of fonts do not check the checksums.
    private fun fontWithOnly(codePoint: Int): ByteArray {
        val font = PdfBoxInvoicePdfRenderer::class.java.getResourceAsStream("NotoSans-Regular.ttf")!!.use { it.readBytes() }
        val glyph =
            org.apache.fontbox.ttf
                .TTFParser()
                .parse(
                    org.apache.pdfbox.io
                        .RandomAccessReadBuffer(font),
                ).use {
                    it.unicodeCmapLookup.getGlyphId('A'.code)
                }

        // A cmap with one subtable of format 4: the segment of the code point and the closing segment.
        val values =
            intArrayOf(
                0,
                1,
                3,
                1,
                0,
                12,
                4,
                32,
                0,
                4,
                4,
                1,
                0,
                codePoint,
                0xFFFF,
                0,
                codePoint,
                0xFFFF,
                (glyph - codePoint) and 0xFFFF,
                1,
                0,
                0,
            )
        val at = (font.size + 3) and 3.inv()
        val changed = font.copyOf(at + values.size * 2)
        val buffer = ByteBuffer.wrap(changed)
        values.forEachIndexed { i, value -> buffer.putShort(at + i * 2, value.toShort()) }
        for (i in 0 until buffer.getShort(4)) {
            val record = 12 + 16 * i
            if (String(changed, record, 4, Charsets.US_ASCII) == "cmap") {
                buffer.putInt(record + 8, at)
                buffer.putInt(record + 12, values.size * 2)
            }
        }
        return changed
    }

    private companion object {
        const val PRIVATE_USE = 0xE000
    }
}
