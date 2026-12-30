plugins { id("eolent.kotlin-library") }

description =
    "Eolent Invoicing module, the PDF of invoices and credit notes, with Apache PDFBox and Noto Sans. Optional: an " +
    "application without it has no PDF. It brings the files module, which stores the PDFs."

dependencies {
    api(project(":invoicing:eolent-invoicing-contracts"))
    api("org.springframework.boot:spring-boot-autoconfigure")
    // The PDF of an issued document is stored (PRD IS3): the artifact requires the files module and brings it.
    api(libs.eolent.files)
    implementation(libs.pdfbox)
}

// The notices travel in the jar, next to the fonts they are about.
tasks.jar { from("THIRD-PARTY-NOTICES.md") { into("META-INF") } }
