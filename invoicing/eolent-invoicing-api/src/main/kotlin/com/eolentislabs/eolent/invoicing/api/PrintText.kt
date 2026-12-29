package com.eolentislabs.eolent.invoicing.api

import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

// How the printed pages write what comes from data.

internal fun printedText(
    node: JsonNode,
    name: String,
): String? = node.get(name)?.takeIf { it.isString }?.stringValue()

private fun format(pattern: String) =
    DecimalFormat(pattern, DecimalFormatSymbols(Locale.ROOT)).also { it.roundingMode = RoundingMode.HALF_UP }

internal fun number(
    value: BigDecimal,
    pattern: String,
): String = format(pattern).format(value)

/** Two decimals, a space between the thousands (the .NET module writes the same). */
internal fun money(value: BigDecimal): String = format("#,##0.00").format(value).replace(',', ' ')

/** HTML-encoding of everything that comes from data: `& < > " '`. */
internal fun encode(text: String?): String =
    buildString {
        for (c in text.orEmpty()) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }
