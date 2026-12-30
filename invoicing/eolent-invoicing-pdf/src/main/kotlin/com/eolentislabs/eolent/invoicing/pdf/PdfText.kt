package com.eolentislabs.eolent.invoicing.pdf

import com.eolentislabs.eolent.invoicing.contracts.PdfCharacterNotSupportedException
import java.text.BreakIterator
import java.text.Normalizer

/** A piece of a line in one font. */
internal data class TextRun(
    val font: PdfFont,
    val text: String,
    val width: Float,
)

/**
 * Cleans, measures and wraps the texts of one document. Nothing here shapes text: a script that needs it (right to left,
 * Indic and alike) is refused like a missing character, never printed wrong.
 */
internal class PdfText(
    private val fonts: PdfFonts,
) {
    private val chosen = HashMap<Pair<Int, Boolean>, PdfFont>()

    private fun fontFor(
        codePoint: Int,
        bold: Boolean,
    ): PdfFont =
        chosen.getOrPut(codePoint to bold) {
            val font = if (NEED_SHAPING.any { codePoint in it }) null else fonts.find(codePoint, bold)
            font ?: throw PdfCharacterNotSupportedException(codePoint)
        }

    /** The runs of one line (without a line break). */
    fun runs(
        text: String,
        bold: Boolean,
        size: Float,
    ): List<TextRun> {
        val runs = mutableListOf<TextRun>()
        val piece = StringBuilder()
        var current: PdfFont? = null

        fun flush() {
            val font = current
            if (font != null && piece.isNotEmpty()) {
                val part = piece.toString()
                runs.add(TextRun(font, part, font.width(part, size)))
                piece.setLength(0)
            }
        }
        text.codePoints().forEach { codePoint ->
            val next = fontFor(codePoint, bold)
            if (next !== current) {
                flush()
                current = next
            }
            piece.appendCodePoint(codePoint)
        }
        flush()
        return runs
    }

    fun width(
        text: String,
        bold: Boolean,
        size: Float,
    ): Float = runs(text, bold, size).fold(0f) { sum, run -> sum + run.width }

    /**
     * The lines of a text no wider than [width]: broken at spaces, and inside a word only when the word alone is too
     * wide.
     */
    fun wrap(
        text: String,
        bold: Boolean,
        size: Float,
        width: Float,
    ): List<String> {
        val lines = mutableListOf<String>()
        for (paragraph in text.split('\n')) {
            var line = ""
            for (word in paragraph.split(' ')) {
                val joined = if (line.isEmpty()) word else "$line $word"
                if (width(joined, bold, size) <= width) {
                    line = joined
                    continue
                }
                if (line.isNotEmpty()) lines.add(line)
                line = broken(word, bold, size, width, lines)
            }
            lines.add(line)
        }
        return lines
    }

    // A word over several lines, cut between the characters a reader sees; what is left for the last line is returned.
    private fun broken(
        word: String,
        bold: Boolean,
        size: Float,
        width: Float,
        lines: MutableList<String>,
    ): String {
        val line = StringBuilder()
        var used = 0f
        val characters = BreakIterator.getCharacterInstance()
        characters.setText(word)
        var start = characters.first()
        var end = characters.next()
        while (end != BreakIterator.DONE) {
            val character = word.substring(start, end)
            val wide = width(character, bold, size)
            if (line.isNotEmpty() && used + wide > width) {
                lines.add(line.toString())
                line.setLength(0)
                used = 0f
            }
            line.append(character)
            used += wide
            start = end
            end = characters.next()
        }
        return line.toString()
    }

    companion object {
        // Hebrew to Sinhala, Thai, Lao, Tibetan, Myanmar, Khmer, Mongolian, the presentation forms of Hebrew and Arabic,
        // and the right-to-left planes: without a shaping engine their letters come out in the wrong order or form.
        private val NEED_SHAPING =
            listOf(
                0x0590..0x109F,
                0x1780..0x18AF,
                0x1900..0x1AAF,
                0x1B00..0x1C4F,
                0xA800..0xABFF,
                0xFB1D..0xFDFF,
                0xFE70..0xFEFE,
                0x10800..0x11FFF,
                0x1E800..0x1EFFF,
            )

        private val VARIATION_SELECTORS = 0xFE00..0xFE0F
        private const val LINE_SEPARATOR = 0x2028
        private const val PARAGRAPH_SEPARATOR = 0x2029

        /** The text as it is printed: composed, with `\n` as the only line break, without what is invisible. */
        fun clean(text: String): String {
            val clean = StringBuilder()
            Normalizer.normalize(text.replace("\r\n", "\n"), Normalizer.Form.NFC).codePoints().forEach { c ->
                when {
                    c == '\n'.code || c == '\r'.code || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR -> clean.append('\n')
                    c == '\t'.code -> clean.append(' ')
                    !invisible(c) -> clean.appendCodePoint(c)
                }
            }
            return clean.toString()
        }

        private fun invisible(codePoint: Int): Boolean {
            val type = Character.getType(codePoint)
            return type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() || codePoint in VARIATION_SELECTORS
        }
    }
}
