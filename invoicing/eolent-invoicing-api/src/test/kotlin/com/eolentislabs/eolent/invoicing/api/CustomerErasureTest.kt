package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The settings of a customer and the erasure of a company (PRD C1); the test delivers the outbox itself. */
@SpringBootTest(classes = [InvoicingHost::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class CustomerErasureTest
    @Autowired
    constructor(
        client: RestTestClient,
        tokens: OwnTokenIssuer,
        private val dispatcher: OutboxDispatcher,
        private val jdbc: JdbcTemplate,
    ) {
        private val admin = PrincipalCaller(client, Principals.token(tokens, Principals.ADMINISTRATOR))

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = InvoicingDatabase.register(registry)
        }

        private fun ok(
            answer: Answer,
            status: Int = 201,
        ): Answer = answer.also { assertEquals(status, it.status, "${it.body}") }

        private fun company() = ok(admin.post("/api/v1/companies", mapOf("name" to "Co ${System.nanoTime()}", "kind" to "legalEntity")))

        private fun put(
            customerId: String,
            body: Map<String, Any?>,
            etag: String? = null,
        ) = admin.call("PUT", "/api/v1/customers/$customerId/invoicing-settings", body, etag)

        private fun act(
            company: Answer,
            action: String,
        ) = ok(admin.post("/api/v1/companies/${company.id()}/$action", null, company.etag), 200)

        private fun deliver() {
            while (dispatcher.dispatchDue() > 0) continue
        }

        @Test
        @Trait("requirement", "C1")
        fun `settings are set only for a company that exists and is not erased`() {
            assertEquals(404, put(UUID.randomUUID().toString(), mapOf("invoicingEmail" to "a@example.com")).status)
            val deactivated = company()
            act(deactivated, "deactivate")
            ok(put(deactivated.id(), mapOf("invoicingEmail" to "a@example.com")), 200)
            val erased = company()
            act(erased, "erase")
            val answer = put(erased.id(), mapOf("invoicingEmail" to "a@example.com"))
            assertEquals(400, answer.status, "${answer.body}")
            assertEquals(listOf("Invoicing.Invoice.CustomerNotActive"), answer.codes)
            assertEquals(listOf("/customerCompanyId"), answer.pointers)
        }

        @Test
        @Trait("requirement", "C1")
        fun `erasing a company removes its invoicing e-mail and keeps its group`() {
            val group = ok(admin.post("/api/v1/customer-groups", mapOf("name" to "G ${System.nanoTime()}"))).id()
            val customer = company()
            ok(put(customer.id(), mapOf("customerGroupId" to group, "invoicingEmail" to "a@example.com")), 200)
            act(customer, "erase")
            deliver()
            val uri = "/api/v1/customers/${customer.id()}/invoicing-settings"
            val settings = admin.get(uri)
            assertNull(settings.body["invoicingEmail"])
            assertEquals(group, settings.body["customerGroupId"])

            // Delivery is at least once: the event a second time changes nothing.
            jdbc.update("update eolent_outbox set delivered_at = null where type = 'parties.company.erased'")
            deliver()
            assertEquals(settings.etag, admin.get(uri).etag)
        }
    }
