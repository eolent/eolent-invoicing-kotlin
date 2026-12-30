plugins { id("eolent.kotlin-library") }

description = "Eolent Invoicing module, infrastructure: the tables (PostgreSQL and MySQL) and the stores."

dependencies {
    api(project(":invoicing:eolent-invoicing-application"))
    api(libs.eolent.kernel.data)
}

dependencies {
    testImplementation(libs.eolent.kernel.data.postgresql)
    testImplementation(libs.eolent.kernel.data.mysql)
    // The queue of the mail module, without its wiring: a send is tested with the message in the same database.
    testImplementation(libs.eolent.mail.infrastructure)
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    // GPLv2 with the Universal FOSS Exception: test scope only, never in a published artifact (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    // One database per run, like the kernel's data contracts: -Peolent.db=postgres:18 (or mysql:9.7, ...).
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
