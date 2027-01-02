package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The import of products and prices (hub spec/import.md, PRD IM1) over HTTP, on a real database. */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class ImportApiTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
        dataSource: DataSource,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val clerk = PrincipalCaller(client, Principals.token(tokens, "0192f000-0000-7000-8000-000000000011"))
        private val blind = PrincipalCaller(client, Principals.token(tokens, "0192f000-0000-7000-8000-000000000012"))
        private val nobody = PrincipalCaller(client, Principals.token(tokens, Principals.NOBODY))
        private val jdbc = JdbcTemplate(dataSource)
        private val mapper = JsonMapper.builder().build()

        // Unique values of this test, so that the other tests on the same database are not seen.
        private val run =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(12)

        companion object {
            private const val PRODUCTS = "/api/v1/products/actions/import"
            private const val PRICES = "/api/v1/prices/actions/import"

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun ok(answer: Answer): Answer = answer.also { assertTrue(it.status in 200..299, "${it.status} ${it.body}") }

        private fun import(
            caller: PrincipalCaller,
            path: String,
            dryRun: Boolean,
            vararg rows: Map<String, Any?>,
        ): Answer = ok(caller.post(path, mapOf("dryRun" to dryRun, "rows" to rows.toList())))

        private fun Answer.number(name: String): Int = (body[name] as Number).toInt()

        private fun Answer.errors(): List<Triple<Int, String?, String>> =
            (body["errors"] as List<*>).map { it as Map<*, *> }.map {
                Triple((it["row"] as Number).toInt(), it["field"] as String?, it["code"] as String)
            }

        private fun products(): Int =
            jdbc.queryForObject("select count(*) from invoicing_product where name like ?", Int::class.java, "%$run%")!!

        private fun imports(entity: String): List<Int> =
            jdbc
                .queryForList("select json from eolent_outbox where type = 'audit.entry.recorded'", String::class.java)
                .map { mapper.readTree(it!!).get("data") }
                .filter { it.get("action")?.asString() == "import" && it.get("resource").get("type").asString() == "Invoicing.$entity" }
                .map { it.count() }

        private fun JsonNode.count(): Int = get("count")?.asInt() ?: -1

        private fun unit(name: String): String = ok(admin.post("/api/v1/units", mapOf("name" to "$name $run"))).id()

        private fun product(
            sku: String,
            unit: String,
        ): String = ok(admin.post("/api/v1/products", mapOf("name" to "$sku $run", "sku" to "$sku-$run", "unitId" to unit))).id()

        private fun group(): String = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "Group ${UUID.randomUUID()}"))).id()

        private fun priceList(
            name: String,
            group: String,
        ): String = ok(admin.post("/api/v1/price-lists", mapOf("name" to "$name $run", "customerGroupId" to group))).id()

        private fun amounts(list: String): List<BigDecimal> =
            ok(admin.get("/api/v1/price-lists/$list/prices"))
                .items
                .map { BigDecimal(it["unitPrice"].toString()).stripTrailingZeros() }
                .sorted()

        private fun grant(
            email: String,
            vararg permissions: String,
        ) {
            val role = ok(admin.post("/api/v1/roles", mapOf("name" to "Import ${UUID.randomUUID()}")))
            ok(admin.post("/api/v1/roles/${role.id()}/grants", mapOf("permissions" to permissions.toList())))
            val user = ok(admin.get("/api/v1/users?limit=200")).items.single { it["email"] == email }["id"]
            ok(admin.call("PUT", "/api/v1/users/$user/roles/${role.id()}"))
        }

        @Test
        @Trait("requirement", "IM1")
        @Trait("requirement", "P1")
        fun `a check of products writes nothing, and an existing SKU is skipped`() {
            unit("Hour")
            val named = "hour $run".uppercase()
            val rows =
                arrayOf<Map<String, Any?>>(
                    mapOf("name" to "Consulting $run", "sku" to " CONS-$run ", "unit" to named),
                    mapOf("name" to "Travel $run", "unit" to named),
                )
            val before = imports("Product")

            val check = import(admin, PRODUCTS, true, *rows)
            assertEquals(Triple(2, 0, 0), Triple(check.number("wouldCreate"), check.number("skipped"), check.errors().size))
            assertEquals(0, products())
            assertEquals(before, imports("Product"))

            assertEquals(2, import(admin, PRODUCTS, false, *rows).number("created"))
            val again = import(admin, PRODUCTS, false, *rows)
            assertEquals(1 to 1, again.number("created") to again.number("skipped"))
            assertEquals(3, products())
            assertEquals(before.size + 2, imports("Product").size)
        }

        @Test
        @Trait("requirement", "IM1")
        @Trait("requirement", "P1")
        @Trait("requirement", "U1")
        fun `a wrong row of products is reported with its column, and nothing is created`() {
            unit("Piece")
            val piece = "Piece $run"
            for (dryRun in listOf(true, false)) {
                val answer =
                    import(
                        admin,
                        PRODUCTS,
                        dryRun,
                        mapOf("name" to "Right $run", "sku" to "A-$run", "unit" to piece),
                        mapOf("name" to "", "sku" to "B-$run", "unit" to piece),
                        mapOf("name" to "No unit $run", "sku" to "C-$run"),
                        mapOf("name" to "Unknown unit $run", "sku" to "D-$run", "unit" to "Litre $run"),
                        mapOf("name" to "Twice $run", "sku" to "E-$run", "unit" to piece),
                        mapOf("name" to "Twice again $run", "sku" to "E-$run", "unit" to piece),
                        mapOf("name" to "Extra $run", "unit" to piece, "price" to 5),
                        mapOf("name" to 7, "unit" to piece),
                    )
                assertEquals(
                    listOf(
                        Triple(2, "name", "Eolent.Validation.Invalid"),
                        Triple(3, "unitId", "Invoicing.Product.UnitNotActive"),
                        Triple(4, "unit", "Eolent.Validation.UnknownValue"),
                        Triple(5, "sku", "Eolent.Validation.Duplicate"),
                        Triple(6, "sku", "Eolent.Validation.Duplicate"),
                        Triple(7, "price", "Eolent.Validation.UnknownValue"),
                        Triple(8, "name", "Eolent.Validation.Invalid"),
                    ),
                    answer.errors(),
                )
                assertEquals(0, products())
            }
        }

        @Test
        @Trait("requirement", "IM1")
        @Trait("requirement", "P3")
        fun `prices name their list and product, and an existing price is skipped and not changed`() {
            product("CONS", unit("Hour"))
            val list = priceList("Wholesale", group())
            val rows =
                arrayOf<Map<String, Any?>>(
                    mapOf(
                        "priceList" to "wholesale $run",
                        "product" to "cons-$run",
                        "currency" to "CZK",
                        "unitPrice" to BigDecimal("123456789012.34"),
                    ),
                    mapOf("priceList" to "Wholesale $run", "product" to "CONS-$run", "unitPrice" to 60.5),
                )

            val check = import(admin, PRICES, true, *rows)
            assertEquals(2 to 0, check.number("wouldCreate") to check.number("skipped"))
            assertEquals(emptyList(), amounts(list))

            assertEquals(2, import(admin, PRICES, false, *rows).number("created"))
            val again =
                import(
                    admin,
                    PRICES,
                    false,
                    mapOf("priceList" to "Wholesale $run", "product" to "CONS-$run", "currency" to "CZK", "unitPrice" to 9999),
                )
            assertEquals(0 to 1, again.number("created") to again.number("skipped"))
            // The largest price the column holds keeps every digit it was sent with.
            val stored =
                jdbc.queryForList(
                    "select p.unit_price from invoicing_product_price p join invoicing_price_list l on l.id = p.price_list_id " +
                        "where l.name = ? order by p.unit_price",
                    BigDecimal::class.java,
                    "Wholesale $run",
                )
            assertEquals(listOf("60.50", "123456789012.34"), stored.map { it!!.setScale(2).toPlainString() })
        }

        @Test
        @Trait("requirement", "IM1")
        @Trait("requirement", "P3")
        fun `a wrong row of prices is reported, also between two rows of one request`() {
            product("CONS", unit("Hour"))
            priceList("Wholesale", group())
            val group = group()
            priceList("Doubled", group)
            priceList("Doubled", group)
            val list = "Wholesale $run"
            val sku = "CONS-$run"

            val answer =
                import(
                    admin,
                    PRICES,
                    false,
                    mapOf("product" to sku, "unitPrice" to 1),
                    mapOf("priceList" to list, "unitPrice" to 1),
                    mapOf("priceList" to list, "product" to sku, "currency" to "czk", "unitPrice" to 1),
                    mapOf("priceList" to list, "product" to sku, "unitPrice" to -1),
                    mapOf("priceList" to "Doubled $run", "product" to sku, "unitPrice" to 1),
                    mapOf("priceList" to list, "product" to "nothing $run", "unitPrice" to 1),
                    mapOf("priceList" to list, "product" to sku, "currency" to "EUR", "unitPrice" to 1),
                    mapOf("priceList" to list, "product" to sku.lowercase(), "currency" to "EUR", "unitPrice" to 2),
                    mapOf("priceList" to list, "product" to sku, "currency" to "USD", "unitPrice" to BigDecimal("1000000000000")),
                )

            assertEquals(
                listOf(
                    Triple(1, "priceListId", "Eolent.Validation.Required"),
                    Triple(2, "productId", "Invoicing.Price.ProductNotFound"),
                    Triple(3, "currency", "Eolent.Validation.Invalid"),
                    Triple(4, "unitPrice", "Eolent.Validation.Invalid"),
                    Triple(5, "priceList", "Eolent.Validation.Ambiguous"),
                    Triple(6, "product", "Eolent.Validation.UnknownValue"),
                    Triple(7, "productId", "Eolent.Validation.Duplicate"),
                    Triple(8, "productId", "Eolent.Validation.Duplicate"),
                    Triple(9, "unitPrice", "Eolent.Validation.Invalid"),
                ),
                answer.errors(),
            )
        }

        @Test
        @Trait("requirement", "IM1")
        @Trait("requirement", "X3")
        fun `an import needs its permission, and names nothing to a caller who cannot read the catalog`() {
            unit("Hour")
            grant("catalog-clerk@main.example", "Invoicing.Catalog.Read", "Invoicing.Catalog.Manage")
            grant(
                "blind-importer@main.example",
                "Invoicing.Catalog.Manage",
                "Invoicing.Products.Import",
            )
            val body = mapOf("dryRun" to true, "rows" to listOf(mapOf("name" to "A $run")))
            for (caller in listOf(clerk, nobody)) {
                assertEquals(403, caller.post(PRODUCTS, body).status)
                assertEquals(403, caller.post(PRICES, body).status)
            }

            val hidden = import(blind, PRODUCTS, true, mapOf("name" to "A $run", "unit" to "Hour $run"))
            assertEquals(listOf(Triple(1, "unit", "Eolent.Validation.UnknownValue")), hidden.errors())
        }
    }
