package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.mail.application.MailDispatcher
import com.eolentislabs.eolent.mail.application.MailSendResult
import com.eolentislabs.eolent.mail.application.MailTransport
import com.eolentislabs.eolent.mail.application.OutgoingMail
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A relay that keeps what it is given; an address that starts with `refused` is refused for good. */
class RecordingRelay : MailTransport {
    val sent = ConcurrentLinkedQueue<OutgoingMail>()

    override fun send(
        mail: OutgoingMail,
        smtp: com.eolentislabs.eolent.mail.application.SmtpSettings,
    ): MailSendResult {
        if (mail.to.any { it.startsWith("refused") }) return MailSendResult.permanently("rejected")
        sent += mail
        return MailSendResult.OK
    }
}

@TestConfiguration(proxyBeanMethods = false)
open class Relay {
    @Bean
    open fun relay(): RecordingRelay = RecordingRelay()
}

private const val READER = "0192f000-0000-7000-8000-00000000000f"
private const val STAFF = "0192f000-0000-7000-8000-000000000010"

/** Sending by e-mail over HTTP with the mail module installed (PRD PD3 to PD5). */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(Relay::class)
class SendHttpTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val relay: RecordingRelay,
        private val mail: MailDispatcher,
        private val outbox: OutboxDispatcher,
        private val settings: Settings,
        private val jdbc: JdbcTemplate,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))
        private val shop = PdfShop(admin)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        @BeforeEach
        fun configure() {
            jdbc.update("delete from eolent_mail_message")
            relay.sent.clear()
            val global = SettingContext(null)
            settings.set("Mail.Smtp.Host", SettingLevel.GLOBAL, ManifestValue.Text("relay.example"), global)
            settings.set("Mail.Smtp.Security", SettingLevel.GLOBAL, ManifestValue.Text("none"), global)
            settings.set("Mail.Sender.Address", SettingLevel.GLOBAL, ManifestValue.Text("noreply@example.test"), global)
        }

        private fun send(
            url: String,
            body: Any? = null,
            key: String? = UUID.randomUUID().toString(),
            caller: PrincipalCaller = admin,
        ) = caller.call(
            "POST",
            "$url/actions/send",
            body,
            headers = key?.let { mapOf("Idempotency-Key" to it) }.orEmpty(),
        )

        private fun accepted(answer: Answer) = answer.also { assertEquals(202, it.status, "${it.body}") }

        private fun messages() = jdbc.queryForObject("select count(*) from eolent_mail_message", Int::class.java)

        private fun recipients(vararg addresses: String) = mapOf("recipients" to addresses.toList())

        // The dispatcher sends on threads of its own; then the event of the outcome is delivered to the module.
        private fun deliver(
            url: String,
            vararg expected: String,
        ) {
            val deadline = System.nanoTime() + 20_000_000_000L
            while (true) {
                mail.round()
                while (outbox.dispatchDue() > 0) continue
                val statuses = admin.get("$url/sends").items.map { it["status"] as String }
                if (statuses.sorted() == expected.sorted()) return
                check(System.nanoTime() < deadline) { "The sends stayed $statuses" }
                Thread.sleep(25)
            }
        }

        private fun invoiceUrl(printed: Printed) = "/api/v1/invoices/${printed.id}"

        @Test
        @Trait("requirement", "PD3")
        @Trait("requirement", "PD4")
        fun `an invoice goes to the customer's invoicing e-mail with its file, once for one key`() {
            val invoice = shop.invoice(shop.seller(email = "billing@seller.example"))
            val url = invoiceUrl(invoice)
            val before = admin.get(url)
            val customer = before.body["customerCompanyId"]
            val put =
                admin.call("PUT", "/api/v1/customers/$customer/invoicing-settings", mapOf("invoicingEmail" to "pay@customer.example"))
            assertEquals(200, put.status, "${put.body}")

            val key = UUID.randomUUID().toString()
            val send = accepted(send(url, key = key))
            val repeat = accepted(send(url, key = key))

            assertEquals(send.body, repeat.body)
            assertEquals(1, messages())
            assertEquals(422, send(url, recipients("other@customer.example"), key).status)
            assertEquals(invoice.id, send.body["invoiceId"])
            assertEquals(listOf("pay@customer.example"), send.body["recipients"])
            assertEquals("queued", send.body["status"])
            assertNull(send.body["failureReason"])
            assertEquals(Principals.ADMINISTRATOR, send.body["sentBy"])
            val after = admin.get(url)
            assertEquals(before.etag, after.etag)
            assertEquals(before.body["updatedAt"], after.body["updatedAt"])

            deliver(url, "sent")

            val message = relay.sent.single()
            assertEquals(listOf("pay@customer.example"), message.to)
            assertEquals("billing@seller.example", message.replyTo)
            assertTrue(message.subject.startsWith("Faktura ${invoice.number} od Dodavatel Žluťoučký s.r.o. "), message.subject)
            assertTrue(message.text.startsWith("V příloze posíláme fakturu ${invoice.number} od "), message.text)
            val file = message.attachments.single()
            assertEquals("${invoice.number}.pdf", file.name)
            assertEquals("application/pdf", file.contentType)
            assertEquals(send.body["pdfSha256"], HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file.content)))
            val listed = admin.get("$url/sends").items.single()
            assertEquals(send.body["id"], listed["id"])
            assertEquals(send.body["sentAt"], listed["sentAt"])
        }

        @Test
        @Trait("requirement", "PD3")
        @Trait("requirement", "PD4")
        fun `a credit note goes with a message, each address once, and a refusal of the relay is kept`() {
            val invoice = shop.invoice()
            val note = shop.creditNote(invoice)
            val url = "/api/v1/credit-notes/${note.id}"

            val first =
                accepted(
                    send(
                        url,
                        mapOf(
                            "recipients" to listOf(" a@b.test ", "A@B.TEST", "c@d.test"),
                            "message" to "Dobrý den,\nposíláme opravu.",
                        ),
                    ),
                )
            assertEquals(listOf("a@b.test", "c@d.test"), first.body["recipients"])
            deliver(url, "sent")
            val message = relay.sent.single()
            assertNull(message.replyTo)
            assertTrue(message.subject.startsWith("Opravný daňový doklad ${note.number} od "), message.subject)
            assertTrue(message.text.startsWith("Dobrý den,\nposíláme opravu.\n\nV příloze posíláme opravný daňový doklad"), message.text)

            accepted(send(url, recipients("refused@b.test")))
            deliver(url, "sent", "failed")
            val failed = admin.get("$url/sends").items.first()
            assertEquals("failed", failed["status"])
            assertEquals("rejected", failed["failureReason"])

            // No address left in the events or the audit entries of the sends.
            val written = jdbc.queryForList("select * from eolent_outbox").joinToString { row -> row.values.joinToString() }
            assertTrue("InvoiceSend" in written)
            for (address in listOf("a@b.test", "c@d.test", "refused@b.test")) assertTrue(address !in written, address)
        }

        @Test
        @Trait("requirement", "PD3")
        fun `what cannot be sent is refused and leaves nothing`() {
            val seller = shop.seller()
            val invoice = shop.invoice(seller)
            val url = invoiceUrl(invoice)

            fun refused(
                body: Any?,
                code: String,
                pointer: String,
            ) {
                val answer = send(url, body)
                assertEquals(400, answer.status, "${answer.body}")
                assertEquals(listOf(code), answer.codes, "${answer.body}")
                assertEquals(listOf(pointer), answer.pointers, "${answer.body}")
            }
            refused(null, "Invoicing.Send.NoRecipient", "/recipients")
            refused(recipients(), "Invoicing.Send.NoRecipient", "/recipients")
            refused(recipients("a@b.test", "Ann <a@b.test>"), "Eolent.Validation.Invalid", "/recipients/1")
            refused(
                recipients("a".repeat(64) + "@" + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(62)),
                "Eolent.Validation.Invalid",
                "/recipients/0",
            )
            refused(mapOf("recipients" to (0..10).map { "a$it@b.test" }), "Eolent.Validation.Invalid", "/recipients")
            refused(mapOf("recipients" to listOf("a@b.test"), "message" to "x".repeat(2001)), "Eolent.Validation.Invalid", "/message")
            refused(mapOf("recipients" to listOf("a@b.test"), "message" to "a\u0000b"), "Eolent.Validation.Invalid", "/message")

            val keyless = send(url, recipients("a@b.test"), key = null)
            assertEquals(400, keyless.status, "${keyless.body}")
            assertEquals(listOf("Eolent.Validation.Invalid"), keyless.codes)

            val draft = shop.draft(seller, "Work")
            val drafted = send("/api/v1/invoices/${draft.id()}", recipients("a@b.test"))
            assertEquals(409, drafted.status, "${drafted.body}")
            assertEquals("Invoicing.Invoice.NotConfirmed", drafted.body["code"])
            val note = shop.ok(admin.post("$url/credit-notes", mapOf("taxPointDate" to "2026-11-25", "reason" to "r")))
            val noteDraft = send("/api/v1/credit-notes/${note.id()}", recipients("a@b.test"))
            assertEquals("Invoicing.CreditNote.NotConfirmed", noteDraft.body["code"])

            val second = Caller(PrincipalKind.USER, UUID.fromString(SECOND_TENANT_ADMINISTRATOR), UUID.fromString(SECOND_TENANT_ID))
            val stranger = PrincipalCaller(client, tokens.issue(second))
            assertEquals(404, send(url, recipients("a@b.test"), caller = stranger).status)
            assertEquals(404, stranger.get("$url/sends").status)

            assertEquals(0, messages())
            assertEquals(0, admin.get("$url/sends").items.size)
        }

        private fun holding(
            principal: String,
            vararg permissions: String,
        ): PrincipalCaller {
            val role = shop.ok(admin.post("/api/v1/roles", mapOf("name" to "send ${UUID.randomUUID()}")))
            shop.ok(admin.post("/api/v1/roles/${role.id()}/grants", mapOf("permissions" to permissions.toList())), 200)
            shop.ok(admin.call("PUT", "/api/v1/users/$principal/roles/${role.id()}"), 200)
            return PrincipalCaller(client, Principals.token(tokens, principal))
        }

        @Test
        @Trait("requirement", "PD3")
        @Trait("requirement", "PD5")
        fun `sending and finding recipients have permissions of their own and readers see the traces`() {
            val invoice = shop.invoice()
            val note = shop.creditNote(invoice)
            val url = invoiceUrl(invoice)
            val noteUrl = "/api/v1/credit-notes/${note.id}"
            accepted(send(url, recipients("seen@b.test")))
            val body = recipients("a@b.test")
            val reader = holding(READER, "Invoicing.Invoices.Read")
            val staff = holding(STAFF, "Invoicing.Invoices.Read", "Invoicing.Invoices.Send")

            assertEquals(listOf("seen@b.test"), reader.get("$url/sends").items.single()["recipients"])
            assertEquals(403, send(url, body, caller = reader).status)
            assertEquals(403, reader.get("$noteUrl/sends").status)
            assertEquals(403, reader.get("/api/v1/invoice-sends?filter[recipient]=seen@b.test").status)
            assertEquals(202, send(url, body, caller = staff).status)
            assertEquals(403, send(noteUrl, body, caller = staff).status)
            val trace = staff.get("$url/sends").items.first()["id"]
            assertEquals(403, staff.post("/api/v1/invoice-sends/$trace/actions/forget-recipients").status)
        }

        @Test
        @Trait("requirement", "PD5")
        fun `an address is found by the whole of it and removed, also with an erased customer`() {
            val invoice = shop.invoice()
            val note = shop.creditNote(invoice)
            val url = invoiceUrl(invoice)
            val address = "Find.${System.nanoTime()}@b.test"
            val one = accepted(send(url, recipients(address)))
            val two = accepted(send("/api/v1/credit-notes/${note.id}", recipients(address)))
            val search = "/api/v1/invoice-sends?filter[recipient]=${address.lowercase()}"

            val first = admin.get("$search&limit=1")
            assertEquals(two.body["id"], first.items.single()["id"])
            val cursor = first.body["nextCursor"] as String
            assertEquals(one.body["id"], admin.get("$search&limit=1&cursor=$cursor").items.single()["id"])
            assertEquals(400, admin.get("$url/sends?limit=1&cursor=$cursor").status)
            assertEquals(0, admin.get("/api/v1/invoice-sends?filter[recipient]=ind.x@b.test").items.size)
            for (uri in listOf("/api/v1/invoice-sends", "/api/v1/invoice-sends?filter[recipient]=nobody")) {
                assertEquals(400, admin.get(uri).status, uri)
            }

            val forget = "/api/v1/invoice-sends/${one.body["id"]}/actions/forget-recipients"
            repeat(2) {
                val forgotten = admin.post(forget)
                assertEquals(200, forgotten.status, "${forgotten.body}")
                assertNull(forgotten.body["recipients"])
                assertEquals(one.body["pdfSha256"], forgotten.body["pdfSha256"])
            }
            assertEquals(two.body["id"], admin.get(search).items.single()["id"])
            assertEquals(404, admin.post("/api/v1/invoice-sends/${UUID.randomUUID()}/actions/forget-recipients").status)

            val customer = admin.get(url).body["customerCompanyId"]
            val company = admin.get("/api/v1/companies/$customer")
            assertEquals(200, admin.post("/api/v1/companies/$customer/erase", null, company.etag).status)
            while (outbox.dispatchDue() > 0) continue
            assertEquals(0, admin.get(search).items.size)
            val trace = admin.get("/api/v1/credit-notes/${note.id}/sends").items.single()
            assertNull(trace["recipients"])
            assertNotEquals("", trace["pdfSha256"])
            assertNotNull(trace["sentAt"])
        }
    }

private const val SECOND_TENANT_ADMINISTRATOR = "0192f000-0000-7000-8000-00000000000e"
private const val SECOND_TENANT_ID = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e11"

/** An application that did not add the mail module, or not the PDF. */
@SpringBootTest(
    classes = [InvoicingHost::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.autoconfigure.exclude=com.eolentislabs.eolent.mail.api.MailAutoConfiguration"],
)
@AutoConfigureRestTestClient
class WithoutMailTest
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
        @Trait("requirement", "PD3")
        fun `an application without the mail module says so and keeps no trace`() {
            val url = "/api/v1/invoices/${shop.invoice().id}"

            val answer =
                admin.call(
                    "POST",
                    "$url/actions/send",
                    mapOf("recipients" to listOf("a@b.test")),
                    headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                )

            assertEquals(409, answer.status, "${answer.body}")
            assertEquals("Invoicing.Send.NotAvailable", answer.body["code"])
            assertEquals(0, admin.get("$url/sends").items.size)
        }
    }

/** An application with the mail module and no PDF: there is nothing to attach. */
@SpringBootTest(
    classes = [InvoicingHost::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.autoconfigure.exclude=com.eolentislabs.eolent.invoicing.pdf.InvoicingPdfAutoConfiguration"],
)
@AutoConfigureRestTestClient
class SendWithoutPdfTest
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
        @Trait("requirement", "PD3")
        fun `a send is refused as the download is and keeps no trace`() {
            val url = "/api/v1/invoices/${shop.invoice().id}"

            val answer =
                admin.call(
                    "POST",
                    "$url/actions/send",
                    mapOf("recipients" to listOf("a@b.test")),
                    headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                )

            assertEquals(409, answer.status, "${answer.body}")
            assertEquals("Invoicing.Pdf.NotAvailable", answer.body["code"])
            assertEquals(0, admin.get("$url/sends").items.size)
        }
    }
