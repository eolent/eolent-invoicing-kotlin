package com.eolentislabs.eolent.invoicing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The layer rules of hub ADR 0009 for this repository, read from the sources and the Gradle files: what a layer may
 * import and which project may depend on which. The rules hold for every file there is, so they bite as soon as code
 * arrives.
 */
class ArchitectureTest {
    private val root: File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private val layers = listOf("domain", "contracts", "application", "infrastructure", "api", "pdf", "load")

    private fun sources(layer: String): List<File> =
        File(root, "invoicing/eolent-invoicing-$layer/src/main").walkTopDown().filter { it.extension == "kt" }.toList()

    private fun imports(file: File): List<String> =
        file.readLines().filter { it.startsWith("import ") }.map { it.removePrefix("import ").substringBefore(" as ").trim() }

    private fun violations(
        layer: String,
        forbidden: (String) -> Boolean,
    ): List<String> =
        sources(layer).flatMap { file ->
            imports(file).filter(forbidden).map { "${file.relativeTo(root)}: import $it" }
        }

    private val own = "com.eolentislabs.eolent.invoicing"

    @Test
    fun `every file declares the package of its layer`() {
        val wrong =
            layers.flatMap { layer ->
                sources(layer).filterNot { file ->
                    file.readLines().any { it.startsWith("package $own.$layer") }
                }
            }
        assertEquals(emptyList(), wrong.map { it.relativeTo(root).path })
    }

    @Test
    fun `the domain imports no framework and no other layer`() {
        assertEquals(emptyList(), violations("domain") { it.startsWith("com.eolentislabs.") && !it.startsWith("$own.domain") })
        assertEquals(emptyList(), violations("domain") { it.startsWith("org.") || it.startsWith("jakarta.") || it.startsWith("tools.") })
    }

    @Test
    fun `the contracts import nothing but their own package and the outbox of the kernel`() {
        val outbox = "com.eolentislabs.eolent.kernel.outbox.Outbox"
        assertEquals(
            emptyList(),
            violations("contracts") { it.startsWith("com.eolentislabs.") && !it.startsWith("$own.contracts") && it != outbox },
        )
        assertEquals(emptyList(), violations("contracts") { it.startsWith("org.") || it.startsWith("jakarta.") || it.startsWith("tools.") })
    }

    @Test
    fun `the application layer imports no Spring, JPA, JDBC or web type and no outer layer`() {
        val outside = listOf("org.springframework.", "jakarta.", "javax.", "java.sql.", "org.hibernate.", "io.swagger.")
        assertEquals(emptyList(), violations("application") { name -> outside.any { name.startsWith(it) } })
        assertEquals(emptyList(), violations("application") { it.startsWith("$own.infrastructure") || it.startsWith("$own.api") })
    }

    @Test
    fun `the infrastructure layer does not reach into the api layer or the web`() {
        assertEquals(emptyList(), violations("infrastructure") { it.startsWith("$own.api") })
        assertEquals(
            emptyList(),
            violations("infrastructure") {
                it.startsWith("org.springframework.web") ||
                    it.startsWith("com.eolentislabs.eolent.web")
            },
        )
    }

    @Test
    fun `the api layer does not reach into the persistence classes`() {
        // The EntityManager is handed to the stores by the auto-configuration, which is all the api layer does with it.
        assertEquals(
            emptyList(),
            violations("api") {
                (it.startsWith("jakarta.persistence") && it != "jakarta.persistence.EntityManager") ||
                    it.startsWith("org.hibernate")
            },
        )
    }

    @Test
    fun `the PDF sees only the contracts, and only it uses PDFBox`() {
        val allowed = listOf("$own.contracts", "$own.pdf")
        val foreign = violations("pdf") { name -> name.startsWith("com.eolentislabs.") && allowed.none { name.startsWith(it) } }
        assertEquals(emptyList(), foreign)
        for (layer in layers - "pdf") {
            assertEquals(emptyList(), violations(layer) { it.startsWith("org.apache.pdfbox") || it.startsWith("org.apache.fontbox") })
        }
        val artifact = File(root, "invoicing/eolent-invoicing/build.gradle.kts").readText()
        assertTrue("eolent-invoicing-pdf" !in artifact, "The PDF is optional: the module's artifact does not bring it.")
    }

    @Test
    fun `projects depend only inwards`() {
        val allowed =
            mapOf(
                "domain" to emptySet(),
                "contracts" to emptySet(),
                "application" to setOf("domain", "contracts"),
                "infrastructure" to setOf("application", "domain", "contracts"),
                "api" to setOf("infrastructure", "application", "domain", "contracts"),
                // The optional PDF knows only what it prints; nothing but a test depends on it.
                "pdf" to setOf("contracts"),
            )
        for ((layer, may) in allowed) {
            val text = File(root, "invoicing/eolent-invoicing-$layer/build.gradle.kts").readText()
            // What a test uses is not a dependency of the published artifact.
            val used =
                Regex("""(\w+)\(project\(":invoicing:eolent-invoicing-([a-z]+)"\)\)""")
                    .findAll(text)
                    .filterNot { it.groupValues[1].startsWith("test") }
                    .map { it.groupValues[2] }
                    .toSet()
            assertTrue(may.containsAll(used), "$layer depends on ${used - may}")
        }
    }
}
