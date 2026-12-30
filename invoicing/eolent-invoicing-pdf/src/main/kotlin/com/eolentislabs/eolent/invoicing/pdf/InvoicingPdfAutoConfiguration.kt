package com.eolentislabs.eolent.invoicing.pdf

import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Lazy
import java.nio.file.Path

/** What a deployment sets for the PDF of documents (`eolent.invoicing.pdf.*`). */
@ConfigurationProperties("eolent.invoicing.pdf")
public data class InvoicingPdfProperties(
    /**
     * TrueType font files (`.ttf`, with TrueType outlines) used, in this order, for characters that Noto Sans does not
     * have, for example Japanese or Chinese. A relative path is taken from the working directory of the application.
     */
    val fontFiles: List<String> = emptyList(),
)

/**
 * Makes `GET /api/v1/invoices/{invoiceId}/pdf` and `GET /api/v1/credit-notes/{creditNoteId}/pdf` answer with a PDF (PRD
 * PD1, PD2): adding this artifact is all it takes. The fonts are loaded when the application starts, even where beans are
 * made lazily, so a missing font file fails the start and not the first download. An application that declares its own
 * [InvoicePdfRenderer] keeps it.
 */
@AutoConfiguration
@EnableConfigurationProperties(InvoicingPdfProperties::class)
public class InvoicingPdfAutoConfiguration {
    @Bean
    @Lazy(false)
    @ConditionalOnMissingBean(InvoicePdfRenderer::class)
    public fun eolentInvoicePdfRenderer(properties: InvoicingPdfProperties): InvoicePdfRenderer =
        PdfBoxInvoicePdfRenderer(properties.fontFiles.filter { it.isNotBlank() }.map { Path.of(it) })
}
