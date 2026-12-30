package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.LegacyInstalment
import com.eolentislabs.eolent.invoicing.contracts.LegacyVatRow
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** A line of a loaded document as the old system gave it, before its tax rate and product are resolved. */
internal data class StoredLine(
    val position: Int?,
    val narration: String?,
    val quantity: BigDecimal?,
    val lineTotal: BigDecimal?,
    val taxRate: String?,
    val taxRatePercent: BigDecimal?,
    val product: String?,
    val unitPrice: BigDecimal?,
    val discountPercent: BigDecimal?,
)

/** Reads the JSON arrays of a [LoadInvoice]; a number may be written as text, and keeps every digit. */
internal object LegacyJson {
    // Amounts keep every digit: never read through a floating-point number.
    private val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()

    fun lines(json: String?): List<StoredLine> =
        read(json, "lines") { row ->
            StoredLine(
                row.number("position", "lines")?.intValueExact(),
                row.text("narration", "lines"),
                row.number("quantity", "lines"),
                row.number("lineTotal", "lines"),
                row.text("taxRate", "lines"),
                row.number("taxRatePercent", "lines"),
                row.text("product", "lines"),
                row.number("unitPrice", "lines"),
                row.number("discountPercent", "lines"),
            )
        }

    fun instalments(json: String?): List<LegacyInstalment> =
        read(json, "instalments") { row ->
            val day = row.text("dueDate", "instalments") ?: missing("instalments")
            val amount = row.number("amount", "instalments") ?: missing("instalments")
            LegacyInstalment(LocalDate.parse(day), amount)
        }

    /** The VAT rows; [home] says that the accounting currency is the document's, so its amounts may be left out. */
    fun vatRows(
        json: String?,
        home: Boolean,
    ): List<LegacyVatRow> =
        read(json, "vatRows") { row ->
            val percent = row.number("ratePercent", "vatRows") ?: missing("vatRows")
            val base = row.number("base", "vatRows") ?: missing("vatRows")
            val vat = row.number("vat", "vatRows") ?: missing("vatRows")
            LegacyVatRow(
                percent,
                base,
                vat,
                row.number("baseAccounting", "vatRows") ?: if (home) base else missing("vatRows"),
                row.number("vatAccounting", "vatRows") ?: if (home) vat else missing("vatRows"),
            )
        }

    private fun <T> read(
        json: String?,
        field: String,
        item: (JsonNode) -> T,
    ): List<T> {
        if (json.isNullOrBlank()) missing(field)
        return try {
            val array = mapper.readTree(json)
            if (!array.isArray) Refusals.invalid(field)
            (0 until array.size()).map { index ->
                val row = array.get(index)
                if (!row.isObject) Refusals.invalid(field)
                item(row)
            }
        } catch (
            @Suppress("SwallowedException") failure: JacksonException,
        ) {
            Refusals.invalid(field)
        } catch (
            @Suppress("SwallowedException") failure: DateTimeParseException,
        ) {
            Refusals.invalid(field)
        } catch (
            @Suppress("SwallowedException") failure: ArithmeticException,
        ) {
            Refusals.invalid(field)
        }
    }

    private fun JsonNode.value(name: String): JsonNode? = get(name)?.takeUnless { it.isNull }

    private fun JsonNode.text(
        name: String,
        field: String,
    ): String? {
        val node = value(name) ?: return null
        if (!node.isString) Refusals.invalid(field)
        return node.asString()
    }

    private fun JsonNode.number(
        name: String,
        field: String,
    ): BigDecimal? {
        val node = value(name) ?: return null
        return when {
            node.isNumber -> node.decimalValue()
            node.isString -> node.asString().toBigDecimalOrNull() ?: Refusals.invalid(field)
            else -> Refusals.invalid(field)
        }
    }
}
