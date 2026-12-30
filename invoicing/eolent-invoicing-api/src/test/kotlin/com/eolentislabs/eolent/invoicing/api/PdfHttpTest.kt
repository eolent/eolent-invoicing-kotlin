package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SECOND_ADMINISTRATOR = "0192f000-0000-7000-8000-00000000000e"
private const val SECOND_TENANT = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e11"

/** A confirmed document of the tests: its id, its number and the id of its first line. */
internal class Printed(
    val id: String,
    val number: String,
    val line: String,
)

/** Sellers, invoices and credit notes made over HTTP, for the tests of the PDF operations. */
internal class PdfShop(
    private val admin: PrincipalCaller,
) {
    fun ok(
        answer: Answer,
        status: Int = 201,
    ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

    private fun company(
        name: String,
        email: String? = null,
    ) = ok(admin.post("/api/v1/companies", mapOf("name" to name, "kind" to "legalEntity", "country" to "CZ", "email" to email))).id()

    // Numbers of their own: the tests share one database, and another test searches its invoices by number.
    fun seller(
        format: String = "PDF{yyyy}{counter:0000}",
        email: String? = null,
    ): String {
        val seller =
            ok(
                admin.post(
                    "/api/v1/sellers",
                    mapOf(
                        "companyId" to company("Dodavatel Žluťoučký s.r.o. ${UUID.randomUUID()}", email),
                        "defaultCurrency" to "CZK",
                        "defaultPrintLanguage" to "cs",
                    ),
                ),
            )
        val url = "/api/v1/sellers/${seller.id()}/series"
        val first = ok(admin.post(url, mapOf("format" to format, "firstCounter" to 1), seller.etag))
        ok(
            admin.post(
                url,
                mapOf("format" to "PDFCN{yyyy}{counter:000}", "firstCounter" to 1, "documentType" to "creditNote"),
                first.etag,
            ),
        )
        return seller.id()
    }

    fun draft(
        seller: String,
        narration: String,
    ): Answer {
        val rate = ok(admin.post("/api/v1/tax-rates", mapOf("name" to "VAT ${UUID.randomUUID()}", "ratePercent" to 21))).id()
        val draft =
            ok(
                admin.post(
                    "/api/v1/invoices",
                    mapOf(
                        "sellerId" to seller,
                        "customerCompanyId" to company("Odběratel Řehoř a.s. ${UUID.randomUUID()}"),
                        "issueDate" to "2026-11-24",
                        "currency" to "EUR",
                        "conversionRate" to 25,
                    ),
                ),
            )
        return ok(
            admin.post(
                "/api/v1/invoices/${draft.id()}/lines",
                mapOf("taxRateId" to rate, "narration" to narration, "quantity" to 4, "unitPrice" to 25),
                draft.etag,
            ),
        )
    }

    fun invoice(
        seller: String = seller(),
        narration: String = "Příliš žluťoučký kůň úpěl ďábelské ódy",
    ): Printed {
        val draft = draft(seller, narration)
        val confirmed = ok(admin.post("/api/v1/invoices/${draft.id()}/confirm", null, draft.etag), 200)
        val line = (draft.body["lines"] as List<*>).first() as Map<*, *>
        return Printed(draft.id(), confirmed.body["documentNumber"] as String, line["id"] as String)
    }

    fun creditNote(invoice: Printed): Printed {
        val draft =
            ok(
                admin.post(
                    "/api/v1/invoices/${invoice.id}/credit-notes",
                    mapOf(
                        "taxPointDate" to "2026-11-25",
                        "reason" to "Vrácené zboží",
                        "lines" to listOf(mapOf("invoiceLineId" to invoice.line, "quantity" to 1)),
                    ),
                ),
            )
        val confirmed = ok(admin.post("/api/v1/credit-notes/${draft.id()}/confirm", null, draft.etag), 200)
        return Printed(draft.id(), confirmed.body["documentNumber"] as String, "")
    }
}

/** The answer of a download: the status, the bytes and the headers. */
internal class Download(
    val status: Int,
    val bytes: ByteArray,
    val headers: org.springframework.http.HttpHeaders,
)

internal fun download(
    client: RestTestClient,
    token: String,
    uri: String,
): Download {
    val result =
        client
            .get()
            .uri(uri)
            .header("Authorization", "Bearer $token")
            .exchange()
            .returnResult(ByteArray::class.java)
    return Download(result.status.value(), result.responseBody ?: ByteArray(0), result.responseHeaders)
}

/** The PDF operations over HTTP (PRD PD1, PD2): the file, its headers and name, and what is refused. */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class PdfHttpTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
    ) {
        private val token = Principals.token(tokens, Principals.ADMINISTRATOR)
        private val admin = PrincipalCaller(client, token)
        private val shop = PdfShop(admin)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun file(
            uri: String,
            name: String,
        ): ByteArray {
            val answer = download(client, token, uri)
            assertEquals(200, answer.status, String(answer.bytes))
            assertEquals("application/pdf", answer.headers.contentType.toString())
            val disposition = answer.headers.contentDisposition
            assertEquals("attachment", disposition.type)
            assertEquals(name, disposition.filename)
            assertEquals("nosniff", answer.headers.getFirst("X-Content-Type-Options"))
            val cache = answer.headers.cacheControl.orEmpty()
            assertTrue("no-store" in cache && "private" in cache, cache)
            assertContentEquals("%PDF-".toByteArray(), answer.bytes.copyOf(5))
            return answer.bytes
        }

        @Test
        @Trait("requirement", "PD1")
        fun `a confirmed invoice and its credit note are downloaded as files that are not cached and say what the print says`() {
            val invoice = shop.invoice()
            val note = shop.creditNote(invoice)

            val text = PdfReading.text(file("/api/v1/invoices/${invoice.id}/pdf", "${invoice.number}.pdf"))
            for (expected in listOf(
                "Faktura ${invoice.number}",
                "Dodavatel Žluťoučký s.r.o.",
                "Odběratel Řehoř a.s.",
                "Příliš žluťoučký kůň úpěl ďábelské ódy",
                "Celkem k úhradě: 121.00 EUR",
                "V účetní měně: 3 025.00 (× 25)",
                "1 / 1",
            )) {
                assertTrue(expected in text, "$expected is not in:\n$text")
            }

            val credited = PdfReading.text(file("/api/v1/credit-notes/${note.id}/pdf", "${note.number}.pdf"))
            for (expected in listOf(
                "Opravný daňový doklad ${note.number}",
                "Opravovaná faktura:",
                invoice.number,
                "Důvod opravy:",
                "Vrácené zboží",
                "Celkový rozdíl: -30.25 EUR",
                "Směnný kurz: 25",
                "V účetní měně: CZK",
                "-756.25",
            )) {
                assertTrue(expected in credited, "$expected is not in:\n$credited")
            }
            assertFalse("Splatnost" in credited)
        }

        @Test
        @Trait("requirement", "PD1")
        fun `the file name is the document number with what a file system refuses replaced`() {
            val invoice = shop.invoice(shop.seller("FA Ž/{yyyy}:\"*?<>|\\;{counter:0000}"))
            assertTrue(invoice.number.startsWith("FA Ž/2026:"), invoice.number)

            file("/api/v1/invoices/${invoice.id}/pdf", "FA Ž-2026--------;0001.pdf")
        }

        @Test
        @Trait("requirement", "PD1")
        fun `a draft, another tenant and a caller without the permission get no file`() {
            val seller = shop.seller()
            val invoice = shop.invoice(seller)
            val note = shop.creditNote(invoice)
            val draft = shop.draft(seller, "Work")
            val noteDraft =
                shop.ok(
                    admin.post("/api/v1/invoices/${invoice.id}/credit-notes", mapOf("taxPointDate" to "2026-11-25", "reason" to "r")),
                )

            fun refused(
                caller: PrincipalCaller,
                uri: String,
                status: Int,
                code: String? = null,
            ) {
                val answer = caller.get(uri)
                assertEquals(status, answer.status, "$uri ${answer.body}")
                if (code != null) assertEquals(code, answer.body["code"])
            }
            refused(admin, "/api/v1/invoices/${draft.id()}/pdf", 409, "Invoicing.Invoice.NotConfirmed")
            refused(admin, "/api/v1/credit-notes/${noteDraft.id()}/pdf", 409, "Invoicing.CreditNote.NotConfirmed")

            val second = Caller(PrincipalKind.USER, UUID.fromString(SECOND_ADMINISTRATOR), UUID.fromString(SECOND_TENANT))
            val stranger = PrincipalCaller(client, tokens.issue(second))
            refused(stranger, "/api/v1/invoices/${invoice.id}/pdf", 404)
            refused(stranger, "/api/v1/credit-notes/${note.id}/pdf", 404)
            refused(admin, "/api/v1/invoices/${note.id}/pdf", 404)
            refused(admin, "/api/v1/credit-notes/not-an-id/pdf", 404)

            val nobody = PrincipalCaller(client, Principals.token(tokens, Principals.NOBODY))
            refused(nobody, "/api/v1/invoices/${invoice.id}/pdf", 403)
            refused(nobody, "/api/v1/credit-notes/${note.id}/pdf", 403)
        }

        @Test
        @Trait("requirement", "PD2")
        fun `a document with a character no font has is refused and not printed with gaps`() {
            val invoice = shop.invoice(narration = "Tea 茶")

            val answer = admin.get("/api/v1/invoices/${invoice.id}/pdf")

            assertEquals(409, answer.status, "${answer.body}")
            assertEquals("Invoicing.Pdf.CharacterNotSupported", answer.body["code"])
            assertTrue("U+8336" in answer.body["detail"] as String, "${answer.body}")
        }
    }

/** An application that did not add the PDF artifact. */
@SpringBootTest(
    classes = [InvoicingHost::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.autoconfigure.exclude=com.eolentislabs.eolent.invoicing.pdf.InvoicingPdfAutoConfiguration"],
)
@AutoConfigureRestTestClient
class WithoutPdfTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val shop = PdfShop(admin)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        @Test
        @Trait("requirement", "PD1")
        fun `an application without the PDF artifact says that it has none`() {
            val invoice = shop.invoice()
            val note = shop.creditNote(invoice)

            for (uri in listOf("/api/v1/invoices/${invoice.id}/pdf", "/api/v1/credit-notes/${note.id}/pdf")) {
                val answer = admin.get(uri)
                assertEquals(409, answer.status, "${answer.body}")
                assertEquals("Invoicing.Pdf.NotAvailable", answer.body["code"])
            }
        }
    }
