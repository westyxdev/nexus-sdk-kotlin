rootProject.name = "nexus-kotlin-sdk"

// Repositories are declared once for the whole build. Sub-projects depend on the
// root project directly, so none of them needs a package-registry repository of
// its own.
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

include(":openfeature")
project(":openfeature").projectDir = file("openfeature")

include(":ktor-plugin")
project(":ktor-plugin").projectDir = file("ktor-plugin")
