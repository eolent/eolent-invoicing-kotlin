package com.eolentislabs.eolent.invoicing.api

import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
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
    val name: String,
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
 * have today. A document issued before has no `version` until it is completed (IS4); `lines` and `labels` are null in a
 * list.
 */
public data class SnapshotResponse(
    val seller: SnapshotPartyResponse,
    val customer: SnapshotPartyResponse,
    val bank: SnapshotBankResponse?,
    val version: Int? = null,
    val language: String? = null,
    val layout: String? = null,
    val currencyDecimals: Int? = null,
    val accountingCurrency: String? = null,
    val correctedDocumentNumber: String? = null,
    val lines: List<SnapshotLineResponse>? = null,
    val completedLater: Boolean = false,
    /** The words of the page in [language], by key; null in a list. */
    val labels: Map<String, String>? = null,
)

private val json = JsonMapper.builder().build()

/** The stored JSON of a snapshot as the API shows it; null for a draft, which has none. */
internal fun snapshotResponse(
    snapshot: String?,
    withLines: Boolean,
): SnapshotResponse? {
    if (snapshot == null) return null
    val stored = json.readTree(snapshot) as ObjectNode
    // Stored only when true.
    stored.put("completedLater", stored.path("completedLater").asBoolean(false))
    val read = json.treeToValue(stored, SnapshotResponse::class.java)
    return if (withLines) read else read.copy(lines = null, labels = null)
}
