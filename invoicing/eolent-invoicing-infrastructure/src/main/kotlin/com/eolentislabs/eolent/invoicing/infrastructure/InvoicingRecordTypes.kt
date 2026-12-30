package com.eolentislabs.eolent.invoicing.infrastructure

import kotlin.reflect.KClass

/** The JPA classes of the records a load writes: the load reads what it wrote by them. */
public object InvoicingRecordTypes {
    public val seller: KClass<*> = SellerRow::class
    public val taxRate: KClass<*> = TaxRateRow::class
    public val unit: KClass<*> = UnitRow::class
    public val product: KClass<*> = ProductRow::class
    public val invoice: KClass<*> = InvoiceRow::class
}
