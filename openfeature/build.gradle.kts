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
    // The provider wraps a NexusClient and takes one in its constructor, so the
    // SDK is part of this artifact's own public API - and it is a real runtime
    // dependency: declaring it `compileOnly` produced a POM with no dependency
    // on the SDK at all, so adding only the provider resolved without the class
    // it delegates to.
    api(project(":"))
    api(libs.openfeature.sdk)

    testImplementation(kotlin("test"))
    testImplementation(libs.mockk)
    testRuntimeOnly(libs.slf4j.simple)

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
    archivesName.set("nexus-kotlin-openfeature")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "dev.westyx.nexus"
            artifactId = "nexus-kotlin-openfeature"
            version = project.version.toString()
            from(components["java"])
            pom {
                name.set("Westyx Nexus OpenFeature Kotlin Provider")
                description.set("OpenFeature provider for the Westyx Nexus Kotlin SDK.")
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
