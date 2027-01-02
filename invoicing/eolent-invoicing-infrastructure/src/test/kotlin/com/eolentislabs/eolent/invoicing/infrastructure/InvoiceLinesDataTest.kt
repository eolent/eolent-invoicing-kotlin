package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CreateInvoice
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** PRD I16 on a real database: the positions of the lines are unique there, so a save that reorders them must not collide. */
class InvoiceLinesDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
    ) : CreditNoteShop(stores, unit, ids, sequences, jdbc) {
        @Test
        @Trait("requirement", "I16")
        fun `a draft saved whole reorders adds and removes its lines or changes nothing`(): Unit =
            inTenant {
                fun line(
                    narration: String,
                    id: UUID? = null,
                    tax: UUID = standard,
                ) = """{ ${id?.let { "\"id\": \"$it\"," }.orEmpty()} "taxRateId": "$tax", "narration": "$narration", "unitPrice": 10 }"""

                fun lines(vararg lines: String): List<JsonNode> = json(lines.joinToString(",", "[", "]")).values().toList()

                val id = s.invoices.createWithLines(CreateInvoice(sellerId, customer, DAY), lines(line("a"), line("b"), line("c"))).id

                fun stored() = invoice(id).lines.sortedBy { it.position }

                fun save(vararg lines: String) =
                    s.invoices.updateWithLines(id, json("""{ "lines": ${lines.joinToString(",", "[", "]")} }"""), 500) { }

                val (a, b, c) = stored().map { it.id }
                save(line("c", c), line("new"), line("a", a))
                assertEquals(listOf("c", "new", "a"), stored().map { it.narration })
                assertEquals(listOf(c, a), listOf(stored()[0].id, stored()[2].id))
                assertFalse(stored().any { it.id == b })

                // Two lines change places: the positions of the rows must not collide while they are written.
                save(line("a", a), line("new", stored()[1].id), line("c", c))
                assertEquals(listOf("a", "new", "c"), stored().map { it.narration })

                val refused = assertFailsWith<ValidationException> { save(line("changed", a), line("x", tax = UUID.randomUUID())) }
                val item = refused.items.single()
                assertEquals("Invoicing.Line.TaxRateNotFound", item.code.value)
                assertEquals(ProblemLocation.Pointer("/lines/1/taxRateId"), item.location)
                assertEquals(listOf("a", "new", "c"), stored().map { it.narration })
            }
    }
