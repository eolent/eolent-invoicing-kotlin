plugins { id("eolent.kotlin-library") }

description = "Eolent Invoicing module, application layer: the use cases and the store ports."

dependencies {
    api(project(":invoicing:eolent-invoicing-domain"))
    api(project(":invoicing:eolent-invoicing-contracts"))
    api(libs.eolent.kernel)
    // Parties is used only through its contracts (hub ADR 0009).
    api(libs.eolent.parties.contracts)
    // The stored PDF of documents (PRD IS3): the files module is used only through its contracts; the application adds it.
    api(libs.eolent.files.contracts)
}
