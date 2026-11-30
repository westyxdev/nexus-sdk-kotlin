import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
    `maven-publish`
    signing
    `java-library`
}

group = "dev.westyx.nexus"
version = System.getenv("RELEASE_VERSION")?.trimStart('v') ?: "0.0.0-local"

dependencies {
    // The plugin's public surface exposes both the SDK's client type and Ktor
    // server types (Application, ApplicationPlugin), so both are `api`.
    api(project(":"))
    api(libs.ktor.server.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)

    constraints {
        testImplementation(libs.apache.httpcore5) {
            because("CVE-2026-54399 fixed in 5.4.3")
        }
        testImplementation(libs.apache.httpcore5.h2) {
            because("CVE-2026-54428 fixed in 5.4.3")
        }
        testImplementation(libs.apache.httpclient5) {
            because("CVE-2026-64607 fixed in 5.6.3")
        }
    }

    detektPlugins(libs.detekt.formatting)
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
    // The ABI is a reviewable, checked-in file: a source-compatible change that
    // breaks the binary interface shows up as a diff instead of shipping silently.
    // The block's presence enables validation; there is no `enabled` flag.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {}
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
    withJavadocJar()
}

detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    basePath = rootDir.absolutePath
}

// detekt 1.23.8 - the latest stable release; 2.x is still alpha - embeds the
// Kotlin 2.0.21 compiler, which has no JvmTarget for JDK 23 or later, and derives
// that target from the JVM running Gradle rather than from the task's `jvmTarget`
// property. Analysis therefore aborts outright on a newer JDK, and there is no
// build-script setting that avoids it.
//
// detekt is a static check, so running it once on a supported JVM is enough: CI
// runs `lint:detekt` on JDK 17 and fails the pipeline on any finding. Locally it
// is skipped, loudly, on a JVM the tool cannot handle - so `./gradlew build` works
// on every JDK the SDK supports.
val detektSupportedJvm = JavaVersion.current() <= JavaVersion.VERSION_22
tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    onlyIf("detekt 1.23.8 cannot analyse sources on JDK 23+ (its bundled Kotlin compiler has no such target)") {
        detektSupportedJvm
    }
}

dependencyLocking {
    lockAllConfigurations()
}

// The POM declares MIT, so the licence travels inside the artifact rather than
// only living in the repository.
tasks.withType<Jar>().configureEach {
    metaInf {
        from(rootProject.file("LICENSE"))
    }
}

// Keep the local artifact name the same as the published coordinate; the Gradle
// project name would otherwise leak into build/libs and confuse a manual check.
base {
    archivesName.set("nexus-ktor-plugin")
}

tasks.test {
    useJUnitPlatform()
    // A JVM cannot set its own environment; NexusPluginTest reads this through the real System.getenv.
    environment("WESTYX_SERVICE_ENDPOINT", "https://from-env.westyx.dev/")
    testLogging {
        events("passed", "skipped", "failed")
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "dev.westyx.nexus"
            artifactId = "nexus-ktor-plugin"
            version = project.version.toString()
            from(components["java"])
            pom {
                name.set("Westyx Nexus Ktor Plugin")
                description.set("Ktor server plugin that installs a Westyx Nexus client with the application lifecycle.")
                url.set("https://github.com/westyxdev/nexus-sdk-kotlin")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        name.set("Westyx")
                        organization.set("Westyx")
                        organizationUrl.set("https://westyx.dev")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/westyxdev/nexus-sdk-kotlin.git")
                    developerConnection.set("scm:git:https://github.com/westyxdev/nexus-sdk-kotlin.git")
                    url.set("https://github.com/westyxdev/nexus-sdk-kotlin")
                }
            }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(rootProject.layout.buildDirectory.dir("staging-deploy"))
        }
    }
}

signing {
    val signingKey = System.getenv("GPG_PRIVATE_KEY")
    isRequired = !signingKey.isNullOrBlank()
    if (!signingKey.isNullOrBlank()) {
        useInMemoryPgpKeys(signingKey, System.getenv("GPG_PASSPHRASE") ?: "")
        sign(publishing.publications["maven"])
    }
}
