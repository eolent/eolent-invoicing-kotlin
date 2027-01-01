package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.invoicing.application.InvoiceSendService
import com.eolentislabs.eolent.invoicing.application.ListPosition
import com.eolentislabs.eolent.invoicing.application.MailOutcomeSubscriber
import com.eolentislabs.eolent.invoicing.application.SendContent
import com.eolentislabs.eolent.invoicing.application.SendDocument
import com.eolentislabs.eolent.invoicing.domain.Invoice
import com.eolentislabs.eolent.invoicing.domain.InvoiceSend
import com.eolentislabs.eolent.invoicing.domain.SendStatuses
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.events.ActorType
import com.eolentislabs.eolent.kernel.events.EventContext
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.mail.MailLimits
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailQueueResult
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.mail.UnavailableMailSender
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.mail.infrastructure.JdbcMailSender
import com.eolentislabs.eolent.mail.infrastructure.JdbcMailStore
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The message table of the mail module beside the module's own. */
@TestConfiguration(proxyBeanMethods = false)
open class MailTables {
    @Bean
    open fun mailSchema(): ModuleSchema = ModuleSchema("mail")

    @Bean
    open fun mailStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): JdbcMailStore = JdbcMailStore(JdbcClient.create(dataSource), schema.vendor)
}

private val PDF = byteArrayOf(1, 2, 3)

