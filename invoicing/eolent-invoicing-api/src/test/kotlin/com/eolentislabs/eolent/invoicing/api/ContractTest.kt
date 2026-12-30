package com.eolentislabs.eolent.invoicing.api

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The module is the same module as the .NET one (eolent-invoicing-dotnet at the commit of dotnet-ref.txt, whose files are
 * copied to src/test/resources/dotnet; CI compares the copies with that repository): the same manifest, and the same
 * HTTP contract, which the React kit is generated from.
 */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class ContractTest
    @Autowired
    constructor(
        private val client: RestTestClient,
    ) {
        private val mapper = JsonMapper.builder().build()

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun resource(path: String): JsonNode = mapper.readTree(javaClass.getResource(path)!!.readText())

        @Test
        fun `the manifest is the dotnet module's but for its version`() {
            val ours = resource("/META-INF/eolent/modules/invoicing/module.json") as tools.jackson.databind.node.ObjectNode
            val theirs = resource("/dotnet/module.json") as tools.jackson.databind.node.ObjectNode
            assertEquals(theirs.get("operations"), ours.get("operations"))
            assertEquals(theirs.get("permissions"), ours.get("permissions"))
            assertEquals(theirs.get("entities"), ours.get("entities"))
            assertEquals(theirs.get("events"), ours.get("events"))
            assertEquals(theirs.get("localization"), ours.get("localization"))
        }

        @Test
        fun `the OpenAPI description of the operations is the golden file of the dotnet module`() {
            val golden = resource("/dotnet/invoicing.v1.json")
            val actual =
                mapper.readTree(
                    client
                        .get()
                        .uri("/openapi/v1.json")
                        .exchange()
                        .returnResult(String::class.java)
                        .responseBody!!,
                )
            val ours = OpenApiContract(actual)
            val theirs = OpenApiContract(golden)
            val problems = mutableListOf<String>()
            for ((path, methods) in golden.get("paths").properties()) {
                for ((method, operation) in methods.properties()) {
                    val other = actual.get("paths").get(path)?.get(method)
                    if (other == null) {
                        problems += "${method.uppercase()} $path is not served"
                        continue
                    }
                    val expected = theirs.operation(operation)
                    val found = ours.operation(other)
                    for (key in expected.keys.union(found.keys)) {
                        if (expected[key] !=
                            found[key]
                        ) {
                            problems += "${method.uppercase()} $path $key:\n  .NET   ${expected[key]}\n  Kotlin ${found[key]}"
                        }
                    }
                }
            }
            assertTrue(problems.isEmpty(), problems.joinToString("\n"))
        }
    }

/**
 * What a client can see of an operation, after the `$ref`s are resolved: the id, the tag, the extensions, the parameters
 * (name, place, required), the media types and schemas of the body, the statuses and the schemas of the success answers.
 * Not compared: names of schema components, descriptions, examples, the order of keys, an integer's `format` (int32 and
 * int64 are one number to a client), and the `filter[...]` query parameters (the Kotlin kernel lists each filter as a
 * parameter, the .NET kernel names them in `x-eolent-filterable`; the extension is compared).
 */
internal class OpenApiContract(
    private val document: JsonNode,
) {
    fun operation(operation: JsonNode): Map<String, String> {
        val result = sortedMapOf<String, String>()
        result["operationId"] = operation.get("operationId").asString()
        result["tags"] = operation.get("tags").toString()
        for ((name, value) in operation.properties()) if (name.startsWith("x-eolent-")) result[name] = value.toString()
        result["secured"] = (operation.get("security")?.size() ?: 0 > 0).toString()
        result["parameters"] =
            operation
                .get("parameters")
                .elements()
                .map { Triple(it.get("name").asString(), it.get("in").asString(), it.get("required")?.asBoolean() == true) }
                .filterNot { it.first.startsWith("filter[") }
                .sortedBy { it.first }
                .toString()
        operation.get("requestBody")?.let { body ->
            result["body.required"] = (body.get("required")?.asBoolean() == true).toString()
            result["body"] =
                body.get("content").properties().sortedBy { it.key }.joinToString { (type, media) ->
                    "$type=${schema(media.get("schema"))}"
                }
        }
        for ((status, response) in operation.get("responses").properties().sortedBy { it.key }) {
            result["response $status"] =
                if (status.startsWith("2")) {
                    response.get("content")?.properties().orEmpty().sortedBy { it.key }.joinToString { (type, media) ->
                        "$type=${schema(media.get("schema"))}"
                    }
                } else {
                    "problem"
                }
        }
        return result
    }

    private fun JsonNode?.elements(): List<JsonNode> = this?.values()?.toList().orEmpty()

    private fun resolve(schema: JsonNode?): JsonNode {
        var current = schema ?: return mapper.createObjectNode()
        while (current.has("\$ref")) {
            current =
                document.get("components").get("schemas").get(current.get("\$ref").asString().substringAfterLast('/'))
        }
        return current
    }

    private fun schema(node: JsonNode?): String {
        var s = resolve(node)
        val types = sortedSetOf<String>()
        // A nullable object: the Kotlin description says "the object or null", the .NET one puts null among its types.
        val alternatives = s.get("oneOf")?.elements().orEmpty()
        if (alternatives.size == 2 && alternatives.any { it.get("type")?.asString() == "null" }) {
            types += "null"
            s = resolve(alternatives.single { it.get("type")?.asString() != "null" })
        }
        s.get("type")?.let { if (it.isArray) it.elements().forEach { t -> types += t.asString() } else types += it.asString() }
        if (s.get("nullable")?.asBoolean() == true) types += "null"
        val parts = mutableListOf("type=$types")
        s
            .get("format")
            ?.asString()
            ?.takeIf { "integer" !in types }
            ?.let { parts += "format=$it" }
        s.get("enum")?.let { parts += "enum=${it.elements().map { e -> e.asString() }.sorted()}" }
        s.get("properties")?.let { properties ->
            parts +=
                "properties={" + properties.properties().sortedBy { it.key }.joinToString { (name, value) -> "$name:${schema(value)}" } +
                "}"
        }
        s.get("required")?.let { parts += "required=${it.elements().map { r -> r.asString() }.sorted()}" }
        s.get("items")?.let { parts += "items=${schema(it)}" }
        s.get("additionalProperties")?.takeIf { it.isObject }?.let { parts += "additional=${schema(it)}" }
        return parts.joinToString(prefix = "(", postfix = ")")
    }

    private val mapper = JsonMapper.builder().build()
}
