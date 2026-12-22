# nexus-kotlin-sdk

Official Kotlin/JVM SDK for the [Westyx Nexus](https://westyx.dev) secrets, configs, and feature
flags platform. Reads are served from an in-memory cache, so `getString` / `getFlag` / `getSecret`
answer without a network call; a background refresh and a live stream keep the cache current within
milliseconds of a change. A Ktor server plugin and an OpenFeature provider ship alongside.

**Documentation: [docs.westyx.dev/sdks/kotlin](https://docs.westyx.dev/sdks/kotlin)** - start with
[Installation](https://docs.westyx.dev/sdks/kotlin/installation).

## Artifacts

| Artifact | For |
|---|---|
| `dev.westyx.nexus:nexus-kotlin-sdk` | `NexusClient`, Workload Identity Federation |
| `dev.westyx.nexus:nexus-kotlin-openfeature` | The OpenFeature provider (`dev.westyx.nexus.openfeature.NexusProvider`) |
| `dev.westyx.nexus:nexus-ktor-plugin` | The Ktor server plugin (`install(Nexus) { … }`) |

The three release together and share one version number. JVM 17 or newer; every release is tested
on JDK 17, 21 and 25. Latest release: **v0.21.1** - see the
[version history](https://docs.westyx.dev/sdks/kotlin/version-history).

## Install

The artifacts are published on Maven Central. The SDK bundles no HTTP engine, so add one:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("dev.westyx.nexus:nexus-kotlin-sdk:0.21.1")
    implementation("io.ktor:ktor-client-cio:3.5.1")
}
```

## Quick start

```kotlin
val nexus = NexusClient.create(NexusConfig(
    baseUrl = "https://blue-ocean-a5rx7.westyx.dev",
    apiKey  = System.getenv("NEXUS_API_KEY"),
))
nexus.connectStream()

val dbUrl    = nexus.getString("database.url", "")
val newFlow  = nexus.getFlag("checkout.v2")
val password = nexus.getSecret("DB_PASSWORD")
```

`create` is a suspend function that performs the first sync; `close()` (or `use { }`) stops the
stream, releases the HTTP clients and removes the file-type secrets on disk.

## Closed-network proxy & custom Root CA (`wxnet`)

Self-hosted deployments behind `wxnet-sidecar` or an internal Root CA are configured via
`NexusConfig` (and `NexusPluginConfig`) or environment variables (`explicit config > env var`):

| Env var | Field | Default | Notes |
|---|---|---|---|
| `WESTYX_CLOSED_NETWORK` | `closedNetwork: Boolean?` | `false` | Routes Nexus calls via `http://127.0.0.1:<proxyPort>` when `proxyUrl` is unset. Explicit `false` overrides env vars. |
| `WESTYX_PROXY_PORT` | `proxyPort: Int?` | `24790` | Port `1..65535`; validated even when proxy mode is disabled. |
| `WESTYX_PROXY_URL` | `proxyUrl: String?` | unset | Explicit `http://` proxy URL (no userinfo, query, fragment, or path other than `/`). Implicitly enables proxy mode. |
| `WESTYX_CA_CERT` | `caCertFile: String?` | unset | PEM X.509 bundle augmenting the default JVM root store (usable standalone without a proxy). |

**Engine requirement:** Ktor 3.5.1 CIO supports TLS 1.2 only and fails closed with
`NexusConfigException` when closed-network mode or `caCertFile` is active. Add
`io.ktor:ktor-client-okhttp:3.5.1` or `io.ktor:ktor-client-java:3.5.1` instead of
`ktor-client-cio`. Passing a pre-built `engine` alongside active proxy or `caCertFile` settings
also fails closed with `NexusConfigException`. Cloud metadata/IMDS and Azure Entra token calls
remain isolated from the Nexus proxy and custom CA.

## Development

```bash
./gradlew build                      # compile, test, detekt
./gradlew test                       # tests only
./gradlew detekt                     # static analysis (main and test sources)
./gradlew updateKotlinAbi            # after a public API change, then commit api/
./gradlew resolveAndLockAll --write-locks   # after a dependency version bump
```

Requires a JDK 17 or newer. The Gradle wrapper pins the build's Gradle version.

## Publishing

A pushed semver tag builds the three artifacts, takes their version from the tag, signs them with
GPG, and publishes them to Maven Central. Committing to `main` releases nothing.

## License

MIT
