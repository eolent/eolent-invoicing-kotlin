package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.files.contracts.FileOwner
import com.eolentislabs.eolent.files.contracts.FilePage
import com.eolentislabs.eolent.files.contracts.FileUpload
import com.eolentislabs.eolent.files.contracts.RecordFileService
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.IssuedFile
import com.eolentislabs.eolent.invoicing.domain.IssuedFileOrigins
import com.eolentislabs.eolent.invoicing.domain.SnapshotSources
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Clock
import java.time.temporal.ChronoUnit

/**
 * The stored PDF of documents (PRD IS3, IS5): made or taken over once, kept in the files module under an owner of its
 * own that no operation reaches, and never replaced.
 */
public class IssuedFiles(
    private val store: IssuedFileStore,
    private val files: RecordFileService,
    private val unit: UnitOfWork,
    private val clock: Clock,
) {
    private val json = JsonMapper.builder().build()

    /**
     * The PDF of a confirmed [document]: the stored file, or, the first time, the old system's file of a loaded document
     * or what [render] makes, stored under [fileName]. [origin] says why a rendered file is stored; without it, it is that
     * of the document's copy.
     */
    public fun pdf(
        document: Invoice,
        fileName: String,
        render: () -> ByteArray,
        origin: String? = null,
    ): ByteArray {
        store.find(document.id)?.let { return read(it) }
        val old = oldFile(document, fileName)
        val content = old ?: render()
        val from = if (old != null) IssuedFileOrigins.OLD_SYSTEM else origin ?: originOf(document)
        return try {
            add(document, fileName, content, from)
            content
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            // Another request stored the file first: its row won and its file is the one.
            read(store.find(document.id) ?: throw failure)
        }
    }

    private fun add(
        document: Invoice,
        fileName: String,
        content: ByteArray,
        origin: String,
    ) {
        InvoicingTransactions.run(unit) { outbox ->
            val file =
                files.add(
                    FileOwner(OWNER, document.id),
                    FileUpload(shortened(fileName), content.inputStream()),
                    outbox,
                )
            store.add(
                IssuedFile(
                    document.id,
                    file.id,
                    MessageDigest.getInstance("SHA-256").digest(content),
                    origin,
                    clock.instant().truncatedTo(ChronoUnit.MICROS),
                ),
            )
        }
    }

    private fun read(row: IssuedFile): ByteArray {
        val opened =
            checkNotNull(files.open(FileOwner(OWNER, row.documentId), row.fileId)) {
                "The stored PDF of document ${row.documentId} is not in the files module."
            }
        return opened.use { it.content.readBytes() }
    }

    // The old system's own PDF of a loaded document, loaded as a file of its record (hub spec/load.md section 11.2):
    // the only PDF of the record, or the one named as the download is.
    private fun oldFile(
        document: Invoice,
        fileName: String,
    ): ByteArray? {
        if (document.snapshotSource != SnapshotSources.MIGRATION) return null
        val record = FileOwner(RECORD_OWNER, document.id)
        val pdfs = files.list(record, FilePage(limit = MAX_RECORD_FILES)).filter { it.contentType == PDF }
        val chosen = pdfs.singleOrNull() ?: pdfs.singleOrNull { it.name.equals(fileName, ignoreCase = true) } ?: return null
        return files.open(record, chosen.id)?.use { it.content.readBytes() }
    }

    private fun originOf(document: Invoice): String {
        val completed =
            document.snapshot?.let { json.readTree(it).get("completedLater")?.asBoolean() } == true
        return if (completed) IssuedFileOrigins.COMPLETED_LATER else IssuedFileOrigins.ISSUED
    }

    // A file name holds 255 characters.
    private fun shortened(name: String): String = if (name.length <= MAX_NAME) name else name.take(MAX_NAME - EXTENSION.length) + EXTENSION

    public companion object {
        /** The owner type of the stored PDF; the owner id is the document's. No operation serves or removes it. */
        public const val OWNER: String = "Invoicing.IssuedFile"

        private const val RECORD_OWNER = "Invoicing.Invoice"
        private const val PDF = "application/pdf"
        private const val EXTENSION = ".pdf"
        private const val MAX_NAME = 255
        private const val MAX_RECORD_FILES = 200
    }
}
