package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CatalogStore
import com.eolentislabs.eolent.invoicing.application.InvoiceSendStore
import com.eolentislabs.eolent.invoicing.application.InvoiceStore
import com.eolentislabs.eolent.invoicing.application.IssuedFileStore
import com.eolentislabs.eolent.invoicing.application.PrintLinkStore
import com.eolentislabs.eolent.invoicing.application.SellerStore
import com.eolentislabs.eolent.invoicing.application.TaxRateStore
import jakarta.persistence.EntityManager

/**
 * The stores of the module on JPA, built over the application's [EntityManager]. Every statement is confined to the
 * current tenant, except the print link lookup.
 */
public class InvoicingStores(
    em: EntityManager,
) {
    public val sellers: SellerStore = JpaSellerStore(em)
    public val taxRates: TaxRateStore = JpaTaxRateStore(em)
    public val catalog: CatalogStore = JpaCatalogStore(em)
    public val invoices: InvoiceStore = JpaInvoiceStore(em)
    public val printLinks: PrintLinkStore = JpaPrintLinkStore(em)
    public val sends: InvoiceSendStore = JpaInvoiceSendStore(em)
    public val issuedFiles: IssuedFileStore = JpaIssuedFileStore(em)
}
