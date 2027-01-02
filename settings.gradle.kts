pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
        // The nightly build against the kernel's main: the kernel built from a checkout, published to a folder
        // (-Peolent.repository=<folder>); only a project that names the folder looks there.
        providers.gradleProperty("eolent.repository").orNull?.let { maven { url = uri(it) } }
    }
}

rootProject.name = "eolent-invoicing-kotlin"

include(":invoicing:eolent-invoicing-domain")
include(":invoicing:eolent-invoicing-contracts")
include(":invoicing:eolent-invoicing-application")
include(":invoicing:eolent-invoicing-infrastructure")
include(":invoicing:eolent-invoicing-api")
include(":invoicing:eolent-invoicing-pdf")
include(":invoicing:eolent-invoicing-load")
include(":invoicing:eolent-invoicing")
