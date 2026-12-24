plugins { id("eolent.kotlin-library") }

description = "Eolent Invoicing module: sales invoices, sellers, number series, the catalog and VAT. The artifact an application installs."

dependencies { api(project(":invoicing:eolent-invoicing-api")) }
