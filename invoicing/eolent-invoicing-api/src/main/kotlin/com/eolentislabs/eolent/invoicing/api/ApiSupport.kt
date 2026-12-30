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
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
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

private val DAY = Regex("\\d{4}-\\d{2}-\\d{2}")

// The last day a date column of both databases holds, and a day before every date a list can be about.
private val LAST_DAY = LocalDate.of(9999, 12, 31)
private val EARLY_DAY = LocalDate.of(1000, 1, 1)
private val FIRST_DAY = LocalDate.of(1, 1, 1)

/** A day of the years 1 to 9999 in the form `yyyy-MM-dd` and no other, or null. */
internal fun day(text: String): LocalDate? =
    text.takeIf(DAY::matches)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year > 0 }

/** The day a question about overdue or due amounts is asked about (PRD L3): the client's `asOf`, or today in UTC. */
internal fun asOf(
    request: HttpServletRequest,
    clock: Clock,
): LocalDate {
    val values = request.getParameterValues("asOf") ?: return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
    return values.singleOrNull()?.let(::day) ?: throw invalidParameter("asOf")
}

/**
 * `filter[dueDate]` and its bounds as one range of days, both ends included; several bounds on one side narrow it. A range
 * that ends before it starts holds no day.
 */
internal fun dueRange(request: ListRequest): Pair<LocalDate?, LocalDate?> {
    var from = request.dayFilter("dueDate")
    var to = from
    for (range in request.ranges.filter { it.property == "dueDate" }) {
        val bound = day(range.value.toString()) ?: throw invalidParameter("filter[dueDate]")
        // A strict bound at the edge of the calendar leaves no day: a range that ends before it starts.
        val nothing = (range.operator == "gt" && bound == LAST_DAY) || (range.operator == "lt" && bound == FIRST_DAY)
        if (nothing) return LAST_DAY to EARLY_DAY
        when (range.operator) {
            "gt" -> from = later(from, bound.plusDays(1))
            "gte" -> from = later(from, bound)
            "lt" -> to = earlier(to, bound.minusDays(1))
            else -> to = earlier(to, bound)
        }
    }
    return from to to
}

private fun later(
    current: LocalDate?,
    bound: LocalDate,
) = if (current != null && current > bound) current else bound

private fun earlier(
    current: LocalDate?,
    bound: LocalDate,
) = if (current != null && current < bound) current else bound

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

/** The one value of a `filter[name]`, or null when it is not given. Several are refused, never left out without a word. */
internal fun ListRequest.single(name: String): Any? = equal[name]?.let { it.singleOrNull() ?: throw invalidParameter("filter[$name]") }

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
