package com.eolentislabs.eolent.invoicing.api

import tools.jackson.databind.json.JsonMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Czech has every key English has, with the same placeholders. */
class MessagesTest {
    private fun read(culture: String): Map<String, String> {
        val path = "META-INF/eolent/modules/invoicing/i18n/$culture.json"
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(path)) { "$path is missing" }
        return stream.use { JsonMapper.builder().build().readTree(it) }.properties().associate { it.key to it.value.asString() }
    }

    private fun placeholders(text: String) =
        Regex("\\{[A-Za-z]+}")
            .findAll(text)
            .map { it.value }
            .sorted()
            .toList()

    @Test
    fun `czech has every key of english with the same placeholders and no other`() {
        val en = read("en")
        val cs = read("cs")
        assertEquals(en.keys.sorted(), cs.keys.sorted())
        en.forEach { (key, text) ->
            assertTrue(cs.getValue(key).isNotBlank(), key)
            assertEquals(placeholders(text), placeholders(cs.getValue(key)), key)
        }
    }
}
