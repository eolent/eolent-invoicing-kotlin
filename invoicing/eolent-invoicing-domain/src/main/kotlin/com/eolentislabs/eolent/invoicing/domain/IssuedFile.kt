package com.eolentislabs.eolent.invoicing.domain

import java.time.Instant
import java.util.UUID

/** Where the stored PDF of a document came from (PRD IS3, IS5; ERD IssuedFile). */
public object IssuedFileOrigins {
    public const val ISSUED: String = "issued"
    public const val COMPLETED_LATER: String = "completedLater"
    public const val OLD_SYSTEM: String = "oldSystem"
}

/** The stored PDF of a confirmed invoice or credit note: written once and never changed (PRD IS3). */
public class IssuedFile(
    public val documentId: UUID,
    /** The file in the files module. */
    public val fileId: UUID,
    public val sha256: ByteArray,
    public val origin: String,
    public val createdAt: Instant,
)
