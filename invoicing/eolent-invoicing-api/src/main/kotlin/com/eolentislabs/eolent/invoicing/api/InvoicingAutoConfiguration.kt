package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.invoicing.application.CreditNoteService
import com.eolentislabs.eolent.invoicing.application.CustomerErasedSubscriber
import com.eolentislabs.eolent.invoicing.application.DocumentCopies
import com.eolentislabs.eolent.invoicing.application.InvoicePaymentStateWriter
import com.eolentislabs.eolent.invoicing.application.InvoiceSendService
import com.eolentislabs.eolent.invoicing.application.InvoiceService
import com.eolentislabs.eolent.invoicing.application.InvoicingMigrationGuard
import com.eolentislabs.eolent.invoicing.application.MailOutcomeSubscriber
import com.eolentislabs.eolent.invoicing.application.MigrationService
import com.eolentislabs.eolent.invoicing.application.PaymentStateGrant
import com.eolentislabs.eolent.invoicing.application.PrintLinkService
import com.eolentislabs.eolent.invoicing.application.SellerService
import com.eolentislabs.eolent.invoicing.application.SourcedInvoiceGrant
import com.eolentislabs.eolent.invoicing.application.SourcedInvoiceService
import com.eolentislabs.eolent.invoicing.application.TaxRateService
import com.eolentislabs.eolent.invoicing.contracts.CreditNoteLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoiceLookup
import com.eolentislabs.eolent.invoicing.contracts.InvoicePaymentState
import com.eolentislabs.eolent.invoicing.contracts.InvoicingMigration
import com.eolentislabs.eolent.invoicing.contracts.SellerLookup
import com.eolentislabs.eolent.invoicing.contracts.SourcedInvoices
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingStores
import com.eolentislabs.eolent.invoicing.infrastructure.InvoicingUnitOfWork
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.parties.contracts.CompanyLookup
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurationPackages
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar
import org.springframework.core.type.AnnotationMetadata
import java.time.Clock

/** Settings of the Invoicing module (`eolent.invoicing.*`). */
@ConfigurationProperties("eolent.invoicing")
public data class InvoicingProperties(
    /** Whether another module may set the payment state of invoices (PRD K3). Off unless the host turns it on, for the payments module. */
    val acceptsPaymentState: Boolean = false,
    /** Whether another module may create draft invoices for its own records (PRD O1). Off unless the host turns it on. */
    val acceptsSourcedInvoices: Boolean = false,
)

/** Lets Hibernate find the module's rows next to the application's own entities. */
internal class InvoicingEntityPackages : ImportBeanDefinitionRegistrar {
    override fun registerBeanDefinitions(
        importingClassMetadata: AnnotationMetadata,
        registry: BeanDefinitionRegistry,
    ) {
        AutoConfigurationPackages.register(registry, "com.eolentislabs.eolent.invoicing.infrastructure")
    }
}

