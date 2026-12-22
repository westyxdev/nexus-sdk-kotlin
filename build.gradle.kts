import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
    `maven-publish`
    signing
    `java-library`
}

group = "dev.westyx.nexus"
version = System.getenv("RELEASE_VERSION")?.trimStart('v') ?: "0.0.0-local"

dependencies {
    // ── api: types that appear in the SDK's own public signatures ─────────────
    // A consumer writes against these, so they must be compilable against - not
    // merely present at runtime, which is all `implementation` would give them.
    //
    //   ktor-client-core            HttpClientEngine (NexusClient.create parameter)
    //   kotlinx-coroutines-core     StateFlow (NexusClient.streamStatus)
    //   kotlinx-serialization-json  JsonElement (NexusClient.getJson return type)
    //   slf4j-api                   Logger (NexusConfig.logger)
    api(libs.ktor.client.core)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.slf4j.api)

    // ── implementation: internal machinery, invisible to consumers ────────────
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // No HTTP engine is declared as an api/implementation dependency here. The
    // engine is the application's choice: pass one to NexusClient.create(engine = ...),
    // or put exactly one Ktor engine artifact on the classpath and the SDK resolves
    // it. OkHttp and Java are compileOnly so closed-network proxy/CA wiring compiles
    // cleanly without forcing an engine onto consumers.
    compileOnly(libs.ktor.client.okhttp)
    compileOnly(libs.ktor.client.java)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.okhttp)
    testImplementation(libs.ktor.client.java)

    // Optional: only present on the consumer classpath when they use aws_iam.
    // AwsIamProvider surfaces an actionable NexusWifNotConfiguredException naming
    // these coordinates when the classes are absent at runtime.
    compileOnly(libs.awssdk.auth)
    compileOnly(libs.awssdk.regions)
    compileOnly(libs.awssdk.http.client.spi)
    compileOnly(libs.awssdk.imds)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testRuntimeOnly(libs.slf4j.simple)
    // The aws_iam tests exercise the real AWS v2 signer, so the SDK is on the
    // test classpath (mirrors a consumer who opted in to aws_iam).
    testImplementation(libs.awssdk.auth)
    testImplementation(libs.awssdk.regions)
    testImplementation(libs.awssdk.http.client.spi)
    testImplementation(libs.awssdk.imds)

    detektPlugins(libs.detekt.formatting)
}

kotlin {
    // The public API is a published contract: every exported declaration carries
    // an explicit visibility modifier and an explicit return type, so nothing
    // leaks into the ABI by omission.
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

// Dependency locking makes the resolved graph an explicit, reviewable file
// (gradle.lockfile) instead of whatever the repository served today. It is also
// what lets `trivy fs .` see this project's dependencies at all - without a
// lockfile there is nothing for an advisory scanner to read.
// Refresh after a version bump with: ./gradlew resolveAndLockAll --write-locks
dependencyLocking {
    lockAllConfigurations()
}

// Keep the Kotlin ABI plugin's Bouncy Castle dependency off vulnerable 1.84
// (CVE-2026-8763, CVE-2026-13506). Build-time only; never enters any POM.
allprojects {
    configurations.configureEach {
        resolutionStrategy.force("org.bouncycastle:bcprov-jdk18on:1.85")
    }
}

// Embed the build version in a classpath resource so X-Nexus-SDK reports the
// published release version automatically in both tests and packaged JARs.
val generateSdkVersionResource by tasks.registering {
    val sdkVersion = project.version.toString()
    val outputDir = layout.buildDirectory.dir("generated/resources/sdk-version")
    inputs.property("version", sdkVersion)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().file("dev/westyx/nexus/sdk-version.properties").asFile
        file.parentFile.mkdirs()
        file.writeText("version=$sdkVersion\n")
    }
}

sourceSets.main {
    resources.srcDir(generateSdkVersionResource)
}

// The POM declares MIT, so the licence travels inside the artifact rather than
// only living in the repository.
tasks.withType<Jar>().configureEach {
    metaInf {
        from(rootProject.file("LICENSE"))
    }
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
            artifactId = "nexus-kotlin-sdk"
            version = project.version.toString()
            from(components["java"])
            pom {
                name.set("Westyx Nexus Kotlin SDK")
                description.set("Official Kotlin/JVM SDK for the Westyx Nexus secrets, configs, and feature flags platform.")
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

// Resolves every lockable configuration in every project so `--write-locks`
// regenerates all lockfiles in a single invocation.
tasks.register("resolveAndLockAll") {
    description = "Resolves all locked configurations so --write-locks can rewrite every gradle.lockfile."
    notCompatibleWithConfigurationCache("Resolves configurations at execution time by design.")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) {
            "Run with --write-locks: ./gradlew resolveAndLockAll --write-locks"
        }
    }
    doLast {
        allprojects.forEach { p ->
            p.configurations.filter { it.isCanBeResolved }.forEach { runCatching { it.resolve() } }
        }
    }
}
