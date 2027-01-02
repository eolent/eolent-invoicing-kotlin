package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * A JSON Merge Patch (RFC 7396) of a body: a property that is absent is left alone, `null` clears it, a value of the wrong
 * type is a validation error naming the property. Properties named in `booleans` are read as `true` or `false`, those in
 * `numbers` as JSON numbers, all others as text.
 */
public class Patch private constructor(
    private val values: Map<String, JsonNode>,
    internal val problems: List<ValidationItem>,
) {
    /** The same patch naming every property of [names]: one that was absent clears it. For a value that is sent whole (PRD I16). */
    internal fun whole(names: Collection<String>): Patch =
        Patch(values + names.filter { it !in values }.associateWith { JsonNodeFactory.instance.nullNode() }, problems)

    /** The same patch with the property left alone. */
    internal fun without(name: String): Patch = Patch(values - name, problems)

    /** The same patch with the property set. */
    internal fun with(
        name: String,
        value: BigDecimal,
    ): Patch = Patch(values + (name to JsonNodeFactory.instance.numberNode(value)), problems)

    public fun has(name: String): Boolean = name in values

    private fun text(name: String): String? = values[name]?.takeIf { !it.isNull }?.asString()

    public fun get(name: String): String? = text(name)

    /** The text of [name] when the patch names it, otherwise [current]. */
    public fun apply(
        name: String,
        current: String?,
    ): String? = if (name in values) text(name) else current

    public fun flag(
        name: String,
        current: Boolean,
    ): Boolean = if (name in values) values.getValue(name).asBoolean() else current

    public fun number(name: String): BigDecimal? = values[name]?.takeIf { !it.isNull }?.decimalValue()

    public fun wholeNumber(name: String): Int? {
        val value = number(name) ?: return null
        return runCatching {
            value.intValueExact()
        }.getOrElse { throw ValidationException(listOf(Refusals.item(PlatformErrors.Items.INVALID, name))) }
    }

    public fun date(name: String): LocalDate? =
        text(name)?.let {
            try {
                LocalDate.parse(it)
            } catch (_: DateTimeParseException) {
                Refusals.invalid(name)
            }
        }

    public fun id(name: String): UUID? =
        text(name)?.let {
            try {
                UUID.fromString(it)
            } catch (_: IllegalArgumentException) {
                Refusals.invalid(name)
            }
        }

    /** Throws when a value had the wrong type. */
    public fun throwIfInvalid() {
        if (problems.isNotEmpty()) throw ValidationException(problems)
    }

    public companion object {
        /** Reads [names] from a parsed JSON object; a body that is not an object is `Eolent.Validation.Malformed`. */
        public fun read(
            body: JsonNode?,
            names: Collection<String>,
            booleans: Collection<String> = emptyList(),
            numbers: Collection<String> = emptyList(),
        ): Patch {
            if (body == null || !body.isObject) throw ValidationException.of(PlatformErrors.Items.MALFORMED)
            val values = linkedMapOf<String, JsonNode>()
            val problems = mutableListOf<ValidationItem>()
            for (name in names) {
                val value = body.get(name) ?: continue
                val ok =
                    when {
                        value.isNull -> name !in booleans
                        name in booleans -> value.isBoolean
                        name in numbers -> value.isNumber
                        else -> value.isString
                    }
                if (ok) values[name] = value else problems += Refusals.item(PlatformErrors.Items.INVALID, name)
            }
            return Patch(values, problems)
        }
    }
}