/**
 * The Invoicing module: its tables (`db/eolent-modules/invoicing`), the stores, the use cases, the lookups other modules use
 * (`InvoiceLookup`, `CreditNoteLookup`, `SellerLookup`, `InvoicePaymentState`,
 * `InvoicingMigration`) and the operations. Add it after Parties.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class])
@EnableConfigurationProperties(InvoicingProperties::class)
@Import(
    InvoicingEntityPackages::class,
    InvoicesController::class,
    CreditNotesController::class,
    PrintController::class,
    PdfController::class,
    SendController::class,
    IssuedDocumentsController::class,
    IssuedDocumentsConfiguration::class,
    ImportsController::class,
    CatalogImportConfiguration::class,
    SellersController::class,
    TaxRatesController::class,
    UnitsController::class,
    CustomerGroupsController::class,
    ProductsController::class,
    PriceListsController::class,
    CustomerSettingsController::class,
)
public class InvoicingAutoConfiguration {
    @Bean
    public fun eolentInvoicingSchema(): ModuleSchema = ModuleSchema("invoicing")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicingStores(em: EntityManager): InvoicingStores = InvoicingStores(em)

    /**
     * Migration calls need the host permission `Invoicing.Migration.Resolve`. A load has no caller: whoever runs the load
     * program holds the database and the load key (hub spec/load.md section 2).
     */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicingMigrationGuard(access: AccessEvaluator): InvoicingMigrationGuard =
        InvoicingMigrationGuard {
            if (LoadScope.isActive) return@InvoicingMigrationGuard
            val caller = TenantContext.currentCaller ?: throw PlatformException(PlatformErrors.UNAUTHENTICATED)
            access.demand(caller, TenantContext.currentTenantId, PermissionName(MIGRATION_RESOLVE))
        }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicingPaymentStateGrant(properties: InvoicingProperties): PaymentStateGrant =
        PaymentStateGrant(properties.acceptsPaymentState)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSourcedInvoiceGrant(properties: InvoicingProperties): SourcedInvoiceGrant =
        SourcedInvoiceGrant(properties.acceptsSourcedInvoices)

    @Bean
    @ConditionalOnMissingBean(SourcedInvoices::class)
    public fun eolentSourcedInvoices(
        invoices: InvoiceService,
        stores: InvoicingStores,
        clock: ObjectProvider<Clock>,
        grant: SourcedInvoiceGrant,
    ): SourcedInvoiceService = SourcedInvoiceService(invoices, stores.invoices, clock.getIfAvailable { Clock.systemUTC() }, grant)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTaxRateService(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        audit: ObjectProvider<AuditTrail>,
    ): TaxRateService =
        TaxRateService(
            stores.taxRates,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable {
                Clock.systemUTC()
            },
            audit.ifAvailable,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentCatalogService(
        stores: InvoicingStores,
        companies: CompanyLookup,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        audit: ObjectProvider<AuditTrail>,
    ): CatalogService =
        CatalogService(
            stores.catalog,
            companies,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable {
                Clock.systemUTC()
            },
            stores.sends,
            audit.ifAvailable,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSellerService(
        stores: InvoicingStores,
        companies: CompanyLookup,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        audit: ObjectProvider<AuditTrail>,
    ): SellerService =
        SellerService(
            stores.sellers,
            stores.invoices,
            companies,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable {
                Clock.systemUTC()
            },
            audit.ifAvailable,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoiceService(
        stores: InvoicingStores,
        companies: CompanyLookup,
        sequences: SequenceAdmin,
        catalog: CatalogService,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        copies: DocumentCopies,
        audit: ObjectProvider<AuditTrail>,
    ): InvoiceService =
        InvoiceService(
            stores.invoices,
            stores.sellers,
            stores.taxRates,
            companies,
            sequences,
            catalog,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            copies,
            audit.ifAvailable,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentCreditNoteService(
        stores: InvoicingStores,
        sequences: SequenceAdmin,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        copies: DocumentCopies,
        audit: ObjectProvider<AuditTrail>,
    ): CreditNoteService =
        CreditNoteService(
            stores.invoices,
            stores.sellers,
            sequences,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            copies,
            audit.ifAvailable,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentPrintLinkService(
        stores: InvoicingStores,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        tenants: TenantDirectory,
    ): PrintLinkService =
        PrintLinkService(
            stores.printLinks,
            stores.invoices,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            tenants,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicingMigrationService(
        stores: InvoicingStores,
        companies: CompanyLookup,
        guard: InvoicingMigrationGuard,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        copies: DocumentCopies,
    ): MigrationService =
        MigrationService(
            stores.invoices,
            stores.sellers,
            stores.taxRates,
            companies,
            guard,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            copies,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoicePaymentStateWriter(
        stores: InvoicingStores,
        unit: UnitOfWork,
        clock: ObjectProvider<Clock>,
        grant: PaymentStateGrant,
    ): InvoicePaymentStateWriter =
        InvoicePaymentStateWriter(
            stores.invoices,
            InvoicingUnitOfWork(unit),
            clock.getIfAvailable {
                Clock.systemUTC()
            },
            grant,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentInvoiceSendService(
        stores: InvoicingStores,
        mail: MailSender,
        unit: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        audit: ObjectProvider<AuditTrail>,
    ): InvoiceSendService =
        InvoiceSendService(
            stores.sends,
            stores.catalog,
            mail,
            InvoicingUnitOfWork(unit),
            ids,
            clock.getIfAvailable {
                Clock.systemUTC()
            },
            audit.ifAvailable,
        )

    @Bean
    public fun eolentInvoicingMailOutcomeSubscriber(sends: InvoiceSendService): EventSubscriber = MailOutcomeSubscriber(sends)

    @Bean
    public fun eolentInvoicingCustomerErasedSubscriber(catalog: CatalogService): EventSubscriber = CustomerErasedSubscriber(catalog)

    // The lookups other modules use, by the interfaces of the contracts.
    @Bean
    @ConditionalOnMissingBean(InvoiceLookup::class)
    public fun eolentInvoiceLookup(service: InvoiceService): InvoiceLookup = service

    @Bean
    @ConditionalOnMissingBean(CreditNoteLookup::class)
    public fun eolentCreditNoteLookup(service: CreditNoteService): CreditNoteLookup = service

    @Bean
    @ConditionalOnMissingBean(SellerLookup::class)
    public fun eolentSellerLookup(service: SellerService): SellerLookup = service

    @Bean
    @ConditionalOnMissingBean(InvoicePaymentState::class)
    public fun eolentInvoicePaymentState(writer: InvoicePaymentStateWriter): InvoicePaymentState = writer

    @Bean
    @ConditionalOnMissingBean(InvoicingMigration::class)
    public fun eolentInvoicingMigration(service: MigrationService): InvoicingMigration = service

    private companion object {
        const val MIGRATION_RESOLVE = "Invoicing.Migration.Resolve"
    }
}