/** The traces of what was sent (PRD PD3 to PD5) and the message queued with them, on the real stores of both modules. */
@Import(MailTables::class)
class InvoiceSendDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        private val ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
        private val mails: JdbcMailStore,
    ) : CreditNoteShop(stores, unit, ids, sequences, jdbc) {
        private val caller = UUID.randomUUID()
        private var composed = 0

        private fun sends(mail: MailSender = JdbcMailSender(mails, ids, clock)) =
            InvoiceSendService(stores.sends, stores.catalog, mail, InvoicingUnitOfWork(unit), ids, clock)

        @BeforeEach
        fun emptyQueue() {
            jdbc.update("delete from invoicing_invoice_send")
            jdbc.update("delete from eolent_mail_message")
        }

        private fun confirmed(): Invoice {
            val id = draft()
            goods(id, standard, "1", "100")
            return s.invoices.confirm(id) { }
        }

        private fun InvoiceSendService.send(
            document: Invoice,
            vararg recipients: String,
        ): InvoiceSend =
            send(
                document,
                SendDocument(recipients.toList().takeIf { it.isNotEmpty() }),
                {
                    composed++
                    SendContent("Invoice", "Attached.", "seller@example.test", "invoice.pdf", PDF)
                },
                caller,
            )

        private fun traces() = jdbc.queryForObject("select count(*) from invoicing_invoice_send", Int::class.java)

        private fun queued() = jdbc.queryForObject("select count(*) from eolent_mail_message", Int::class.java)

        private fun published() = jdbc.queryForObject("select count(*) from eolent_outbox", Int::class.java)

        // 254 characters, the longest address there is: 64 before the @, 189 after it.
        private fun longest(number: Int) = "r$number".padEnd(64, 'a') + "@" + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(61)

        @Test
        @Trait("requirement", "PD3")
        @Trait("requirement", "PD5")
        fun `the longest list of recipients is stored whole and found again`(): Unit =
            inTenant {
                val addresses = (0 until InvoiceSendService.MAX_RECIPIENTS).map(::longest)
                addresses.forEach {
                    assertEquals(254, it.length)
                    assertEquals(true, MailLimits.isAddress(it))
                }
                val invoice = confirmed()
                val send = sends().send(invoice, *addresses.toTypedArray())

                val stored = sends().listOfDocument(invoice.id, 10, null).items.single()
                assertEquals(addresses, stored.recipients)
                assertEquals("seller@example.test", stored.replyTo)
                assertEquals(SendStatuses.QUEUED, stored.status)
                assertEquals(caller, stored.sentBy)
                assertEquals(send.createdAt, stored.createdAt)
                assertContentEquals(MessageDigest.getInstance("SHA-256").digest(PDF), stored.pdfSha256)
                assertEquals(
                    addresses.sumOf { it.length + 1 } + 1,
                    jdbc.queryForObject("select length(recipients) from invoicing_invoice_send", Int::class.java),
                )
                for (address in listOf(addresses.first(), addresses.last().uppercase())) {
                    assertEquals(
                        send.id,
                        sends()
                            .listByRecipient(address, 10, null)
                            .items
                            .single()
                            .id,
                    )
                    assertEquals(1, sends().listByRecipient(address, 10, null).items.size)
                }
                // A part of an address is not the address.
                assertEquals(0, sends().listByRecipient(addresses.first().drop(1), 10, null).items.size)
                assertEquals(0, sends().listByRecipient(addresses.last().dropLast(1), 10, null).items.size)

                val message = mails.due(Instant.parse("2030-01-01T00:00:00Z"), 10).single()
                assertEquals("invoicing:send:${send.id}", message.key)
                assertEquals(addresses, message.recipients)
            }

        @Test
        @Trait("requirement", "PD4")
        fun `a send that cannot be saved sends nothing and leaves no trace`(): Unit =
            inTenant {
                val invoice = confirmed()
                val before = published()
                // The message is queued, and then the unit of work fails.
                val real = JdbcMailSender(mails, ids, clock)
                val failing =
                    object : MailSender {
                        override fun queue(message: MailMessage): MailQueueResult {
                            assertEquals(MailQueueResult.QUEUED, real.queue(message))
                            error("the disk is full")
                        }
                    }
                assertFailsWith<IllegalStateException> { sends(failing).send(invoice, "a@example.test") }
                assertEquals(0, traces())
                assertEquals(0, queued())

                // The trace cannot be written: the database refuses a document it does not have.
                for (table in listOf("invoicing_invoice_vat_row", "invoicing_invoice_line")) {
                    jdbc.update("delete from $table where invoice_id = ?", InvoicingDatabase.bind(invoice.id))
                }
                jdbc.update("delete from invoicing_invoice where id = ?", InvoicingDatabase.bind(invoice.id))
                assertFailsWith<Exception> { sends().send(invoice, "a@example.test") }
                assertEquals(0, traces())
                assertEquals(0, queued())
                assertEquals(before, published())
            }

        @Test
        fun `without the mail module nothing is composed and nothing kept`(): Unit =
            inTenant {
                val invoice = confirmed()
                val refused = assertFailsWith<ModuleException> { sends(UnavailableMailSender()).send(invoice, "a@example.test") }
                assertEquals("Invoicing.Send.NotAvailable", refused.type.code.value)
                assertEquals(0, composed)
                assertEquals(0, traces())
            }

        @Test
        @Trait("requirement", "PD5")
        fun `addresses are removed on request and with an erased customer`(): Unit =
            inTenant {
                val service = sends()
                val first = confirmed()
                val one = service.send(first, "a@example.test")
                val two = service.send(first, "b@example.test")
                val erasedCustomer = customer
                customer = companies.put("Another")
                val other = service.send(confirmed(), "c@example.test")

                TenantContext.inTenant(UUID.randomUUID()) {
                    assertFailsWith<NotFoundException> { service.forgetRecipients(one.id) }
                    assertEquals(0, service.listByRecipient("a@example.test", 10, null).items.size)
                    s.catalog.eraseCustomer(erasedCustomer)
                }
                assertEquals(1, service.listByRecipient("a@example.test", 10, null).items.size)

                val forgotten = service.forgetRecipients(one.id)
                assertNull(forgotten.recipients)
                assertEquals(32, forgotten.pdfSha256.size)
                assertEquals("seller@example.test", forgotten.replyTo)
                assertNull(service.forgetRecipients(one.id).recipients)
                assertEquals(0, service.listByRecipient("a@example.test", 10, null).items.size)
                assertEquals(1, service.listByRecipient("b@example.test", 10, null).items.size)

                s.catalog.eraseCustomer(erasedCustomer)
                assertEquals(0, service.listByRecipient("b@example.test", 10, null).items.size)
                assertEquals(1, service.listByRecipient("c@example.test", 10, null).items.size)
                assertEquals(3, traces())
                assertEquals(
                    SendStatuses.QUEUED,
                    service
                        .listOfDocument(first.id, 10, null)
                        .items
                        .single { it.id == two.id }
                        .status,
                )
                assertEquals(
                    other.id,
                    service
                        .listByRecipient("c@example.test", 10, null)
                        .items
                        .single()
                        .id,
                )
            }

        @Test
        @Trait("requirement", "PD4")
        fun `the mail module's report marks a send once and keeps removed addresses removed`(): Unit =
            inTenant {
                val service = sends()
                val invoice = confirmed()
                val sent = service.send(invoice, "a@example.test")
                val failed = service.send(invoice, "b@example.test")
                val quoted = service.send(invoice, "c@example.test")
                service.forgetRecipients(failed.id)
                val subscriber = MailOutcomeSubscriber(service)

                fun report(
                    type: String,
                    key: String,
                    reason: String? = null,
                ) {
                    val data = mapper.createObjectNode().put("key", key)
                    reason?.let { data.put("reason", it) }
                    val context = EventContext(tenant, ActorType.SYSTEM)
                    val trace = TraceContext("00-${"1".repeat(32)}-${"2".repeat(16)}-01")
                    subscriber.handle(EventEnvelope(ids.next(), "urn:eolent:module:mail", type, clock.instant(), data, context, trace))
                }

                report(MailOutcomeSubscriber.SENT, "invoicing:send:${sent.id}")
                report(MailOutcomeSubscriber.FAILED, "invoicing:send:${sent.id}", "late")
                report(MailOutcomeSubscriber.FAILED, "invoicing:send:${failed.id}", "rejected")
                report(MailOutcomeSubscriber.FAILED, "invoicing:send:${quoted.id}", "550 <c@example.test> rejected")
                // Keys of other modules and of nothing.
                report(MailOutcomeSubscriber.SENT, "other:send:${sent.id}")
                report(MailOutcomeSubscriber.SENT, "invoicing:send:nothing")
                report(MailOutcomeSubscriber.SENT, "invoicing:send:${UUID.randomUUID()}")

                val traces = service.listOfDocument(invoice.id, 10, null).items.associateBy { it.id }
                assertEquals(SendStatuses.SENT, traces.getValue(sent.id).status)
                assertNull(traces.getValue(sent.id).failureReason)
                assertEquals(SendStatuses.FAILED, traces.getValue(failed.id).status)
                assertEquals("rejected", traces.getValue(failed.id).failureReason)
                assertEquals(SendStatuses.FAILED, traces.getValue(quoted.id).status)
                assertNull(traces.getValue(quoted.id).failureReason, "Only a code is kept: a text can quote an address.")
                assertNull(traces.getValue(failed.id).recipients)
            }

        @Test
        fun `the traces of a document are paged, newest first, also when made at one instant`(): Unit =
            inTenant {
                val service = sends()
                val invoice = confirmed()
                val all = (1..3).map { service.send(invoice, "a$it@example.test").id }
                val first = service.listOfDocument(invoice.id, 2, null)
                assertEquals(true, first.hasMore)
                val last = first.items.last()
                val second = service.listOfDocument(invoice.id, 2, ListPosition(last.createdAt, last.id))
                assertFalse(second.hasMore)
                val seen = (first.items + second.items).map { it.id }
                assertEquals(all.toSet(), seen.toSet())
                assertEquals(3, seen.size)
            }
    }
