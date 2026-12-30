package com.eolentislabs.eolent.invoicing.application

import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

internal const val MODULE = "invoicing"

/** The version of a record: what the API shows as its ETag; a new one with every change. */
internal fun newVersion(): String = UUID.randomUUID().toString().replace("-", "")

internal fun notFound(): Nothing = throw NotFoundException()

/** A condition of the module that is a conflict with the state of the resource (409), such as changing a confirmed invoice. */
internal fun conflict(code: String): Nothing = throw ModuleException(ErrorType(ErrorCode(code), 409))

/**
 * Where the use cases run: serializable transactions that are repeated when a unique index is raced (the repeat finds the
 * winner and answers with the full message).
 */
internal object InvoicingTransactions {
    private const val ATTEMPTS = 3

    fun <T> run(
        unit: UnitOfWork,
        work: (Outbox) -> T,
    ): T {
        var attempt = 1
        while (true) {
            try {
                return unit.runSerializable(work)
            } catch (violation: UniqueViolationException) {
                if (attempt >= ATTEMPTS) map(violation)
                attempt++
            }
        }
    }

    // The unique indexes of the migrations that have a message of their own; any other index is the general
    // "someone else changed the same data", `409 Invoicing.Request.Conflict` (PRD X4).
    private val races =
        mapOf(
            "uq_invoicing_seller_company" to ("Invoicing.Seller.AlreadyRegistered" to "companyId"),
            "uq_invoicing_taxrate_name" to ("Invoicing.TaxRate.NameExists" to "name"),
            "uq_invoicing_unit_name" to ("Invoicing.Unit.NameExists" to "name"),
            "uq_invoicing_group_name" to ("Invoicing.CustomerGroup.NameExists" to "name"),
            "uq_invoicing_product_sku" to ("Invoicing.Product.SkuExists" to "sku"),
            "uq_invoicing_price" to ("Invoicing.Price.Exists" to "currency"),
            "uq_invoicing_invoice_number" to ("Invoicing.Legacy.NumberExists" to "documentNumber"),
        )

    fun map(violation: UniqueViolationException): Nothing {
        val name = violation.constraintName.orEmpty().substringAfterLast('.')
        val (code, field) = races[name] ?: conflict("Invoicing.Request.Conflict")
        Refusals.refuse(code, field)
    }
}

/** The validation answers of the module: platform items for the shape of a value, `Invoicing.*` codes for its own rules. */
internal object Refusals {
    fun pointer(field: String?): ProblemLocation = if (field == null) ProblemLocation.Request else ProblemLocation.Pointer("/$field")

    fun item(
        code: ErrorCode,
        field: String? = null,
    ): ValidationItem = ValidationItem(code, pointer(field))

    fun item(
        code: String,
        field: String? = null,
    ): ValidationItem = item(ErrorCode(code), field)

    fun refuse(
        code: String,
        field: String? = null,
    ): Nothing = throw ValidationException(listOf(item(code, field)))

    fun invalid(field: String): Nothing = throw ValidationException(listOf(item(PlatformErrors.Items.INVALID, field)))

    fun required(field: String): Nothing = throw ValidationException(listOf(item(PlatformErrors.Items.REQUIRED, field)))

    /** A duplicate: the code names the rule and [existingId] the record that holds the value, which the message names. */
    fun duplicate(
        code: String,
        field: String,
        existingId: UUID?,
    ): Nothing {
        val arguments = existingId?.let { mapOf("existingId" to it) }.orEmpty()
        throw ValidationException(listOf(item(code, field).copy(arguments = arguments)))
    }
}

/** Collects the violations of a request and refuses them together, as the platform's validation error. */
internal class Violations {
    private val items = mutableListOf<ValidationItem>()

    fun required(
        field: String,
        value: Any?,
    ): Boolean {
        val missing = value == null || (value is String && value.isBlank())
        if (missing) items += Refusals.item(PlatformErrors.Items.REQUIRED, field)
        return !missing
    }

    fun tooLong(
        field: String,
        value: String?,
        max: Int,
    ) {
        if (value != null && value.length > max) items += Refusals.item(PlatformErrors.Items.TOO_LONG, field)
    }

    fun invalid(field: String) {
        items += Refusals.item(PlatformErrors.Items.INVALID, field)
    }

    fun check(
        field: String,
        ok: Boolean,
    ) {
        if (!ok) invalid(field)
    }

    fun rule(
        code: String,
        field: String,
        ok: Boolean,
    ) {
        if (!ok) items += Refusals.item(code, field)
    }

    val isEmpty: Boolean get() = items.isEmpty()

    fun throwIfAny() {
        if (items.isNotEmpty()) throw ValidationException(items.toList())
    }
}

/** The audit entries of the module's entities: change sets from a flat snapshot of a record, less what changes with every change. */
internal class InvoicingAudit(
    private val trail: AuditTrail?,
) {
    fun change(
        outbox: Outbox,
        entity: String,
        kind: AuditKind,
        id: UUID,
        before: ObjectNode?,
        after: ObjectNode?,
        sensitive: Collection<String> = emptyList(),
    ) {
        trail?.recordChange(outbox, MODULE, entity, kind, id.toString(), AuditChanges.between(before, after, sensitive))
    }

    companion object {
        fun node(vararg properties: Pair<String, Any?>): ObjectNode {
            val node = JsonNodeFactory.instance.objectNode()
            for ((name, value) in properties) node.put(name, value?.toString())
            return node
        }
    }
}
