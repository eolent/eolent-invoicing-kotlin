package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentState
import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentStates
import com.eolentislabs.eolent.invoicing.domain.AmountLimits
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID

/** What the host grants: the write of the payment state is for a module the host names (PRD K3). */
public data class PaymentStateGrant(
    val allowed: Boolean,
)

/** The data of `invoicing.invoice.payment-state-changed`. */
public data class PaymentStateChangedData(
    val invoiceId: UUID,
    val paymentState: String,
    val paidAmount: BigDecimal,
    val paymentStateVersion: Long,
)

/** The one write other modules may make (PRD K3): the payment state of a confirmed invoice. Only a newer version is applied. */
public class InvoicePaymentStateWriter(
    private val store: InvoiceStore,
    private val unit: UnitOfWork,
    private val clock: Clock,
    private val grant: PaymentStateGrant,
) : InvoicePaymentState {
    override fun update(
        invoiceId: UUID,
        state: String,
        paidAmount: BigDecimal,
        version: Long,
    ): Boolean {
        check(grant.allowed) { "The host has not granted the payment state write: set eolent.invoicing.accepts-payment-state=true." }
        require(state == InvoicePaymentStates.UNPAID || state == InvoicePaymentStates.PARTLY_PAID || state == InvoicePaymentStates.PAID) {
            "Not a payment state."
        }
        require(paidAmount.stripTrailingZeros().scale() <= 2) { "An amount has at most two decimals." }
        require(paidAmount.signum() >= 0) { "An amount is not negative." }
        require(AmountLimits.holds(paidAmount)) { "The amount is too large." }
        require(version >= 1) { "A version is 1 or more." }
        // The save is conditional on the invoice's row version, so of two calls that read the same row only one commits: the other
        // gets a concurrency conflict, and its retry sees the newer version.
        return unit.runRetryingConflicts { outbox ->
            val invoice = store.find(invoiceId)
            if (invoice == null || invoice.isDraft) notFound()
            val stored = invoice.paymentStateVersion
            if (stored != null && version <= stored) {
                false
            } else {
                val now = clock.instant()
                invoice.paymentState = state
                invoice.paidAmount = paidAmount
                invoice.paymentStateVersion = version
                invoice.paymentStateAsOf = now
                invoice.updatedAt = now
                store.save(invoice)
                outbox.publish(CHANGED, PaymentStateChangedData(invoice.id, state, paidAmount, version), invoice.id.toString())
                true
            }
        }
    }

    public companion object {
        public const val CHANGED: String = "invoicing.invoice.payment-state-changed"
    }
}
