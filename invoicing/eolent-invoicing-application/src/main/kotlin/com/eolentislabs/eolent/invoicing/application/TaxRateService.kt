package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.invoicing.domain.MasterStatuses
import com.eolentislabs.eolent.invoicing.domain.TaxRate
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.util.UUID

/** The use cases of tax rates (PRD T1). */
public class TaxRateService(
    private val store: TaxRateStore,
    private val unit: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    audit: AuditTrail? = null,
) {
    private val audit = InvoicingAudit(audit)

    public fun create(request: CreateTaxRate): TaxRate =
        InvoicingTransactions.run(unit) { outbox ->
            val draft = TaxRateDraft.from(request)
            draft.validate()
            val now = clock.instant()
            val rate = TaxRate(ids.next(), now)
            draft.applyTo(rate)
            refuseName(rate.name, rate.id)
            rate.version = newVersion()
            store.add(rate)
            audit.change(outbox, "TaxRate", AuditKind.CREATE, rate.id, null, snapshot(rate))
            rate
        }

    public fun getRequired(id: UUID): TaxRate = store.find(id) ?: notFound()

    public fun list(includeDeactivated: Boolean): List<TaxRate> = store.list(includeDeactivated)

    public fun update(
        id: UUID,
        body: JsonNode?,
        precondition: (TaxRate) -> Unit,
    ): TaxRate =
        InvoicingTransactions.run(unit) { outbox ->
            val rate = getRequired(id).also(precondition)
            val patch = Patch.read(body, TaxRateDraft.PATCH_NAMES, TaxRateDraft.PATCH_BOOLEANS, TaxRateDraft.PATCH_NUMBERS)
            patch.throwIfInvalid()
            val draft = TaxRateDraft.from(rate, patch)
            draft.validate()
            val name = draft.name!!.trim()
            if (name != rate.name) refuseName(name, rate.id)
            val before = snapshot(rate)
            draft.applyTo(rate)
            touch(outbox, rate, before)
            rate
        }

    public fun deactivate(
        id: UUID,
        precondition: (TaxRate) -> Unit,
    ): TaxRate = setActive(id, false, precondition)

    public fun reactivate(
        id: UUID,
        precondition: (TaxRate) -> Unit,
    ): TaxRate = setActive(id, true, precondition)

    private fun setActive(
        id: UUID,
        active: Boolean,
        precondition: (TaxRate) -> Unit,
    ): TaxRate =
        InvoicingTransactions.run(unit) { outbox ->
            val rate = getRequired(id).also(precondition)
            if (rate.isActive != active) {
                val before = snapshot(rate)
                rate.status = if (active) MasterStatuses.ACTIVE else MasterStatuses.DEACTIVATED
                touch(outbox, rate, before)
            }
            rate
        }

    private fun refuseName(
        name: String,
        self: UUID,
    ) {
        store.findByName(name)?.takeIf { it != self }?.let { Refusals.duplicate("Invoicing.TaxRate.NameExists", "name", it) }
    }

    private fun touch(
        outbox: Outbox,
        rate: TaxRate,
        before: ObjectNode,
    ) {
        rate.updatedAt = clock.instant()
        rate.version = newVersion()
        store.save(rate)
        audit.change(outbox, "TaxRate", AuditKind.UPDATE, rate.id, before, snapshot(rate))
    }

    private companion object {
        fun snapshot(r: TaxRate): ObjectNode =
            InvoicingAudit.node(
                "id" to r.id,
                "name" to r.name,
                "ratePercent" to r.ratePercent.toPlainString(),
                "validFrom" to r.validFrom,
                "validTo" to r.validTo,
                "isStandard" to r.isStandard,
                "status" to r.status,
                "createdAt" to r.createdAt,
            )
    }
}
