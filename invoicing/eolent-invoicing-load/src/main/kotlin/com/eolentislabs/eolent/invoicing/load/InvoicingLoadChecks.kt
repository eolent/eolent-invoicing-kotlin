package com.eolentislabs.eolent.invoicing.load

import com.eolentislabs.eolent.invoicing.application.InvoicingLoading
import com.eolentislabs.eolent.invoicing.domain.DocumentTypes
import com.eolentislabs.eolent.load.LoadBadValue
import com.eolentislabs.eolent.load.LoadCheck
import com.eolentislabs.eolent.load.LoadCheckSum
import com.eolentislabs.eolent.load.LoadColumn
import com.eolentislabs.eolent.load.LoadRead
import java.math.BigDecimal

/** Where the old system holds its invoices or credit notes. */
public data class InvoicingSourceTable(
    /** The table (or view). */
    val table: String,
    /** Its key. */
    val keyColumn: String,
    /** The column that holds the key of the seller. */
    val sellerColumn: String,
    /** What a legacy identifier of a seller begins with, `source:entry:`, as the mapping names the entry of the sellers. */
    val sellerPrefix: String,
    /** The issue date. */
    val issueDateColumn: String,
    /** The currency code. */
    val currencyColumn: String,
    /** The total with VAT, with the sign the module holds: negative on a credit note. */
    val totalColumn: String,
)

private const val YEAR_LENGTH = 4

/**
 * The checks of a load of invoices: what the old tables total, and what was loaded, by seller, year of issue and
 * currency. A load program declares them as beans.
 */
public object InvoicingLoadChecks {
    /** The check of the invoices. A row of the old table that was not loaded shows as a difference. */
    public fun invoices(
        loading: InvoicingLoading,
        source: InvoicingSourceTable,
    ): LoadCheck = check("Invoicing.Invoices.GrandTotal", DocumentTypes.INVOICE, loading, source)

    /** The check of the credit notes. */
    public fun creditNotes(
        loading: InvoicingLoading,
        source: InvoicingSourceTable,
    ): LoadCheck = check("Invoicing.CreditNotes.GrandTotal", DocumentTypes.CREDIT_NOTE, loading, source)

    private fun check(
        id: String,
        documentType: String,
        loading: InvoicingLoading,
        source: InvoicingSourceTable,
    ): LoadCheck =
        LoadCheck(id) { snapshot ->
            val old = mutableMapOf<String, BigDecimal>()
            val loaded = mutableMapOf<String, BigDecimal>()
            val columns =
                listOf(
                    source.keyColumn,
                    source.sellerColumn,
                    source.issueDateColumn,
                    source.currencyColumn,
                    source.totalColumn,
                ).map { LoadColumn(null, it) }
            snapshot.read(LoadRead(source.table, null, emptyList(), columns, 1) { false }) { row ->
                val (seller, issued, currency, total) = row.drop(1)
                val group = "${source.sellerPrefix}${text(seller)} ${year(issued)} ${text(currency)}"
                old.merge(group, amount(total), BigDecimal::add)
            }
            for (total in loading.totals(documentType)) {
                val group = "${total.sellerLegacyId} ${total.year} ${total.currency}"
                loaded.merge(group, total.grandTotal, BigDecimal::add)
            }
            (old.keys + loaded.keys).sorted().map {
                LoadCheckSum(it, old[it] ?: BigDecimal.ZERO, loaded[it] ?: BigDecimal.ZERO)
            }
        }

    private fun text(value: Any?): String = value?.toString()?.trim().orEmpty()

    private fun amount(value: Any?): BigDecimal =
        if (value == null || value == LoadBadValue) BigDecimal.ZERO else value.toString().toBigDecimal()

    // A date comes as a date or as ISO text, both of which begin with the year.
    private fun year(value: Any?): String = text(value).take(YEAR_LENGTH)
}
