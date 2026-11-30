# Nexus Kotlin SDK

This is one of the Westyx Nexus SDKs - eight backend SDKs (Go, .NET, Node.js, Python, Spring Boot, Kotlin, PHP, Rust) and three browser SDKs (Angular, React, Vue) sharing one wire contract against the Nexus API. Two invariants apply everywhere: `is_public` was removed from the sync contract (2026-05-25) - a public (`wxp_`) key receives all configs and flags with no per-item visibility filter, and a secret operation is refused by key type/service kind instead; and every release is **tag-driven** - a pushed `vX.Y.Z` git tag on a commit reachable from `origin/main` triggers the publish pipeline, a `main` commit alone releases nothing. This file covers only this repository's own identity, build, test and release commands.

## Identity
- Group `dev.westyx.nexus` (Maven Central), three published artifacts:
  - `nexus-kotlin-sdk` - the client. Coroutines-first on Ktor; cache reads are synchronous.
  - `nexus-kotlin-openfeature` (`openfeature/`) - the OpenFeature provider; wraps an existing client.
  - `nexus-ktor-plugin` (`ktor-plugin/`) - a Ktor server plugin tying the client to the application lifecycle.
- Minimum JVM 17 (`jvmTarget` 17), built with the Kotlin plugin from `gradle/libs.versions.toml`.
- **No HTTP engine is bundled.** `ktor-client-core` only; the consumer supplies an engine, or passes one to `NexusClient.create(engine = ...)`. CI asserts this against the generated POM.
- **Every dependency version lives in `gradle/libs.versions.toml`** - never inline a version in a build file.
- `explicitApi()` and `allWarningsAsErrors` are on. Anything public is a deliberate contract.

## Build / test
- Build: `./gradlew build` (compile + test + detekt)
- Test: `./gradlew test :openfeature:test :ktor-plugin:test`
- Static analysis: `./gradlew detekt` - detekt + `detekt-formatting` (ktlint), over main **and** test sources, zero findings required.
  - detekt 1.23.8 embeds Kotlin 2.0.21 and cannot analyse on **JDK 23+**; the task is skipped (visibly) there. CI runs it on JDK 17, where it is a hard gate. Do not "fix" this by upgrading to detekt 2.x while that is still alpha.
- After any dependency version change: `./gradlew resolveAndLockAll --write-locks`, and commit the three `gradle.lockfile`s. A stale lockfile fails the build. The lockfiles are also what lets `trivy fs` see this project's dependencies.
- CI runs the tests on JDK **17, 21 and 25** - the whole advertised range. Locally, if a JDK is missing, download it to `/tmp/` and use it from there (see hub); the Gradle wrapper handles Gradle itself.

## Release
Tag-driven. Push a semver tag `vX.Y.Z` on a commit reachable from `origin/main`; CI publishes with the version taken from the tag (`RELEASE_VERSION`). Committing to `main` does not release. No tag = no release - and wait for the `main` pipeline to pass before tagging.

All three artifacts are signed with GPG and uploaded as a single atomic bundle to Maven Central via the Sonatype Central Portal Publisher API.

A pushed tag is necessary but not sufficient: confirm all three artifacts are actually present on **Maven Central** before treating the release as done.

## Docs to update on release
- This repo's own README + CHANGELOG
- This SDK's wiki - a separate git repository (`kotlin.wiki`)
- This SDK's page in the `public-documentation` repository's `sdks/kotlin` directory, sibling to this repo, plus the Kotlin row in that same repository's cross-SDK matrix (`sdks/overview.mdx`)
