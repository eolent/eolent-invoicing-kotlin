package com.eolentislabs.eolent.invoicing.api

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper

/** Reads a PDF back: its text. */
internal object PdfReading {
    fun text(pdf: ByteArray): String = Loader.loadPDF(pdf).use { PDFTextStripper().getText(it) }
}
