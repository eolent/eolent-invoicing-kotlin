package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.sql.SQLException
import java.sql.SQLRecoverableException
import java.sql.SQLTransientException

/**
 * The unit of work of the module's writes: a failure of the database that may pass (a lost connection, a server that is
 * going down or has no room) is `503 Eolent.Unavailable` and not an unexpected error. Each write is one transaction, so
 * nothing of it was saved and the client may ask again; a failure of the commit itself leaves that unknown, as any lost
 * answer does. What the kernel already types (lost races, unique indexes, refusals) goes through unchanged.
 */
public class InvoicingUnitOfWork(
    private val inner: UnitOfWork,
) : UnitOfWork {
    override fun <T> run(work: (Outbox) -> T): T = typed(work) { inner.run(it) }

    override fun <T> runSerializable(work: (Outbox) -> T): T = typed(work) { inner.runSerializable(it) }

    override fun <T> runRetryingConflicts(work: (Outbox) -> T): T = typed(work) { inner.runRetryingConflicts(it) }

    // What the work failed with is kept: on a lost connection the rollback fails too, and its exception, which says nothing
    // about the connection, takes the place of the first one.
    private fun <T> typed(
        work: (Outbox) -> T,
        call: ((Outbox) -> T) -> T,
    ): T {
        var failedWith: Throwable? = null
        return runCatching {
            call { outbox ->
                failedWith = null
                runCatching { work(outbox) }.onFailure { failedWith = it }.getOrThrow()
            }
        }.getOrElse { failure -> throw typedFailure(failure, failedWith) }
    }

    private fun typedFailure(
        failure: Throwable,
        failedWith: Throwable?,
    ): Throwable =
        if (failure !is PlatformException && (isTransient(failure) || failedWith?.let(::isTransient) == true)) {
            PlatformException(PlatformErrors.UNAVAILABLE, "The database failed during the write.", failure)
        } else {
            failure
        }

    private fun isTransient(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().any {
            it is SQLTransientException ||
                it is SQLRecoverableException ||
                // SQLSTATE: connection exceptions, too few resources, the server shutting down.
                TRANSIENT_STATES.any { prefix -> it.sqlState?.startsWith(prefix) == true }
        }

    private companion object {
        val TRANSIENT_STATES = listOf("08", "53", "57P")
    }
}
