package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.domain.PaymentMethods
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The words of the printed invoice: every language of the platform has a complete table, and only a language that has
 * been read prints in it (the languages plan, step L6).
 */
class InvoicePrintLabelsTest {
    private val languages = listOf("en", "cs", "de", "es", "fr", "it", "pt-BR", "pl", "nl", "sk", "ja", "zh-Hans")

    @Test
    fun `every language of the platform has a table with exactly the words of English`() {
        assertEquals(languages.sorted(), InvoicePrintLabels.tables.keys.sorted())
        val english = InvoicePrintLabels.tables.getValue("en").keys
        for ((language, table) in InvoicePrintLabels.tables) {
            assertEquals(english, table.keys, "the table of $language")
            assertTrue(table.values.none { it.isBlank() }, "no empty word in $language")
        }
    }

    @Test
    fun `a language of the list is matched like a browser language`() {
        assertEquals("cs", InvoicePrintLabels.supported("cs-CZ"))
        assertEquals("de", InvoicePrintLabels.supported("DE_at"))
        assertEquals("pt-BR", InvoicePrintLabels.supported("pt"))
        assertEquals("pt-BR", InvoicePrintLabels.supported("pt-PT"))
        assertEquals("zh-Hans", InvoicePrintLabels.supported("zh"))
        assertEquals("zh-Hans", InvoicePrintLabels.supported("zh-CN"))
        assertEquals("zh-Hans", InvoicePrintLabels.supported("zh-Hans-CN"))
        assertEquals("zh-Hans", InvoicePrintLabels.supported("zh-Hans-HK"))
        assertNull(InvoicePrintLabels.supported("zh-TW"))
        assertNull(InvoicePrintLabels.supported("zh-Hant"))
        assertNull(InvoicePrintLabels.supported("ru"))
        assertNull(InvoicePrintLabels.supported(""))
        assertNull(InvoicePrintLabels.supported(null))
    }

    @Test
    fun `a released language prints in its own words and every other one in English`() {
        assertEquals("Faktura", InvoicePrintLabels.forTag("cs-CZ").second.getValue("title"))
        assertEquals("cs", InvoicePrintLabels.forTag("cs-CZ").first)
        for (held in languages - InvoicePrintLabels.RELEASED_CULTURES) {
            if (held == "en") continue
            val (code, words) = InvoicePrintLabels.forTag(held)
            assertEquals("en", code, "$held is held")
            assertEquals(InvoicePrintLabels.tables.getValue("en"), words)
        }
        assertEquals("en", InvoicePrintLabels.forTag(null).first)
        assertEquals("en", InvoicePrintLabels.forTag("ru").first)
    }

    @Test
    @Trait("requirement", "I13")
    fun `every payment method has its word`() {
        val methods =
            listOf("bankTransfer", "qrPayment", "cash", "card", "cashOnDelivery", "voucher", "cheque", "virtualAsset", "offset", "other")
        assertTrue(methods.all { PaymentMethods.isValid(it) })
        val words = InvoicePrintLabels.tables.getValue("en").keys
        assertTrue(words.containsAll(methods.map { "method.$it" }))
    }

    @Test
    fun `a released language has a table and English and Czech stay released`() {
        assertTrue(InvoicePrintLabels.tables.keys.containsAll(InvoicePrintLabels.RELEASED_CULTURES))
        assertTrue(InvoicePrintLabels.RELEASED_CULTURES.containsAll(setOf("en", "cs")))
    }
}
