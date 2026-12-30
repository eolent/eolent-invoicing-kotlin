package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import java.util.UUID

/**
 * Marks a send as sent or failed from the events of the mail module (PRD PD4). The events are read as text, as the mail
 * manifest names them; a message of another module has another key and is left alone.
 */
public class MailOutcomeSubscriber(
    private val sends: InvoiceSendService,
) : EventSubscriber {
    override val eventTypes: Set<String> = setOf(SENT, FAILED)

    override fun handle(envelope: EventEnvelope) {
        fun text(name: String): String? =
            envelope.data
                .get(name)
                ?.takeIf { it.isString }
                ?.stringValue()
        val id = text("key")?.takeIf { it.startsWith(InvoiceSendService.KEY_PREFIX) }?.removePrefix(InvoiceSendService.KEY_PREFIX)
        val send = id?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return
        sends.recordOutcome(send, envelope.type == SENT, text("reason"))
    }

    public companion object {
        public const val SENT: String = "mail.message.sent"
        public const val FAILED: String = "mail.message.failed"
    }
}
