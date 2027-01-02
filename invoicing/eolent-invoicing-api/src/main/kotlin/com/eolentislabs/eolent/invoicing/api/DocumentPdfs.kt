package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.IssuedFiles
import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import com.eolentislabs.eolent.invoicing.contracts.PdfCharacterNotSupportedException
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.IssuedFileOrigins
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import org.springframework.beans.factory.ObjectProvider

/** A `409` of the module. */
internal fun refusal(
    code: String,
    arguments: Map<String, Any?> = emptyMap(),
) = ModuleException(ErrorType(ErrorCode(code), 409), arguments = arguments)

/**
 * The PDF of documents as the operations use it: with the PDF package (an [InvoicePdfRenderer]) the file is stored in
 * the files module when the document is issued, and that file is what is downloaded and sent (PRD IS3).
 */
public class DocumentPdfs(
    private val renderer: ObjectProvider<InvoicePdfRenderer>,
    private val issued: ObjectProvider<IssuedFiles>,
) {
    private val logger = System.getLogger(DocumentPdfs::class.java.name)

    /** The PDF of a confirmed [document], or `409`: no renderer is installed, or no font has a character of it. */
    public fun bytes(document: Invoice): ByteArray {
        val used = renderer.getIfAvailable() ?: throw refusal("Invoicing.Pdf.NotAvailable")
        return stored(used, document, null)
    }

    /**
     * Stores the PDF of a [document] that was just confirmed, after the confirmation committed. A failure is logged and
     * leaves the confirmation as it is: the first download or send stores the file.
     */
    public fun storeIssued(document: Invoice) {
        val used = renderer.getIfAvailable() ?: return
        try {
            stored(used, document, null)
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            logger.log(System.Logger.Level.WARNING, "The PDF of document ${document.id} could not be stored", failure)
        }
    }

    /** How the completion of old documents stores a missing file (PRD IS4), or null without the PDF package. */
    public fun completion(): ((Invoice) -> Unit)? =
        renderer.getIfAvailable()?.let { used ->
            { document -> stored(used, document, IssuedFileOrigins.COMPLETED_LATER) }
        }

    private fun notPrintable(refused: PdfCharacterNotSupportedException) =
        refusal("Invoicing.Pdf.CharacterNotSupported", mapOf("character" to "U+%04X".format(refused.codePoint)))

    private fun stored(
        used: InvoicePdfRenderer,
        document: Invoice,
        origin: String?,
    ): ByteArray {
        val render = {
            try {
                used.render(InvoicePdfContent.of(document))
            } catch (refused: PdfCharacterNotSupportedException) {
                throw notPrintable(refused)
            }
        }
        val name = PdfController.fileName(checkNotNull(document.documentNumber))
        return issued.getObject().pdf(document, name, render, origin)
    }
}
