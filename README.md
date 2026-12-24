# eolent-invoicing-kotlin

The **Invoicing** add-on module of [Eolent](https://github.com/eolent/eolent) for Kotlin and Spring Boot, on PostgreSQL and MySQL: sales invoices with sellers, bank accounts and number series, tax rates and VAT per rate, gap-free document numbers from the platform's sequence, a frozen snapshot of the parties on a confirmed invoice, a catalog with price lists, a printable page, and a migration path for invoices from an older system.

It is the Kotlin implementation of the specification in the hub (PRD `docs/prd/invoicing.md`, ERD `docs/erd/invoicing.md`, [ADR 0013](https://github.com/eolent/eolent/blob/main/docs/adr/0013-add-on-modules.md)), next to [eolent-invoicing-dotnet](https://github.com/eolent/eolent-invoicing-dotnet) and eolent-invoicing-react. It has the same manifest, operations and permissions as the .NET module and serves the same OpenAPI contract; [`docs/contract.md`](docs/contract.md) says how that is proved. It uses Parties only through `eolent-parties-contracts` (hub ADR 0009), from [eolent-parties-kotlin](https://github.com/eolent/eolent-parties-kotlin).

It builds on the released artifacts of [eolent-kotlin](https://github.com/eolent/eolent-kotlin) (Maven Central, group `com.eolentislabs.eolent`); the kernel is not here.

## Status

Alpha, in development. Nothing is released or published yet. The plan is K1 of `KOTLIN-ADDONS-PLAN.md` in the strategy repository.

## Build

JDK 25 and Docker (the data tests start PostgreSQL and MySQL with Testcontainers).

```bash
./gradlew build                     # compile (warnings are errors), ktlint, detekt, tests on PostgreSQL 18
./gradlew test -Peolent.db=mysql:9.7
```

Licence: Apache-2.0.
