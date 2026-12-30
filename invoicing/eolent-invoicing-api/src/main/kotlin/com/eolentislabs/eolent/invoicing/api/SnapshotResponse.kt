package com.eolentislabs.eolent.invoicing.api

import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** The address of a party as the document keeps it. */
public data class SnapshotAddressResponse(
    val id: UUID,
    val type: String,
    val line1: String,
    val line2: String?,
    val city: String,
    val postalCode: String?,
    val region: String?,
    val country: String,
    @get:JsonProperty("isPrimary")
    @param:JsonProperty("isPrimary")
    val isPrimary: Boolean,
)

/** The seller or the customer as the document keeps it. */
public data class SnapshotPartyResponse(
    val companyId: UUID,
    val name: String,
    val registrationNumber: String?,
    val taxNumber: String?,
    val country: String?,
    val email: String?,
    val address: SnapshotAddressResponse?,
)

/** The bank account the document asks to be paid to. */
public data class SnapshotBankResponse(
    val name: String?,
    val iban: String?,
    val swift: String?,
    val accountNumber: String?,
)

/** What one line referred to when the document was issued. */
public data class SnapshotLineResponse(
    val lineId: UUID,
    val productCode: String?,
    val productName: String?,
    val unit: String?,
    val taxRateName: String?,
)

/**
 * The copy a confirmed document keeps of what it shows (PRD IS1, IS2); a screen shows these names, not those the records
 * have today. A document issued before has no `version` until it is completed (IS4); `lines` is null in a list.
 */
public data class SnapshotResponse(
    val version: Int?,
    val language: String?,
    val layout: String?,
    val currencyDecimals: Int?,
    val accountingCurrency: String?,
    val correctedDocumentNumber: String?,
    val lines: List<SnapshotLineResponse>?,
    val completedLater: Boolean?,
    val seller: SnapshotPartyResponse,
    val customer: SnapshotPartyResponse,
    val bank: SnapshotBankResponse?,
)

private val json = JsonMapper.builder().build()

/** The stored JSON of a snapshot as the API shows it; null for a draft, which has none. */
internal fun snapshotResponse(
    snapshot: String?,
    withLines: Boolean,
): SnapshotResponse? {
    if (snapshot == null) return null
    val read = json.readValue(snapshot, SnapshotResponse::class.java)
    return read.copy(completedLater = read.completedLater == true, lines = read.lines.takeIf { withLines })
}
