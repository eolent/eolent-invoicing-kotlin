plugins { id("eolent.kotlin-library") }

description = "Eolent Invoicing module, HTTP API: the operations, the module's manifest and messages."

dependencies {
    api(project(":invoicing:eolent-invoicing-infrastructure"))
    api(libs.eolent.kernel.web)
    // The names of the boolean properties that start with "is" (isPrimary, isErased, ...) in the JSON the API speaks.
    api("com.fasterxml.jackson.core:jackson-annotations")
    compileOnly("jakarta.servlet:jakarta.servlet-api")
}

dependencies {
    testImplementation(libs.eolent.kernel.data.postgresql)
    testImplementation(libs.eolent.kernel.data.mysql)
    testImplementation(libs.eolent.parties)
    testImplementation(libs.eolent.tenants)
    testImplementation(libs.eolent.identity)
    testImplementation(libs.eolent.audit)
    testImplementation(libs.eolent.localization)
    // The mail module, as an application adds it.
    testImplementation(libs.eolent.mail)
    // The files module, which the optional PDF requires (PRD IS3).
    testImplementation(libs.eolent.files)
    // The optional PDF, as an application adds it; its tests read the files back with PDFBox.
    testImplementation(project(":invoicing:eolent-invoicing-pdf"))
    testImplementation(libs.pdfbox)
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testImplementation(libs.json.schema.validator)
    // GPLv2 with the Universal FOSS Exception: test scope only (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
