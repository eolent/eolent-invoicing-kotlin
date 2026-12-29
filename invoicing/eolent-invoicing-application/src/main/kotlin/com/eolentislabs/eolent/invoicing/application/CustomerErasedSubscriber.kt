package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import java.util.UUID

/**
 * Removes the invoicing e-mail of a company that Parties erased (PRD C1). The event is read as text, as the Parties manifest
 * names it: `id` is the erased company, the tenant is that of the envelope. A repeated delivery finds nothing left to remove.
 */
public class CustomerErasedSubscriber(
    private val catalog: CatalogService,
) : EventSubscriber {
    override val eventTypes: Set<String> = setOf(COMPANY_ERASED)

    override fun handle(envelope: EventEnvelope) {
        val text =
            envelope.data
                .get("id")
                ?.takeIf { it.isString }
                ?.stringValue()
        val id = text?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        catalog.eraseCustomer(checkNotNull(id) { "The ${envelope.type} event names no company." })
    }

    public companion object {
        /** A company was erased. */
        public const val COMPANY_ERASED: String = "parties.company.erased"
    }
}
