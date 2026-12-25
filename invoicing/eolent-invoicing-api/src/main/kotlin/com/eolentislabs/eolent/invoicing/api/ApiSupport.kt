package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.ListPosition
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

internal fun invalidParameter(name: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(name))

// An id that is not a UUID names nothing, like an id of another tenant: the same 404.
internal fun id(text: String): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()

/** Newest first is the only order. */
internal fun requireNewestFirst(request: ListRequest) {
    val sort = request.sort.singleOrNull()
    if (sort == null || sort.property != "createdAt" || !sort.descending) throw invalidParameter("sort")
}

/** The cursor's position: the creation time and the id of the last item of the previous page. */
internal fun position(request: ListRequest): ListPosition? {
    val values = request.after.takeIf { it.isNotEmpty() } ?: return null
    val parsed =
        values.takeIf { it.size == 2 }?.let { (createdAt, id) ->
            runCatching { ListPosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull()
        }
    return parsed ?: throw invalidParameter("cursor")
}

internal fun cursorPosition(
    createdAt: Instant,
    id: UUID,
): List<String> = listOf(createdAt.toString(), id.toString())

/** One value of a `filter[name]`, or null when it is not given. */
internal fun ListRequest.single(name: String): Any? = equal[name]?.singleOrNull()

internal fun ListRequest.uuidFilter(name: String): UUID? =
    single(
        name,
    )?.let { it as? UUID ?: runCatching { UUID.fromString(it.toString()) }.getOrNull() ?: throw invalidParameter("filter[$name]") }

internal fun ListRequest.dayFilter(name: String): LocalDate? =
    single(name)?.let { runCatching { LocalDate.parse(it.toString()) }.getOrNull() ?: throw invalidParameter("filter[$name]") }

internal fun HttpServletResponse.version(version: String) {
    Versions.setETag(this, version)
}

internal fun HttpServletRequest.requireIfMatch(version: String) {
    Versions.requireIfMatch(this, version)
}
