# AGENTS.md

Guidance for AI coding agents (and humans) working in this repository.

## What this repository is

The Kotlin and Spring implementation of the **Invoicing** add-on module of Eolent (hub [ADR 0013](https://github.com/eolent/eolent/blob/main/docs/adr/0013-add-on-modules.md)), on PostgreSQL and MySQL. The specification lives in the hub, [eolent/eolent](https://github.com/eolent/eolent): the PRD `docs/prd/invoicing.md`, the ERD `docs/erd/invoicing.md`, the API conventions and the ADRs. When this code and the specification disagree, the specification wins, and the fix is a pull request in one of the two repositories, not a silent difference. The .NET implementation, [eolent-invoicing-dotnet](https://github.com/eolent/eolent-invoicing-dotnet), has the same manifest, operations, permissions and OpenAPI contract; `ContractTest` compares them, and `dotnet-ref.txt` names the .NET commit it compares with. [`docs/contract.md`](docs/contract.md) lists every check that keeps this code in line with the specification and says how input is validated: read it before changing anything.

The kernel and Parties are **not** here: this repository uses the released `com.eolentislabs.eolent` artifacts from Maven Central (the kernel from [eolent-kotlin](https://github.com/eolent/eolent-kotlin), Parties from [eolent-parties-kotlin](https://github.com/eolent/eolent-parties-kotlin)). The main code uses only `eolent-parties-contracts` (hub ADR 0009); the tests host the whole Parties module. Something the module needs from the kernel is a change in eolent-kotlin first, released, then taken here by raising `eolent-kernel` (or `eolent-parties`) in `gradle/libs.versions.toml`.

## Layout

```
settings.gradle.kts, build.gradle.kts, gradle.properties   the version of every artifact is gradle.properties' version
gradle/libs.versions.toml     every dependency version, only here (eolent-kernel: the kernel release this builds on)
build-logic/                  the shared Gradle plugins (explicit API, warnings as errors, ktlint, detekt, publication)
invoicing/eolent-invoicing-domain, -contracts, -application, -infrastructure, -api, eolent-invoicing   the module's layers and its artifact; -pdf is the optional PDF, -load the writers of a load program
```

Layer rules (checked by `ArchitectureTest`): the domain and the contracts import no framework; the application layer imports no Spring, JPA, JDBC or web type (Jackson trees are allowed there on purpose: the kernel's audit change sets are computed from them); the infrastructure layer does not use the api layer; projects depend only inwards.

## Discounts, terms, instalments, sources and the list (PRD DC, CL, IP, O, L)

- Every write goes through `InvoicingUnitOfWork`, so that a transient database failure is `503 Eolent.Unavailable` (PRD S3) and a lost uniqueness race without a rule of its own is `409 Invoicing.Request.Conflict` (X4). `SourcedInvoiceService` never commits: the caller's unit of work does.
- What the list filters say (`JpaInvoiceStore`) is what `Invoice.isUnpaid`, `isOverdue` and `outstanding` say: change both together.
- The document discount is per rate (`InvoiceCalculator`); on credit notes it is rounded on everything credited by line so far (`CreditNoteCalculator`), which is what makes parts add up.
- Sending by e-mail (PD3 to PD5) is not built; CI allows exactly these requirements to have no test.

## Loading an old system (PRD G1 to G11, hub `spec/load.md`)

`eolent-invoicing-load` is for a load program only: it declares the writers (`InvoicingLoadConfiguration`, next to `PartiesLoadConfiguration`) and the sum checks. What a row may say and which rules it may break is in `InvoicingMasterLoading` and `InvoicingLoading` (application). A unit of work cannot run inside another, so a loading operation holds one unit and writes through `MigrationService.writeInvoice` and `writeCreditNote`, never through the port. Old figures are never recalculated; a new rule of a create is either marked or refused here, and named in `INVOICE_MARKS` and the other lists.

## A draft saved whole (PRD I16, I17)

`WholeLines` saves the lines of a draft through the same line rules as the operations on one line (`InvoiceDrafts.line`, `InvoiceDrafts.change`); `DraftPreviews` computes unsaved input. **A change of how a line is priced or totalled goes into both**, and `LinesHttpTest` compares the preview with what the save stores. The lines are not a `linesOf` entity of the hub's lines contract: the operations on one line stay, so only its rules for saving and preview apply.

## The PDF (PRD PD1, PD2)

`InvoicePdfContent` (api) says what a PDF holds, `InvoicePrint` what the page holds: a fact added to one is added to the other, and `PdfParityTest` fails otherwise. `eolent-invoicing-pdf` only lays out a `PrintedDocument` of the contracts; it is optional, and no other artifact depends on it (`ArchitectureTest`). It shapes nothing and uses no font but its own and the deployment's. A new version of PDFBox means reading the notices of its jars again (`invoicing/eolent-invoicing-pdf/THIRD-PARTY-NOTICES.md`, hub ADR 0005).

## Issued documents (PRD IS1 to IS6, hub ADR 0057)

The `snapshot` of a confirmed document holds everything it is printed with (`DocumentCopies`); print, PDF, e-mail and responses read it and never today's records. A new fact on the page goes into the snapshot first. `snapshot.layout` names the print layout: `LayoutGoldenTest` holds layout 1, and a change of what the page shows is a new layout version beside the old one, not an edit of the golden file. The stored PDF (`IssuedFiles`, owner `Invoicing.IssuedFile`, table `invoicing_issued_file`) is written after the confirmation has committed and never replaced; no endpoint may expose its owner. The upgrade (`IssuedDocumentService`) only adds what is missing.

## Credit notes (PRD CN1 to CN12, hub ADR 0042)

A credit note is a row of the invoice table (`Invoice.documentType`), with `correctsInvoiceId`, a `reason` and lines that may name a line of the invoice (`correctsLineId`). It has its own service (`CreditNoteService`), controller, permissions, events, number series and lookup (`CreditNoteLookup`). The arithmetic (limits, the rounding remainder, signs) is all in `CreditNoteCalculator`, which is pure.

- `InvoiceStore.find` (without a type), the list and the invoice lookups see invoices only. Keep it so: no invoice operation returns or changes a credit note, and a credit note publishes no `invoicing.invoice.*` event.
- Confirming reads the invoice **before** the confirmed credit notes and writes its credited totals in the same transaction: the invoice's row version and the serializable transaction stop two confirmations from passing the limit together. A change of that order breaks it.
- A credit note reads nothing anew: no company, price, tax rate or conversion rate.
- Every amount and quantity of a credit note is a signed difference; only a request gives the quantity with the invoice line's sign and a by-rate amount as positive.
- MySQL 9.7 does not look for the parent of a new row in a composite foreign key of a table to itself, so such a key has a second one on the id alone (`V3__credit_notes.sql`).

## Versions

- One version for every artifact (`version` in `gradle.properties`), and the `version` of the module manifest equals it (`checkManifestVersions`).
- While the major version is `0`, a version of Invoicing supports one kernel minor and one Parties minor: `0.2.x` needs a `0.2` kernel and a `0.2` Parties.
- **Releases are the maintainers' decision.** Do not create tags, run the release workflow or publish anything.

## Rules

1. Warnings are errors. Do not suppress an analyzer to make the build pass; fix the code.
2. A new dependency must be permissive (hub ADR 0005); add its version to `gradle/libs.versions.toml` only; `./gradlew checkLicense` checks it.
3. Sign off every commit (`git commit -s`); the DCO check rejects unsigned commits.
4. Never commit secrets, credentials, tokens or personal data. Sample data uses invented names and the domains `example.com`, `*.example` and `*.test`.
5. Keep pull requests small and tied to one plan item.
6. Every test of a PRD requirement says so with `@Trait("requirement", "I3")`; CI fails on a requirement id the PRD does not have, and on a requirement without a test once the module is complete (`docs/contract.md`, check 2).
7. This repository is public. A file, test or commit message names no customer, employer, internal project or private repository, and holds no path of a machine.
8. Before you build a new feature, check the hub's [list of planned commercial add-ons](https://github.com/eolent/eolent/blob/main/docs/free-and-commercial.md#planned-commercial-add-ons). A feature on it is not added to the open-source repositories; tell the person you work for instead (hub [ADR 0028](https://github.com/eolent/eolent/blob/main/docs/adr/0028-commercial-features-and-contributions.md)).

## Import

`CatalogImports` (the api module) says what a row of an imported product or price is (hub `spec/import.md`); the kernel does the rest. A row goes through the create use case of `CatalogService`, so a new rule of a create holds for imports without a change there. A check that needs no data also runs for a skipped row (`CatalogImportRows`): a new one is added there too. The keys that skip are the SKU of a product and the list, product and currency of a price. A create that gets an effect outside the unit of work (a message, a file, a call, a gap-free number) may not stay importable.

## Checks before proposing a change

```bash
./gradlew build                          # tests run on PostgreSQL 18 (Docker)
./gradlew test -Peolent.db=mysql:9.7     # the same tests on MySQL
./gradlew checkLicense
```
