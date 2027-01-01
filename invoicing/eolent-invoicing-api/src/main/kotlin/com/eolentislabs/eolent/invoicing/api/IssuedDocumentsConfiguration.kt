package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.files.contracts.RecordFileService
import com.eolentislabs.eolent.invoicing.application.DocumentCopies
import com.eolentislabs.eolent.invoicing.application.IssuedDocumentService
import com.eolentislabs.eolent.invoicing.application.IssuedFiles
import com.eolentislabs.eolent.invoicing.contracts.InvoicePdfRenderer
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingStores
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingUnitOfWork
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import java.time.Clock

/** The beans of issued documents: their own copy, the stored PDF and the upgrade (PRD IS1 to IS4). */
@Configuration(proxyBeanMethods = false)
public open class IssuedDocumentsConfiguration {
    /** What a document keeps of its own when it is issued (PRD IS1), with the language it is really printed in and its words. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicingDocumentCopies(stores: InvoicingStores): DocumentCopies =
        DocumentCopies(stores.sellers, stores.taxRates, stores.catalog, InvoicePrintLabels.printed)

    /** The stored PDFs (PRD IS3); made only when it is first needed, which is only with the PDF package. */
    @Bean
    @Lazy
    @ConditionalOnMissingBean
    public fun eolentInvoicingIssuedFiles(
        stores: InvoicingStores,
        files: ObjectProvider<RecordFileService>,
        unit: UnitOfWork,
        clock: ObjectProvider<Clock>,
    ): IssuedFiles =
        IssuedFiles(stores.issuedFiles, files.getObject(), InvoicingUnitOfWork(unit), clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicingDocumentPdfs(
        renderer: ObjectProvider<InvoicePdfRenderer>,
        issued: ObjectProvider<IssuedFiles>,
    ): DocumentPdfs = DocumentPdfs(renderer, issued)

    /** The PDF of documents needs the files module (PRD IS3): without it the application does not start. */
    @Bean
    public fun eolentInvoicingPdfRequiresFiles(
        renderer: ObjectProvider<InvoicePdfRenderer>,
        files: ObjectProvider<RecordFileService>,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            check(renderer.getIfAvailable() == null || files.getIfAvailable() != null) {
                "The PDF of invoices (eolent-invoicing-pdf) requires the files module: add " +
                    "com.eolentislabs.eolent:eolent-files to the application and set where it keeps the files " +
                    "(eolent.files.folder or eolent.files.s3.bucket)."
            }
        }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentIssuedDocumentService(
        stores: InvoicingStores,
        copies: DocumentCopies,
        unit: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
    ): IssuedDocumentService =
        IssuedDocumentService(stores.invoices, stores.issuedFiles, copies, InvoicingUnitOfWork(unit), audit.ifAvailable)
}
