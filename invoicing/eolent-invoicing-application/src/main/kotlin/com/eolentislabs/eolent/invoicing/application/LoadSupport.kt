package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.loading.LoadScope

/** Marks a loaded record with a rule it breaks: the code and the field. */
public typealias LoadMarker = (code: String, field: String) -> Unit

private const val MAX_LEGACY_ID = 100

internal fun requireLoad() {
    check(LoadScope.isActive) { "A loading operation runs only inside a load (hub spec/load.md section 2)." }
}

internal fun requireLoad(legacyId: String) {
    requireLoad()
    require(legacyId.isNotBlank()) { "A loaded record has a legacy identifier." }
    if (legacyId.length > MAX_LEGACY_ID) {
        throw ValidationException(listOf(Refusals.item(PlatformErrors.Items.TOO_LONG, "legacyId")))
    }
}

internal fun missing(field: String): Nothing = throw ValidationException(listOf(Refusals.item(PlatformErrors.Items.REQUIRED, field)))

internal fun tooLong(field: String): Nothing = throw ValidationException(listOf(Refusals.item(PlatformErrors.Items.TOO_LONG, field)))

// A text as it is stored: trimmed, null when blank; too long for its column refuses the row.
internal fun storedText(
    value: String?,
    max: Int,
    field: String,
): String? {
    val text = value?.trim()
    return if (text.isNullOrEmpty()) null else text.takeIf { it.length <= max } ?: tooLong(field)
}
