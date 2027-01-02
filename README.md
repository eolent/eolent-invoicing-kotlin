# eolent-invoicing-kotlin

The **Invoicing** add-on module of [Eolent](https://github.com/eolent/eolent) for Kotlin and Spring Boot, on PostgreSQL and MySQL: sales invoices with sellers, bank accounts and number series, tax rates and VAT per rate, gap-free document numbers from the platform's sequence, a confirmed document that keeps its own copy of what it was issued with, credit notes that never take back more than was invoiced, discounts, payment in instalments, unpaid and overdue views, a customer's payment term and credit limit, draft invoices for records of other modules, a catalog with price lists, a printable page, a PDF made by the server, sending by e-mail, and a migration path for invoices from an older system.

It is the Kotlin implementation of the specification in the hub (PRD `docs/prd/invoicing.md`, ERD `docs/erd/invoicing.md`, [ADR 0013](https://github.com/eolent/eolent/blob/main/docs/adr/0013-add-on-modules.md)), next to [eolent-invoicing-dotnet](https://github.com/eolent/eolent-invoicing-dotnet) and eolent-invoicing-react. It has the same manifest, operations and permissions as the .NET module and serves the same OpenAPI contract; [`docs/contract.md`](docs/contract.md) says how that is proved. It uses Parties only through `eolent-parties-contracts` (hub ADR 0009), from [eolent-parties-kotlin](https://github.com/eolent/eolent-parties-kotlin).

It builds on the released artifacts of [eolent-kotlin](https://github.com/eolent/eolent-kotlin) (Maven Central, group `com.eolentislabs.eolent`); the kernel is not here.

## Using it

Add `com.eolentislabs.eolent:eolent-invoicing` (the artifact of `invoicing/eolent-invoicing`; `0.2.0-alpha.15` was the first release) **and** `com.eolentislabs.eolent:eolent-parties` to the host. Invoicing depends only on `eolent-parties-contracts`, so the Parties module itself is the host's to add, as in the hub catalog (`dependencies`). The auto-configuration is `com.eolentislabs.eolent.invoicing.api.InvoicingAutoConfiguration`.

Settings, in Spring's names. The hub catalog lists the setting names once, in the .NET spelling:

| Catalog name | Kotlin property | Meaning |
|---|---|---|
| `Invoicing:PublicBaseUrl` | `eolent.invoicing.public-base-url` | Origin of the print link behind a proxy; the request's own origin when empty. |
| (none, off by default) | `eolent.invoicing.accepts-payment-state` | Lets the Payments module set the payment state of invoices (PRD K3). |
| (none, off by default) | `eolent.invoicing.accepts-sourced-invoices` | Lets other modules of the host create draft invoices for their records (PRD O3). |
| (none, 500 by default) | `eolent.invoicing.max-lines` | The most lines of a draft saved whole or previewed (PRD I16), up to 2,000. |

## PDF of invoices and credit notes

`GET /api/v1/invoices/{invoiceId}/pdf` and `GET /api/v1/credit-notes/{creditNoteId}/pdf` answer a PDF made by the server, with what the print page shows, in the same language. It needs the optional artifact `com.eolentislabs.eolent:eolent-invoicing-pdf`. That artifact **requires the files module** and brings it (`com.eolentislabs.eolent:eolent-files`), because the PDF of a confirmed document is stored: say where it keeps the files (`eolent.files.folder` or `eolent.files.s3.bucket`), or the application does not start. The files module needs no audit module here. Without the PDF artifact the operations answer `409 Invoicing.Pdf.NotAvailable` and the files module is not needed.

- **Fonts.** Noto Sans (Latin, Greek, Cyrillic) is in the artifact and embedded as a subset. A document with a character that no font has is refused (`409 Invoicing.Pdf.CharacterNotSupported`, naming the code point). For other characters, for example Japanese or Chinese, list font files in `eolent.invoicing.pdf.font-files`; they are used in this order, and a relative path is taken from the working directory. They are TrueType fonts with TrueType outlines (`.ttf`): an OpenType font with PostScript outlines (most `.otf`), a collection (`.ttc`) and a font that does not permit embedding and subsetting stop the start of the application.
- **No text shaping.** Right-to-left scripts and scripts whose letters change their form or order (for example Arabic, Hebrew, the Indic scripts, Thai) are refused like a missing character, also with a font that has them. No ligatures are used.
- **Notices.** `THIRD-PARTY-NOTICES.md`, also in `META-INF` of the jar, credits what you redistribute with it, the parts inside Apache PDFBox included.

## Issued documents keep their own copy

Hub [ADR 0057](https://github.com/eolent/eolent/blob/main/docs/adr/0057-issued-documents-keep-their-own-copy.md). Confirming an invoice or a credit note writes into its `snapshot` everything the document is printed with: the parties and the bank account, the language, the print layout, the currency decimals, the accounting currency, the corrected document's number, and for every line the product code and name, the unit and the name of the tax rate. The responses show it; print, PDF and e-mail never read today's records.

- **The stored PDF.** With the PDF artifact the file is made right after the confirmation, stored in the files module and never replaced; download and send give these bytes, and `invoicing_issued_file` keeps their SHA-256. If it cannot be stored, the confirmation stands, the error is logged and the first download or send stores it. No endpoint of the files module shows it.
- **Loaded documents.** A loaded invoice gets its bank account from the load (`bankName`, `bankIban`, `bankSwift`, `bankAccountNumber`), never from today's seller. If the files of the invoice hold exactly one PDF, or one named as the download would be, that file is the issued one.
- **Documents confirmed before.** `POST /api/v1/issued-documents/actions/complete` (permission `Invoicing.IssuedDocuments.Complete`) adds what their snapshot lacks, from today's records, marks them `completedLater`, and with the PDF artifact stores the missing files. It takes at most 100 documents a call: call it until `remaining` is 0, or until `completed` is 0 (the log says why those left fail). A value that is there is never changed.

## Sending by e-mail

`POST /api/v1/invoices/{invoiceId}/actions/send` and `POST /api/v1/credit-notes/{creditNoteId}/actions/send` e-mail a confirmed document with its PDF. They need the **mail module** (`com.eolentislabs.eolent:eolent-mail`, optional) and the PDF artifact above; without one the answer is `409 Invoicing.Send.NotAvailable` or `409 Invoicing.Pdf.NotAvailable`.

Set the mail module up as its guide says (the relay `Mail.Smtp.*` and `Mail.Sender.Address`). The tables of both modules are made by their own migrations.

- **The request** needs an `Idempotency-Key` header. The body is optional: `recipients` (one to ten addresses; without it the customer's invoicing e-mail) and `message` (at most 2000 characters, put before the standard text). The answer is `202` with the trace.
- **The e-mail** has a subject and a standard text in the print language of the document (today English and Czech, as for print), replies go to the general e-mail of the seller's company as it was at confirmation, and the sender is the one of the mail settings.
- **Traces.** `GET .../sends` shows when, by whom, to whom, the SHA-256 of the attached file and the status `queued`, `sent` (the relay accepted it, which is not proof of delivery) or `failed` with the reason. Whoever may read the document sees the recipients too (PRD PD4): the trace answers the question to whom it went. Only finding and removing addresses across documents needs a permission of its own.
- **Addresses.** Erasing the customer in Parties removes them from the traces of its documents. For an address of another person: `GET /api/v1/invoice-sends?filter[recipient]=` and `POST /api/v1/invoice-sends/{sendId}/actions/forget-recipients` (`Invoicing.Invoices.ForgetRecipients`). Neither removes a message that the mail module still holds to send, nor the stored answer of an `Idempotency-Key`, which lives 24 hours. The address for answers (`replyTo`) stays: it is the seller's own, and the confirmed document keeps it as well.
- **Permissions** to grant: `Invoicing.Invoices.Send`, `Invoicing.CreditNotes.Send` and `Invoicing.Invoices.ForgetRecipients`. Whoever may send chooses the recipients: any address, also their own, so the permission lets a person read the documents too. Grant it as you grant reading.

## Loading an old system

For a load program (hub [`spec/load.md`](https://github.com/eolent/eolent/blob/main/spec/load.md)), never for a web application: add `com.eolentislabs.eolent:eolent-invoicing-load` and `eolent-parties-load`, and give the program `PartiesLoadConfiguration` and `InvoicingLoadConfiguration`. One run holds both modules: companies first, then sellers, tax rates, units, products, invoices and credit notes, in the order of the mapping's references. The sums of invoices and credit notes by seller, year and currency are compared when the program declares `InvoicingLoadChecks` as beans.

## Status

Alpha, in development. Nothing is released or published yet. The plan is K1 of `KOTLIN-ADDONS-PLAN.md` in the strategy repository.

## Build

JDK 25 and Docker (the data tests start PostgreSQL and MySQL with Testcontainers).

```bash
./gradlew build                     # compile (warnings are errors), ktlint, detekt, tests on PostgreSQL 18
./gradlew test -Peolent.db=mysql:9.7
```

Licence: Apache-2.0.
