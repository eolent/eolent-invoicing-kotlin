package com.eolentislabs.eolent.invoicing.pdf

import org.apache.fontbox.ttf.TTFParser
import org.apache.fontbox.ttf.TrueTypeFont
import org.apache.pdfbox.io.RandomAccessReadBuffer
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.font.PDType0Font
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/**
 * One font: the bytes of its file and what is read from them once, to choose and measure characters. Every document
 * parses the bytes again for itself ([parse]): a parsed font of PDFBox is not for several requests at once.
 *
 * The bytes are the file with its `GSUB` table hidden. PDFBox would otherwise replace characters by ligatures and other
 * variants, whose text cannot be read back from the PDF; this module shapes nothing.
 */
internal class PdfFont private constructor(
    private val bytes: ByteArray,
    private val glyph: (Int) -> Int,
    private val advances: IntArray,
    private val unitsPerEm: Int,
    val isBold: Boolean,
) {
    fun has(codePoint: Int): Boolean = glyph(codePoint) > 0

    fun width(
        text: String,
        size: Float,
    ): Float {
        var units = 0
        text.codePoints().forEach { units += advances[glyph(it)] }
        return units * size / unitsPerEm
    }

    fun parse(): TrueTypeFont = parse(bytes)

    companion object {
        private const val TABLE_RECORD = 16
        private const val TABLES_AT = 12

        fun load(
            file: ByteArray,
            name: String,
        ): PdfFont {
            val tables = tableOffsets(file)
            check("glyf" in tables) {
                "$name is not a font file this package can use: it needs a TrueType font with TrueType outlines " +
                    "(a .ttf file), not a collection and not an OpenType font with PostScript outlines."
            }
            val bytes = file.copyOf()
            tables["GSUB"]?.let { "XSUB".toByteArray(Charsets.US_ASCII).copyInto(bytes, it) }
            try {
                trial(bytes)
                return parse(bytes).use { read(bytes, it) }
            } catch (unreadable: IOException) {
                throw IllegalStateException("$name is not a font file that can be read and embedded: ${unreadable.message}", unreadable)
            }
        }

        private fun read(
            bytes: ByteArray,
            font: TrueTypeFont,
        ): PdfFont {
            val cmap = checkNotNull(font.unicodeCmapLookup)
            val advances = IntArray(font.numberOfGlyphs) { font.getAdvanceWidth(it) }
            val bold = (font.oS2Windows?.weightClass ?: 0) >= BOLD_WEIGHT
            return PdfFont(bytes, { cmap.getGlyphId(it) }, advances, font.unitsPerEm, bold)
        }

        private const val BOLD_WEIGHT = 600

        private fun parse(bytes: ByteArray): TrueTypeFont = TTFParser().parse(RandomAccessReadBuffer(bytes))

        // A font that does not permit embedding or subsetting fails the start, not the first document that needs it.
        private fun trial(bytes: ByteArray) {
            PDDocument().use { document ->
                parse(bytes).use { font ->
                    PDType0Font.load(document, font, true).addToSubset('A'.code)
                    document.save(OutputStream.nullOutputStream())
                }
            }
        }

        // The tag of every table of the file and where its record names it; none for a file that is no single font.
        private fun tableOffsets(file: ByteArray): Map<String, Int> {
            if (file.size < TABLES_AT) return emptyMap()
            val count = ((file[4].toInt() and BYTE) shl Byte.SIZE_BITS) or (file[5].toInt() and BYTE)
            return (0 until count)
                .map { TABLES_AT + it * TABLE_RECORD }
                .filter { it + TABLE_RECORD <= file.size }
                .associateBy { String(file, it, 4, Charsets.US_ASCII) }
        }

        private const val BYTE = 0xFF
    }
}

/** The bundled fonts and those of the deployment, and which of them prints a character. */
internal class PdfFonts(
    files: List<Path>,
) {
    private val regular: List<PdfFont>
    private val bold: List<PdfFont>

    init {
        val extra =
            files.map { file ->
                check(file.isRegularFile()) { "The font file $file of eolent.invoicing.pdf.font-files does not exist." }
                PdfFont.load(Files.readAllBytes(file), file.toString())
            }
        // For bold text a bold file of the deployment comes before its regular ones.
        regular = listOf(bundled("NotoSans-Regular.ttf")) + extra.sortedBy { it.isBold }
        bold = listOf(bundled("NotoSans-Bold.ttf")) + extra.sortedByDescending { it.isBold }
    }

    /** The first font that has the character, or null. */
    fun find(
        codePoint: Int,
        isBold: Boolean,
    ): PdfFont? = (if (isBold) bold else regular).firstOrNull { it.has(codePoint) }

    private fun bundled(name: String): PdfFont {
        val bytes = checkNotNull(PdfFonts::class.java.getResourceAsStream(name)) { "The bundled font $name is missing." }
        return bytes.use { PdfFont.load(it.readBytes(), name) }
    }
}
