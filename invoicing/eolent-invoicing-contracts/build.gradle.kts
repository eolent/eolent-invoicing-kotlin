plugins { id("eolent.kotlin-library") }

description =
    "Eolent Invoicing module, contracts: what other modules may use (invoice and seller lookups, the payment state write, drafts for another module's records, the migration port)."

dependencies {
    // The outbox of the caller's unit of work (SourcedInvoices).
    api(libs.eolent.kernel)
}
