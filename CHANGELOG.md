# Changelog

All notable changes to this repository. The format follows [Keep a Changelog](https://keepachangelog.com); versions follow [SemVer](https://semver.org).

## [Unreleased]

**Upgrade for credit notes:** the module has a schema change (`V3__credit_notes.sql`, run by the module's own migrations). `invoicing_invoice` gets `reason`, `credited_total` and `credited_total_accounting` (0 on existing rows), a foreign key from `corrects_invoice_id` with its index, and three check constraints (the document type with the corrected invoice; credited totals never above zero; a confirmed credit note has a reason and a total below zero). `invoicing_invoice_line` gets `corrects_line_id`, a unique key over `tenant_id` and `id` and the foreign key of the corrected line. On MySQL both corrected keys have a second foreign key on the id alone, because MySQL 9.7 does not look for the parent of a new row in a composite foreign key of a table to itself. Existing invoices keep the document type `invoice`: no data has to be filled.

**Grant the new permissions** to whoever may issue credit notes: `Invoicing.CreditNotes.Read`, `.Create`, `.Update`, `.Delete` and `.Confirm`. No permission on invoices gives them. Each seller needs a credit note series before the first confirmation. An application that implements `InvoiceStore` itself implements the changed methods; one that constructs the services of this module itself adds `CreditNoteService`.

**Upgrade from `0.2.0-alpha.19`:** the module has a schema change (`V2__invoice_accounting_currency.sql`, run by the module's own migrations): the nullable column `accounting_currency` of invoices, filled for confirmed invoices from their seller. A draft that was written before the upgrade keeps it empty: one in a foreign currency needs its conversion rate sent again before it can be confirmed. For a seller whose accounting currency was changed before the upgrade, the old one is not known any more and those invoices keep showing the current one. An application that constructs `CatalogService` itself passes Parties' `CompanyLookup` as the new second argument. Printed invoices name the payment method now, also when an issued invoice is printed again.

### Added

- **Credit notes** (PRD CN1 to CN11): a draft under `POST /api/v1/invoices/{invoiceId}/credit-notes`, and list, get, change, delete and confirm under `/api/v1/credit-notes`. A line credits a line of the invoice or an amount at one of its rates; never more than was invoiced, and an invoice credited in full or in parts nets to exactly zero. Confirming takes a number of the credit note series and lowers what the invoice charged. Events `invoicing.credit-note.created`, `.updated`, `.confirmed` and `.deleted`; a credit note publishes no event of an invoice, and no invoice operation or lookup returns one.
- **What was credited** (PRD CN9, K5): a confirmed invoice has `creditedTotal` and `creditedTotalAccounting`, in the API and in `InvoiceInfo`. `CreditNoteLookup` in the contracts returns confirmed credit notes (by id, many, by number, by tax point date, by invoice). A module that adds up sales reads both lookups.
- **Loading old credit notes** (PRD G5): `InvoicingMigration.importCreditNote` and `resolveCreditNote`, after the invoice and with figures already signed. The check also lists invoices whose credit notes exceed what was invoiced (`creditLimit:<rate>`) and invoices with a negative total or VAT row (`negativeTotal`, `negativeVat:<rate>`).
- **The printed credit note** (PRD CN12): `GET /api/v1/credit-notes/{creditNoteId}/print` and `POST .../print-link`, with the number of the corrected invoice, the reason, the date of the correction and, in a foreign currency, the rate and every amount in the accounting currency. As for invoices, only English and Czech are released for printing.
- **A credit note series** (PRD N1): a seller has one active number series per document type. `POST /api/v1/sellers/{sellerId}/series` takes `documentType` (`invoice`, the default, or `creditNote`) and retires only the active series of that type. No format is used twice by a seller, whatever the types.

### Changed

- **No invoice charges less than nothing** (PRD I3b). Confirming is refused with `400 Invoicing.Invoice.NegativeRate` at `lines` when the lines of any tax rate sum to less than zero, and therefore when the grand total would be below zero. A total of zero is allowed, and a draft may be negative while it is written. **A host that issued negative invoices as credit notes can no longer do so.** Invoices confirmed or loaded before the upgrade stay as they are.

### Fixed

- An invoice keeps the accounting currency its conversion rate was set for (PRD I1, K1): a later change of the seller's accounting currency changes no issued invoice, in the lookup other modules read or in the event. Confirming a draft whose rate was set for another accounting currency takes the rate 1 when the invoice is in the seller's currency and is refused with `Invoicing.Invoice.ConversionRateRequired` otherwise. A duplicate in a foreign currency keeps the rate only for display unless it has the tax point date of the original. A loaded invoice keeps the seller's accounting currency at the time of the load (`InvoicingMigration.importInvoice`): load invoices whose rates are to another one before the seller's is changed.
- Prices of a price list are resolved again (PRD P4) for every line with an active product when the customer, the currency or the tax point date of a draft changes, and when an invoice is duplicated. A change of the currency is refused with `Invoicing.Line.PriceRequired` (pointer `currency`) while a line has a list price without one in the new currency; a price or a line total that a person typed keeps its number in the new currency, as before. Confirming is refused with the new code `Invoicing.Line.PriceChanged` while a line has another price than the one that applies now (a line with a typed price or total where a list price applies included), and with `Invoicing.Line.TaxRateNotValid` while a tax rate is not valid on the tax point date (PRD I3, I6).
- No invoice is created, duplicated or confirmed for a seller whose company in Parties is deactivated or erased (PRD S1): `Invoicing.Invoice.SellerNotActive`.
- The module subscribes to `parties.company.erased` and removes the invoicing e-mail of the erased company, keeping its group (PRD C1). Setting the invoicing settings of an unknown company answers 404, of an erased one `Invoicing.Invoice.CustomerNotActive`. `CatalogService` takes Parties' `CompanyLookup` now (an application that constructs it itself passes it).
- The printed invoice says the payment method (PRD I13), with the words of the .NET module.

## [0.2.0-alpha.19] - 2026-12-28

**Upgrade from `0.2.0-alpha.18`:** raise `eolent-invoicing` to `0.2.0-alpha.19` together with the kernel and `eolent-parties` (both `0.2.0-alpha.19`). The module has no schema change in this release. Behaviour change: invoices printed in the ten held languages (`de`, `es`, `fr`, `it`, `pt-BR`, `pl`, `nl`, `sk`, `ja`, `zh-Hans`) now print in English until they are released; English and Czech invoices are unchanged.

- Raised to the kernel's `0.2.0-alpha.19` and to Parties `0.2.0-alpha.19` (`eolent-kernel`, `eolent-parties` in `gradle/libs.versions.toml`), one version for all of Eolent (hub ADR 0024).

### Added

- The printed invoice knows the twelve languages of the platform (the languages plan, step L6). `InvoicePrintLabels` holds the words of every language: English and Czech as they have always been, ten machine drafts (`de`, `es`, `fr`, `it`, `pt-BR`, `pl`, `nl`, `sk`, `ja`, `zh-Hans`) that no native speaker or accountant has read. The print holds them back: only the languages in `RELEASED_CULTURES` print in their own words, every other language prints in English (and says `lang="en"`), because the invoice carries terms with a legal meaning. The print language of an invoice is now matched like a browser language (`pt` and `pt-PT` are `pt-BR`, `zh-CN` is `zh-Hans`, Traditional Chinese and anything else get English). A correction by a native speaker is one pull request that changes the table, the list and the column "Invoice print" of `docs/languages.md` of the hub from *held* to *reviewed*; CI compares the list with that column. Nothing changes for English and Czech invoices.

## [0.2.0-alpha.18] - 2026-12-27

**Upgrade from `0.2.0-alpha.17`:** raise `eolent-invoicing` to `0.2.0-alpha.18` together with the kernel and `eolent-parties` (both `0.2.0-alpha.18`). The module has no schema change in this release.

- Raised to the kernel's `0.2.0-alpha.18` and to Parties `0.2.0-alpha.18` (`eolent-kernel`, `eolent-parties` in `gradle/libs.versions.toml`), one version for all of Eolent (hub ADR 0024).
- The messages of the module in German, Spanish, French, Italian, Brazilian Portuguese, Polish, Dutch, Slovak, Japanese and Simplified Chinese (ten new files, machine drafts that are unreviewed); the `languages` job of CI expects all twelve languages.
- CI only, no change to the packages: a `registry` job checks the module's manifest against the hub's API path registry (step R4 of the API path registry plan).

## [0.2.0-alpha.17] - 2026-12-26

**Upgrade from `0.2.0-alpha.15`:** raise `eolent-invoicing` to `0.2.0-alpha.17` together with the kernel and `eolent-parties` (both `0.2.0-alpha.17`). `0.2.0-alpha.16` was never released for this module. The module has no schema change in this release.

- Raised to the kernel's `0.2.0-alpha.17` and to Parties `0.2.0-alpha.17` (`eolent-kernel`, `eolent-parties` in `gradle/libs.versions.toml`), one version for all of Eolent (hub ADR 0024). The code of the module is unchanged. In the kernel, the people lookup moved from `GET /api/v1/people` to `GET /api/v1/user-lookup` in this release; Invoicing calls neither. The manifest and the contract copies of the .NET module (`dotnet-ref.txt`) are unchanged but for the version.

## [0.2.0-alpha.15] - 2026-12-25

The first release of the Kotlin Invoicing module (nothing to upgrade from). It builds on the kernel and on Parties `0.2.0-alpha.15` and has the manifest, operations and OpenAPI contract of the .NET module (`dotnet-ref.txt`); the .NET module is on NuGet at `0.2.0-alpha.15` too.

- The repository: build, CI, DCO and release workflows as in eolent-parties-kotlin; the manifest and the contract copies of the .NET module (`dotnet-ref.txt`); `docs/contract.md`, which says how the module proves that it matches the contract and how it validates. No code of the module yet (plan: the Kotlin add-ons plan K1 in the strategy repository).
- The printable invoice (PRD I11, I12): `GET /api/v1/invoices/{invoiceId}/print`, the one-minute single-use print link `POST .../print-link` and the unauthenticated `GET /api/v1/print/{token}` with the strict Content-Security-Policy, `Referrer-Policy: no-referrer` and `Cache-Control: no-store`; a used, expired or unknown link is 410 `Invoicing.PrintLink.Gone`. The page is plain HTML (cs and en labels) built from the snapshot of the parties. `eolent.invoicing.public-base-url` sets the origin of the link behind a proxy. All 61 operations are served and `ContractTest` compares every one of them with the golden OpenAPI file.
- Tests for the 25 requirements that had none (HTTP rule tests and tests of the lookups, the payment-state write, the migration and the log of the print link); every one of the 47 requirements of the PRD now has a tagged test and CI runs the requirements check with `--fail-on-missing`.
