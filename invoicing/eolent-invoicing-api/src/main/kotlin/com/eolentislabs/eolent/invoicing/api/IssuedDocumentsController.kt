package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.IssuedDocumentService
import com.eolentislabs.eolent.web.security.EolentOperation
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

/** What a call of the completion did: the documents it completed and how many still wait (PRD IS4). */
public data class IssuedDocumentsCompletionResponse(
    val completed: Int,
    val remaining: Int,
)

/** Documents issued before they kept their own copy (`invoicingIssuedDocumentsComplete`, PRD IS4). */
@RestController
public class IssuedDocumentsController(
    private val documents: IssuedDocumentService,
    private val pdfs: DocumentPdfs,
) {
    @PostMapping("/api/v1/issued-documents/actions/complete")
    @EolentOperation("invoicingIssuedDocumentsComplete")
    public fun complete(): IssuedDocumentsCompletionResponse {
        val done = documents.complete(pdfs.completion())
        return IssuedDocumentsCompletionResponse(done.completed, done.remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}
