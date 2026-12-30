package com.eolentislabs.eolent.invoicing.pdf

import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import com.eolentislabs.eolent.invoicing.contracts.PrintedDocument
import org.apache.fontbox.ttf.TrueTypeFont
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType0Font
import java.io.ByteArrayOutputStream
import java.nio.file.Path

/**
 * The PDF with Apache PDFBox: the layout first, then the drawing. Only the fonts of [PdfFonts] are used, embedded as
 * subsets of the characters the document has; no font of the machine or of PDFBox stands in for a missing one, because a
 * character without a font is refused before anything is drawn.
 */
internal class PdfBoxInvoicePdfRenderer(
    fontFiles: List<Path>,
) : InvoicePdfRenderer {
    private val fonts = PdfFonts(fontFiles)

    override fun render(document: PrintedDocument): ByteArray {
        val pages = PdfLayout.of(document, PdfText(fonts))
        return PDDocument().use { pdf ->
            EmbeddedFonts(pdf).use { embedded ->
                for (page in pages) draw(pdf, page, embedded)
                pdf.documentInformation.title = PdfText.clean(document.title)
                pdf.documentCatalog.language = document.language
                val output = ByteArrayOutputStream()
                pdf.save(output)
                output.toByteArray()
            }
        }
    }

    private fun draw(
        pdf: PDDocument,
        page: PdfPage,
        embedded: EmbeddedFonts,
    ) {
        val sheet = PDPage(PDRectangle(PAGE_WIDTH, PAGE_HEIGHT))
        pdf.addPage(sheet)
        PDPageContentStream(pdf, sheet).use { content ->
            rules(content, page)
            for (text in page.texts) {
                content.beginText()
                content.setFont(embedded.of(text.run.font), text.size)
                content.newLineAtOffset(text.x, PAGE_HEIGHT - text.y)
                content.showText(text.run.text)
                content.endText()
            }
        }
    }

    // The fonts of one document. PDFBox reads a font file again when it saves, so the files stay open until then.
    private class EmbeddedFonts(
        private val pdf: PDDocument,
    ) : AutoCloseable {
        private val files = mutableListOf<TrueTypeFont>()
        private val fonts = HashMap<PdfFont, PDType0Font>()

        fun of(font: PdfFont): PDType0Font =
            fonts.getOrPut(font) {
                val file = font.parse()
                files.add(file)
                PDType0Font.load(pdf, file, true)
            }

        override fun close() {
            files.forEach { it.close() }
        }
    }

    private fun rules(
        content: PDPageContentStream,
        page: PdfPage,
    ) {
        content.setStrokingColor(RULE_GREY)
        content.setLineWidth(RULE_WIDTH)
        for (rule in page.rules) {
            content.moveTo(rule.left, PAGE_HEIGHT - rule.y)
            content.lineTo(rule.right, PAGE_HEIGHT - rule.y)
            content.stroke()
        }
    }

    private companion object {
        const val RULE_GREY = 0.69f
        const val RULE_WIDTH = 0.6f
    }
}
