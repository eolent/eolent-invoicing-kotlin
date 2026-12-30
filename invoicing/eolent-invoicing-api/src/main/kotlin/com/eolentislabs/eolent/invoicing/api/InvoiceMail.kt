package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.SendContent
import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.kernel.mail.MailLimits
import org.springframework.beans.factory.ObjectProvider
import tools.jackson.databind.json.JsonMapper

/**
 * The words and the file of the e-mail of a confirmed document (PRD PD3): the print language of the document, its number
 * and the seller's name from the snapshot, the PDF of the download, and the seller's e-mail as the address for answers.
 */
internal object InvoiceMail {
    private val json = JsonMapper.builder().build()

    fun compose(
        document: Invoice,
        renderer: ObjectProvider<InvoicePdfRenderer>,
    ): SendContent {
        val pdf = PdfController.render(renderer, document)
        val number = checkNotNull(document.documentNumber) { "Only a confirmed document is sent." }
        val seller = json.readTree(checkNotNull(document.snapshot)).get("seller")
        val name =
            printedText(seller, "name")
                .orEmpty()
                .map { if (it.isISOControl()) ' ' else it }
                .joinToString("")
        val words = InvoicePrintLabels.forTag(document.printLanguage).second
        val kind = if (document.isCreditNote) "mail.creditNote" else "mail"

        // The number first: a seller's name is data and may hold the text of a placeholder.
        fun filled(key: String) = words.getValue("$kind.$key").replace("{number}", number).replace("{seller}", name)
        return SendContent(
            subject = shortened(filled("subject")),
            text = filled("text"),
            replyTo = printedText(seller, "email")?.takeIf(MailLimits::isAddress),
            fileName = PdfController.fileName(number),
            pdf = pdf,
        )
    }

    // A subject holds 255 characters; a character written as two is not cut in half.
    private fun shortened(subject: String): String {
        if (subject.length <= MailLimits.MAX_SUBJECT_LENGTH) return subject
        val end = MailLimits.MAX_SUBJECT_LENGTH
        return subject.take(if (subject[end - 1].isHighSurrogate()) end - 1 else end)
    }
}
