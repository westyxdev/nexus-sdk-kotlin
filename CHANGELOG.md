# Changelog

## [Unreleased]

### Added

- **Closed-network proxy & custom Root CA (`wxnet`):** adds nullable `closedNetwork` (`WESTYX_CLOSED_NETWORK`), `proxyPort` (`WESTYX_PROXY_PORT`, default `24790`), `proxyUrl` (`WESTYX_PROXY_URL`), and `caCertFile` (`WESTYX_CA_CERT`) options to `NexusConfig` and `NexusPluginConfig` with ADR 0010 per-field precedence (`explicit config > env var`), strict `http://` proxy validation with userinfo rejection and redaction, composite `X509ExtendedTrustManager` preserving full HTTPS hostname verification, and OkHttp/Java engine support (`compileOnly`).

### Changed

- **Closed-network fail-closed guards:** Ktor CIO (TLS 1.2 only) throws `NexusConfigException` when closed-network proxy mode or `caCertFile` is active, directing consumers to `io.ktor:ktor-client-okhttp` or `io.ktor:ktor-client-java`. Injecting a pre-built `engine` alongside an active proxy or `caCertFile` also fails closed with `NexusConfigException` (note: `westyx dev run` injects `WESTYX_CLOSED_NETWORK=true`, which fails fast on apps injecting a custom `engine`). Cloud metadata/IMDS and Azure Entra token clients stay isolated from the Nexus proxy and custom CA.

## [0.21.1] - 2026-12-06

### Fixed

- **WIF `auto` detection order:** check `$AWS_WEB_IDENTITY_TOKEN_FILE` and `$AZURE_FEDERATED_TOKEN_FILE` before `/var/run/secrets/kubernetes.io/serviceaccount/token`, so EKS IRSA and AKS Workload Identity pods using `WifCredential.Auto` select `aws` or `azure` (including Entra ID `client_assertion` exchange when `audience` is `api://<client-id>`) instead of the mounted Kubernetes ServiceAccount token.

### Changed

- **Upgrade note (`WifCredential.Auto` on EKS IRSA / AKS pods):** pods that mount both the default Kubernetes ServiceAccount token and `$AWS_WEB_IDENTITY_TOKEN_FILE` or `$AZURE_FEDERATED_TOKEN_FILE` now send the cloud-projected token (or Entra ID access token when `audience` is `api://...`) instead of the ServiceAccount token. Deployments relying on a `kubernetes` trust policy matched to the ServiceAccount token should either update the trust policy or set `WifCredential.Kubernetes` explicitly. All three artifacts (`nexus-kotlin-sdk`, `nexus-kotlin-openfeature`, `nexus-ktor-plugin`) ship at `0.21.1`.

## [0.21.0] - 2026-12-05

### Added

- **Azure AKS Workload Identity Entra ID `client_assertion` exchange:** when `$AZURE_FEDERATED_TOKEN_FILE` is set and the configured audience starts with `api://` (via `WifCredential.Azure(audience = "api://<client-id>")` or `WifCredential.Auto(audience = "api://<client-id>")`), the SDK exchanges the projected Kubernetes JWT at `${AZURE_AUTHORITY_HOST}/${AZURE_TENANT_ID}/oauth2/v2.0/token` for an Entra ID access token scoped to `<audience>/.default`.

### Changed

- **Azure AKS `api://` audience routing:** AKS workloads that previously passed an `api://` audience on `WifCredential.Azure` or `WifCredential.Auto` with `$AZURE_FEDERATED_TOKEN_FILE` now exchange the projected JWT with Entra ID (requiring `AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, and `AZURE_AUTHORITY_HOST`) instead of sending the projected file directly. Leave `audience = null` on `WifCredential.Azure` (or use a non-`api://` audience such as the default on `WifCredential.Auto`) to keep the direct projected-file path.

### Security

- **Entra ID token exchange hardening:** strictly validates `audience`, `AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, `AZURE_AUTHORITY_HOST` (HTTPS-only, no userinfo/query/fragment/path), and the projected OIDC token on every fresh file read; uses a dedicated HTTP client that refuses redirects, sends no cookies, enforces a 10 s timeout, caps responses at 64 KiB, requires HTTP 200 with a non-empty `access_token`, and redacts assertions and Entra error bodies from all exceptions.

## [0.19.0] - 2026-11-27

### Added

- **`X-Nexus-SDK` header:** sends `X-Nexus-SDK: kotlin/<version>` on all Nexus HTTP requests and SSE handshakes, derived automatically from the build version.
- **Ktor plugin (`nexus-ktor-plugin`):** adds `NexusPluginConfig.metadataEngine` for supplying a dedicated cloud-metadata engine, redacts `apiKey` in `NexusPluginConfig.toString()`, runs startup initialization on `Dispatchers.IO`, and ensures the client is closed if plugin installation fails.
- **OpenFeature (`nexus-kotlin-openfeature`):** adds `NexusProvider.shutdown()` to release the internal targeting-evaluation coroutine scope cleanly.

### Security & Reliability

- **Secret writes & file-secret store:** validates secret keys, types (`text`/`file`), and positive version numbers before network calls, encodes path segments with Ktor `encodeURLPathPart`, uses a `ReentrantLock` across `apply()`/`close()` on `Dispatchers.IO`, deletes superseded files on rotation, keys filenames with a per-client HMAC-SHA256, and skips disk materialisation on `frontend` services and public keys.
- **WIF hardening:** performs coalesced, rate-limited pre-emptive session rotation on `auth_expiring` SSE events; enforces `Proxy.NO_PROXY` for OkHttp/Java IMDS clients (keeping CIO compatible); preserves still-valid sessions and `apiKey` fallbacks across transient transport/SDK failures; propagates `423 service_locked` and `403 environment_disabled` cleanly on SSE; trims OIDC tokens and defensively copies `AwsIam` headers; validates AWS regions against `^[a-z]{2}(-[a-z]+)+-\d+$`; enforces strict `api://<client-id>` audiences on Azure IMDS without trimming; hardens `DeveloperCredentials` with `NOFOLLOW_LINKS`, single-handle bounded reads, and parent-directory permission checks; lazily allocates the metadata client only when IMDS is needed.
- **Sync & SSE resilience:** throttles background syncs and SSE reconnects on `401`/`404` (5-minute backoff, invalidating WIF session on `401`), `410 tenant_deleted` (halt), `402` (5-minute billing backoff), `503 shutting_down` (honours `Retry-After` without burning the 3-strike budget), and plain `429` (overflow-safe `Retry-After` seconds/HTTP-date); closes the coalesced-sync lost-wakeup race; validates `Content-Type: text/event-stream`, strips leading UTF-8 BOM, measures healthy stream duration after HTTP 200, and adds jitter to reconnect backoff.
- **OpenFeature targeting & JSON safety:** keys `TargetingMemo` cache and in-flight coalescing on `(targetingKey, attributes)` with O(1) LRU eviction under `ReentrantLock`; isolates individual waiter cancellation from shared in-flight evaluations with an overall 30s deadline; re-warns after hold windows expire; propagates JVM `Error`s and restores `InterruptedException` status; caps JSON object nesting depth at 64; preserves whole-number decimals above 2^53 losslessly without BigDecimal DoS; rejects non-finite `Double` values.
- **Streaming reads & validation:** switches all HTTP/IMDS calls to Ktor streaming `prepareGet`/`preparePost`/`prepareDelete` + `.execute`; narrows `evaluateAB` 403 add-on matching to `ab_testing add-on not active`; parses non-UTC RFC 3339 quarantine timestamps; inspects a 4 KiB bounded error prefix; removes lenient JSON parsing; rejects URL userinfo/query/fragment/control characters, `apiKey` control characters, and malformed IP literals; redacts internal credential models in `toString()`, sanitizes ANSI/Unicode line separators in logs, and attaches a `CoroutineExceptionHandler`.
- **Supply chain & CI:** gates publishing on `verify:trivy --include-dev-deps`, `verify:abi`, `verify:semgrep`, and `verify:tag-ancestry`; updates `ktor-plugin` test-classpath constraints (`httpcore5 5.4.3`, `httpclient5 5.6.3`); pins the Gradle 9.5.1 wrapper SHA-256 checksum.

## [0.18.1] - 2026-11-19

- **OpenFeature `423 service_locked` hold:** uses a timed suppression window (default 5 minutes) matching `environment_disabled`, so `evaluateAB` recovers automatically once the lockdown is lifted.

## [0.18.0] - 2026-11-19

- **HTTP 423 `service_locked`:** adds `NexusServiceLockedException` and `FALLBACK_REASON_SERVICE_LOCKED`; stops SSE reconnects immediately and halts background sync retries until an explicit `sync()` succeeds.
- **OpenFeature provider:** suppresses repeated `evaluateAB` requests while the service is locked down, serving the cached snapshot as `STALE`.

## v0.17.0 - 2026-11-12

### Breaking

- **`ExchangePayloadProvider.resolveCredential(context)` returns an `ExchangeCredential`** -
  `ExchangeCredential.Oidc(token)` or `ExchangeCredential.AwsIam(headers, body)` - and the SDK writes
  the token-exchange body. It replaces `buildPayload(context): String`; a provider that built
  `{"oidc_token": ...}` returns `ExchangeCredential.Oidc(token)`. `oidcTokenProvider { }` is unchanged.
- **`NexusConfig` gains `logSyncErrors`.** Source-compatible; code compiled against an earlier
  version that calls the data-class constructor or `copy` positionally recompiles.

### Added

- `NexusApiException` (`status`, `code`, `operation`) for any status no specific exception
  describes, and `NexusEnvironmentDisabledException` for `403 {"error":"environment_disabled"}` on
  sync, `evaluateAB` (not the add-on error), the writes, the stream and as the cause of a refused
  token exchange. While it holds, the background refresh waits five minutes between attempts with
  one warning, and the stream falls back with `FALLBACK_REASON_ENVIRONMENT_DISABLED` onto the
  `sseReconnectCooldown` schedule without counting a failure; a successful sync clears it. The code
  is read from a bounded prefix of the body, never the body text.
- `NexusForbiddenException` is a `NexusApiException` and carries the server's code.
- `NexusClient.syncErrors` and `SyncError`: the resources the server did not deliver, each logged
  once as a warning; `NexusConfig.logSyncErrors = false` (and the Ktor plugin's `logSyncErrors`)
  turns the warning off.
- The startup summary `nexus: client loaded`, at `info`, naming the configs, secrets and flags the
  first sync delivered - never a value. It goes through the configured SLF4J logger.
- `NexusSessionExpiredException` takes a cause.

### Changed

- An unexpected status raises `NexusApiException` instead of a plain `NexusException`.
- CI images pinned to patch tags (`eclipse-temurin:17.0.21_9-jdk`, `21.0.13_9-jdk`, `25.0.5_8-jdk`,
  `aquasec/trivy:0.76.2`).

### Fixed

- A WIF refresh that fails while the session is still valid no longer fails the request; an expired
  session falls back to the `apiKey`, or throws `NexusSessionExpiredException` with the refresh error
  as its cause; a credential that is gone throws `NexusWifNotConfiguredException` at once.
- The OpenFeature provider serves the snapshot as `STALE` while the environment is switched off and
  holds evaluate-ab for the `addonSuppression` window with one warning.

## v0.16.0 - 2026-09-30

### Added
- `NexusConfig.baseUrl` defaults to empty; an empty value is read from `WESTYX_SERVICE_ENDPOINT` at
  `NexusClient.create`. `NexusConfig.SERVICE_ENDPOINT_ENV` names the variable.
- The Ktor plugin's `endpoint` falls back to the same variable.

## v0.15.1 - 2026-08-19

### Changed
- Internal code-quality improvements only; no behaviour or API change.

## v0.15.0 - 2026-08-19

### Security
- The API and stream clients no longer follow redirects, so a credential-bearing request - the API
  key or the WIF session token - reaches only the configured endpoint.
- The public-key guard refuses secret access when the backend reports the key as public, in addition
  to the existing `wxp_` prefix check; either signal is now sufficient.

### Changed
- **Breaking:** the `@Serializable` wire models `SecretEntry`, `SyncResponse` and
  `TokenExchangeResponse` are now `internal`. They carry the server's wire format and were not part
  of the SDK's contract. If you referenced them directly they are no longer available; the client API
  is unchanged.
- `aws_iam` signs the base URL's full authority - host plus a non-default port - into
  `X-Nexus-Server-ID`, so it authenticates on a deployment reachable at a port other than 443.
- `toString()` on the wire models and on the client's internal state renders secret values and
  tokens as `***`.

### Fixed
- The developer-credential file read is confined to `Dispatchers.IO` rather than running on the
  caller's dispatcher.
- The cloud-metadata reads propagate coroutine cancellation instead of swallowing it.
- The injected `Clock` drives every runtime time read, making time-dependent behaviour deterministic
  under test.

### Added
- Binary-compatibility validation of the published ABI (`checkKotlinAbi`) and Kover code coverage.

## v0.14.1 - 2026-08-07

### Fixed

- **Auto-detection reaches Azure IMDS again when `WifCredential.Auto` carries an
  audience.** `v0.14.0` passed no audience on that step, so a non-AKS Azure VM
  using auto-detection could only ever get the "set an `api://<client-id>`
  audience" error. `WifCredential.Auto(audience = "api://<client-id>")` now
  reaches IMDS, matching the behaviour of `v0.13.0` and earlier. The guard that
  refuses a blank audience and the generic `westyx-nexus` default is unchanged
  and now lives on the IMDS path itself, so neither `Auto` nor `Azure` can send a
  resource Azure AD rejects. AKS Workload Identity is unaffected either way: the
  projected token file carries its own audience.

## v0.14.0 - 2026-08-07

The WIF configuration surface is reshaped: the provider vocabulary is an enum, and
each credential carries only the options that credential has. A `developer`
credential is added for local development.

### Breaking

- **`WifConfig` is now `enabled` plus `credential: WifCredential`.** `provider`,
  `audience`, `awsRegion` and `tokenSource` are removed. `WifConfig(enabled = true)`
  is unchanged and still auto-detects.

  | Before | After |
  |---|---|
  | `WifConfig(enabled = true, provider = "auto")` | `WifConfig(enabled = true)` |
  | `WifConfig(enabled = true, provider = "kubernetes")` | `WifConfig(enabled = true, credential = WifCredential.Kubernetes)` |
  | `WifConfig(enabled = true, provider = "aws")` | `WifConfig(enabled = true, credential = WifCredential.Aws)` |
  | `WifConfig(enabled = true, provider = "aws_iam", awsRegion = "eu-central-1")` | `WifConfig(enabled = true, credential = WifCredential.AwsIam(region = "eu-central-1"))` |
  | `WifConfig(enabled = true, provider = "gcp", audience = "westyx-nexus")` | `WifConfig(enabled = true, credential = WifCredential.Gcp())` |
  | `WifConfig(enabled = true, provider = "azure", audience = "api://<id>")` | `WifConfig(enabled = true, credential = WifCredential.Azure("api://<id>"))` |
  | `WifConfig(enabled = true, tokenSource = { fetch() })` | `WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { fetch() }))` |

- **The six `WIF_PROVIDER_*` constants are removed.** The vocabulary is the
  `WifProvider` enum. Parse a string with `WifProvider.fromWire(value)`, which
  returns null for a value it does not know.

### Added

- **The `developer` credential.** A Nexus session token that `westyx dev setup`
  already obtained, discovered from `$WESTYX_DEV_TOKEN` or the CLI's
  `dev-credentials.json`, used directly as the bearer. It performs no token
  exchange, and it is last in auto-detection so a cloud credential always wins.
  A credentials file readable beyond its owner is refused with a `chmod 600`
  instruction. **This is a different mechanism from the `developer` provider
  removed in v0.11.0**, which read an OIDC token from `NEXUS_DEV_OIDC_TOKEN` and
  exchanged it.
- **`ExchangePayloadProvider` and `ExchangeContext`**, the public extension point
  for a credential the SDK does not implement. It returns the whole exchange
  payload, so a credential that is not an OIDC bearer token can be expressed;
  `oidcTokenProvider { ... }` adapts a plain token supplier.
- **`WifProvider` and `WifCredential`.**
- `DEFAULT_WIF_AUDIENCE` is now public.

### Fixed

- **A configuration that combined `aws_iam` with a custom token source resolved
  to the token source**, so a caller who asked for a SigV4-signed request got a
  bearer token. The two are separate cases of a sealed type and cannot both be
  set.
- **An AWS region set alongside a non-`aws_iam` provider had no effect.** It
  lives only on `WifCredential.AwsIam`.

## v0.13.0 - 2026-08-06

A numeric-exactness fix in the OpenFeature provider; the SDK and the Ktor plugin
are unchanged apart from the version.

### Changed

- **An object or array evaluation carries an integer larger than the `Value` type's 32-bit integer slot as its exact decimal text.** OpenFeature's `Value` holds a number as an `Integer` or a `Double`, and a `Double` cannot hold every larger integer exactly - `9007199254740993` arrived as `9007199254740992` with a success reason. Inside a composite resolution such a field is now the string of its digits, at any depth, in objects and arrays alike; read it with `asString().toLong()` or `toBigInteger()` where the magnitude matters. An integer that fits stays an `Int`, a genuinely fractional number stays a `Double`, and the scalar `Integer` evaluation still answers `TYPE_MISMATCH` for the same value, deliberately - there the caller asked for an `Int` and cannot have one, while the object exists and failing the whole structure over one field would lose the rest of it.

## v0.12.1 - 2026-08-03

### Fixed

- **`getInt` and `getLong` read a whole number written with a decimal point.** `8.0` now reads as `8`, where it previously returned the default: JSON has a single number type, so a whole number is one whether or not it carries a decimal point, and the documented contract already said so. A genuinely fractional value still returns the default, and the warning that accompanies it now names which of the two mistakes it was - "is not a whole number" rather than "does not fit", which sent readers looking for a range problem.
- **An `Integer` evaluation through the OpenFeature provider requires an exact `Int`.** A fractional config value resolved as the truncated integer with a success reason - `3.14` gave `3` - which handed the caller a wrong number with nothing to indicate it. It now resolves as `TYPE_MISMATCH` with your default, the same answer every other Westyx Nexus SDK gives. A whole-numbered value such as `5.0` still resolves as an integer, because JSON has a single number type, and a value outside `Int` range is unchanged: also a `TYPE_MISMATCH`, read it with `NexusClient.getLong`. If any of your integer configs are fractional, they will now fall back to the default you pass - the config's type is what to change.

## v0.12.0 - 2026-07-31

Suite-wide aligned minor. The OpenFeature provider gains per-user targeting.

### Added

- **The OpenFeature provider resolves boolean flags per user.** An `EvaluationContext` carrying a
  targeting key now selects an evaluation through the Nexus AB Testing add-on, so the flag's
  rollout percentage and cohort rules apply to that identity. A context without a targeting key
  resolves from the synced snapshot exactly as before.

  ```kotlin
  val ctx = ImmutableContext("user-1234", mapOf("plan" to Value("pro")))
  val enabled = ofClient.getBooleanValue("dark-mode", false, ctx)
  ```

  One request covers every flag the snapshot knows for that user, so reading five flags while
  handling a request costs one round trip. Results are memoised per user and flag for 30 seconds
  and concurrent evaluations for one user coalesce into a single request. New reasons:
  `TARGETING_MATCH` for a fresh evaluation, `CACHED` for a memo hit, `STALE` when a targeted
  request failed and the snapshot value was served instead.

  The targeted path blocks the calling thread: `getBooleanEvaluation` is synchronous in the
  OpenFeature API while `evaluateAB` is a `suspend` function, so the bridge uses
  `runBlocking(Dispatchers.IO)`. Call `NexusClient.evaluateAB` directly if you need a
  non-blocking targeted evaluation.

  Non-boolean resolutions are unaffected - string, double, integer and object values come from
  configs, which have no per-user dimension.
- **`NexusProviderOptions`** with `targetingTtl` (default 30 seconds), `maxTargetingKeys`
  (default 10 000), `addonSuppression` (default 5 minutes) and `logger` (an `org.slf4j.Logger`,
  the same facade `NexusConfig.logger` uses). Each is validated in the constructor, naming the
  option and the value.
- **`NexusClient.getAllFlags(): Map<String, Boolean>`** returns every flag in the current
  snapshot with its active state. Every other Westyx Nexus SDK exposes this.

### Changed

- A targeting key in the evaluation context is no longer ignored. If you were passing one while
  expecting uniform evaluation, omit it. Non-string context attributes are left out of the
  targeting attributes and reported through the provider's logger at debug level, because the
  backend's cohort matcher compares string values only.

## v0.11.0 - 2026-07-29

### Breaking changes

- **No HTTP engine is bundled.** The SDK depends on `ktor-client-core` only, so the engine is
  the application's choice. Add exactly one engine, or pass one to `NexusClient.create`:

  ```kotlin
  implementation("dev.westyx.nexus:nexus-kotlin-sdk:0.11.0")
  implementation("io.ktor:ktor-client-cio:3.5.1")   // or ktor-client-okhttp / -java / -apache5
  ```

  With no engine on the classpath, `create` raises `NexusNoHttpEngineException`, whose message
  names the dependency to add.
- **The `developer` WIF provider is removed**, along with `WIF_PROVIDER_DEVELOPER` and the
  `NEXUS_DEV_OIDC_TOKEN` environment variable. Use `WifConfig.tokenSource` to supply a token
  from your own logic.
- **WIF selection fails closed.** A client configured with `wif.enabled = true` whose credential
  cannot be resolved - including `provider = "auto"` matching nothing - now raises
  `NexusWifNotConfiguredException` instead of being created with static API-key
  authentication. If you relied on that fallback, configure `apiKey` and leave WIF disabled.
- **`sseReconnectCooldown` entries below 1 are rejected** with `NexusConfigException`, which
  names the offending index, rather than being clamped to one minute.
- **`apiKey` is required unless `wif.enabled` is true**, and **`ttl` must be greater than
  zero**; both are validated at `create`.
- **Configuration and URL rejections raise `NexusConfigException`** (a `NexusException`
  subclass, so `catch (e: NexusException)` is unaffected).
- **`getString` is type-aware.** A JSON string is returned verbatim, including an empty one; a
  number or boolean is rendered as its literal text; an object or array yields the caller's
  default. Use `getJson` for composite values.
- **`getInt` returns the default for a value outside `Int` range** and logs the mismatch. Use
  the new `getLong` for identifiers, amounts in minor units and nanosecond timestamps.
- **OpenFeature provider:** a missing flag now reports `FLAG_NOT_FOUND` rather than the default
  with a `STATIC` reason; object evaluation returns a structured `Value` (`asStructure()` /
  `asList()`) instead of a `Value` wrapping serialized JSON text; and an integer outside `Int`
  range reports `TYPE_MISMATCH` instead of `Int.MAX_VALUE`.
- **`TokenExchangeRequest` is removed** - it was unused.
- **`NexusClient` implements `AutoCloseable`**, so it works with `use { }`. `close()` is
  idempotent, and a closed client raises `NexusClosedException` from `sync()`,
  `connectStream()` and the write methods.
- Consumers now resolve **Ktor 3.5.1, kotlinx-coroutines 1.11.0, kotlinx-serialization 1.11.0,
  SLF4J 2.0.18**, and the SDK is built with **Kotlin 2.4.10**. The JVM baseline stays 17.

### Added

- **Logging.** `NexusConfig.logger` takes an `org.slf4j.Logger`, defaulting to the logger named
  `dev.westyx.nexus`. SLF4J is a no-op unless the application binds a backend, so the default
  is silent. Client readiness, sync outcomes, stream transitions, reconnect backoff, quarantine
  and WIF refreshes are logged with values as structured parameters. No record carries a secret
  value, a secret key name, an API key, a session JWT or a workload OIDC token.
- **`getLong(key, default)`** - reads an integer config exactly, including values above 2^53.
- **`findFlag(key): Boolean?`** - distinguishes a flag that is off from one that does not exist.
- **`syncedAt(): Instant`** - when the cached snapshot was last confirmed current.
- **`nexus-ktor-plugin`** - a new artifact. `install(Nexus) { endpoint = ...; apiKey = ... }`
  creates the client during application startup, publishes it as `Application.nexus`, opens the
  live-update stream, and closes everything on `ApplicationStopping`. It is packaged separately
  so a non-Ktor consumer never resolves `ktor-server-core`.
- **New exception types:** `NexusConfigException`, `NexusClosedException`,
  `NexusForbiddenException`, `NexusResponseTooLargeException`, `NexusNoHttpEngineException`.
- `StreamStatus.FALLBACK` is now reported when the stream falls back to TTL polling.

### Changed

- **The stream reconnects after a clean server close.** The backend ends the stream at WIF
  session expiry and on every deploy; the read loop now treats that as a disconnect and
  reconnects. A connection that stayed up for 30 seconds or more resets the failure budget and
  the polling schedule, so a deploy does not push a healthy client towards TTL polling.
- **`connectStream()` is idempotent** - calling it while a stream is running leaves that stream
  in place. After `close()` it raises `NexusClosedException`.
- **The stream has deadlines**: a 10-second connect deadline and a 90-second socket idle
  deadline, sized against the backend's 30-second `: ping` keepalive. There is deliberately no
  request deadline, which would end a healthy connection on a fixed schedule.
- **A 304 resets the TTL**, so a service whose data does not change issues one conditional
  request per TTL rather than one per read.
- **Background refreshes are serialised and coalesced.** One sync applies at a time, so two
  responses cannot land out of order, and a burst of stream events produces one sync plus at
  most one follow-up for the events that arrived while it ran.
- **A 402 throttles the background refresh for five minutes** rather than suspending it, and
  any successful sync clears the state. Cached values are served throughout.
- **A quarantine deadline is clamped to at most 24 hours** from now, and a deadline in the past
  collapses to now. `NexusQuarantinedException.expiresAt` and `onQuarantined` both carry the
  clamped value.
- **Response bodies are bounded while reading** - 8 MiB for `/v1/sync`, 256 KiB for small JSON
  responses, 4 KiB for an inspected error body, 64 KiB for cloud metadata - and exceeding a cap
  raises `NexusResponseTooLargeException` rather than handing a truncated document to the
  parser. `Content-Length` is checked first when the server declares one.
- **One status-to-exception mapping is shared by every endpoint**, so the same server response
  produces the same exception type whichever call made it. `/v1/sync`, `/v1/flags/evaluate-ab`
  and the three secret-write endpoints all map 401, 402, 403, 404 and 429 identically; 403 on
  the A/B endpoint remains `NexusAbAddonNotAvailableException`.
- **Every observer callback goes through one guarded dispatcher** that absorbs an exception
  raised by consumer code and reports it through the logger at warn level, so a faulty observer
  degrades to "no notifications" rather than stopping the stream. `CancellationException` is
  rethrown untouched. A test walks the source and fails the build if any file outside the
  dispatcher touches a hook.
- **`getSecretFilePath` enforces the same `kind=frontend` service gate as `getSecret`** - a path
  is the secret's contents, so the restriction holds for both.
- **`getSecret` reads the snapshot once**, after the freshness check, so the service-kind gate
  and the value always come from the same snapshot.
- **`getBoolean` accepts a JSON boolean, and a JSON string reading exactly `true` or `false`**
  (case-insensitive). Anything else yields the default.
- **Gradle configurations match the published API.** `ktor-client-core`,
  `kotlinx-coroutines-core`, `kotlinx-serialization-json` and `slf4j-api` are `api`, because
  `HttpClientEngine`, `StateFlow`, `JsonElement` and `Logger` appear in the SDK's own
  signatures; the content-negotiation and JSON plugins stay `implementation`.
- **`nexus-kotlin-openfeature` declares a real dependency on `nexus-kotlin-sdk`**, so adding
  only the provider resolves the SDK with it.
- The public API is compiled with `explicitApi()` and `allWarningsAsErrors`.

### Security

- **File-type secrets are created `0600`.** The permissions are applied as a creation attribute
  rather than by a `chmod` afterwards, because a chmod-after leaves a window at the process
  umask. Writes are staged under an unguessable name created with `CREATE_NEW` - so the staging
  path can never be a planted symlink - then atomically renamed over the target, which replaces
  any existing file rather than writing through it.
- The per-client secret directory is created on **first use** and is `0700`; a client with no
  file-type secrets leaves nothing on disk, and a client whose construction fails leaves nothing
  behind. A **JVM shutdown hook** removes the directory when the application exits without
  calling `close()`; the hook is deregistered by `close()`, and it captures only the directory
  path. (A shutdown hook rather than a signal handler: a library installing signal handlers
  would change how the application responds to Ctrl-C.)
- Secret file names remain SHA-256 hashes of both key and value, since the path reaches
  application logs, environment variables and process listings.
- **Cloud metadata reads are bounded while reading**, so a rogue or spoofed metadata responder
  cannot stream unbounded data into the process.
- **A WIF file-backed provider captures its token path at construction**, so a later refresh
  reads the file the client was built with rather than whatever the environment now names.
- **The AWS credentials provider is closed with the client** - it can hold an IMDS client and a
  background refresh thread.
- The WIF environment lookup is a parameter rather than a process-wide mutable seam.
- One SSE line is capped at 64 KiB.

### Tooling

- **Version catalog** (`gradle/libs.versions.toml`) - every dependency version in one file.
- **detekt 1.23.8 with `detekt-formatting`** (which wraps ktlint) over main *and* test sources,
  zero findings, failing the build on the first one. detekt's bundled Kotlin compiler cannot
  target JDK 23+, so the task is skipped - visibly, with a stated reason - on such a JVM; CI
  runs it on JDK 17, where it is a hard gate.
- **Gradle dependency locking** with committed `gradle.lockfile`s. This is also what lets
  `trivy fs` see a Gradle project's dependencies at all. Refresh with
  `./gradlew resolveAndLockAll --write-locks`.
- **CI**: tests run on JDK 17, 21 and 25 - the whole advertised range; `verify:package-shape`
  asserts against the generated POMs that no HTTP engine and no AWS SDK dependency is imposed
  and that each sub-artifact depends on the SDK; `verify:trivy` scans the lockfiles; the cache
  now covers the Gradle dependency and wrapper caches; and publishing is one job per artifact,
  so re-running after a partial failure repeats only what failed.
- A sources jar is published for each artifact, and the MIT licence the POMs declare now travels
  inside each jar under `META-INF/LICENSE`. `verify:package-shape` reads the built jars and fails
  if the licence is absent or anything internal is packaged.

### Tests

- 100 tests across the three modules (73 SDK, 22 OpenFeature, 5 Ktor plugin), covering: the
  file-secret permissions and lifecycle measured off the filesystem; a capturing logger asserting
  no secret material is written at the most verbose level; the observer-guard source scan; stream
  reconnect after a clean close, connect idempotency and shutdown; 304 TTL refresh; refresh
  coalescing under a read burst; the 402 backoff window and its clearing; quarantine clamping;
  bounded sync and metadata bodies; WIF fail-closed selection and token-path capture; the
  structured OpenFeature object mapping; and the Ktor plugin closing the client - and the stream -
  when the application stops.

## v0.10.0 - 2026-07-05

- Version alignment across the Westyx Nexus SDK suite.

## v0.9.0 - 2026-07-03

### Added
- **`aws_iam` WIF provider** - Workload Identity Federation for AWS compute that has IAM
  credentials but no OIDC token (ECS/Fargate, Lambda, plain EC2). Set
  `WifConfig(provider = "aws_iam")`. The SDK resolves AWS credentials via the standard
  credential chain, SigV4-signs an STS `GetCallerIdentity` request (binding the service's
  base-URL host into a signed `X-Nexus-Server-ID` header), and posts the signed - but
  never sent - request to Nexus, which replays it against AWS STS to prove the caller's
  IAM role. Each session refresh signs a fresh request (the SigV4 timestamp stays inside
  STS's validity window). `aws_iam` is never auto-detected - select it explicitly.
  - Optional `WifConfig.awsRegion` pins the STS region; otherwise it is resolved from the
    standard AWS region chain (env, shared config, EC2 IMDS).
  - The **AWS SDK for Java v2 is an optional dependency** (`compileOnly`, not transitive).
    Consumers who use `aws_iam` add `software.amazon.awssdk:auth` and
    `software.amazon.awssdk:regions` themselves; an actionable error names those coordinates
    when they are absent at runtime.

### Security
- **F-1A fixed (HIGH): Azure IMDS no longer requests an ARM token.** The Azure provider
  previously requested `resource=https://management.azure.com/` (a management-plane token
  Nexus cannot validate). It now prefers the AKS Workload Identity projected token file
  (`$AZURE_FEDERATED_TOKEN_FILE`) when present, and on the IMDS path requests
  `resource=<audience>` verbatim - refusing the generic default (`westyx-nexus`/empty) with
  an error that tells you to set `WifConfig.audience` to your app registration's
  Application ID URI (`api://<client-id>`).
- **https enforced on the base URL.** A non-`https` base URL is rejected at client
  construction (plain `http` is allowed only for `localhost`/loopback in dev/tests), so
  credentials never travel in cleartext.
- **Session refresh fails closed on all paths.** Reads (and the stream) now transparently
  refresh an expired/near-expiry WIF session before the call. A WIF-active client never
  falls back to an empty/absent `X-Nexus-API-Key` header; if refresh fails it raises the
  session-expired error (a static API key is used as a fallback only when the user
  explicitly configured one alongside WIF).
- **`expires_in` guard.** A missing/zero/negative `expires_in` in the token-exchange
  response is floored to a sane minimum (and absurdly large values are clamped), preventing
  a tight re-exchange loop / refresh storm.
- **Metadata/IMDS client hardened.** The dedicated metadata client does not follow redirects
  (a spoofed 3xx can no longer redirect the credential-bearing request), does not consult any
  system/environment proxy, applies a short (~2 s) timeout, and caps metadata reads at 64 KiB.

### Tests
- New WIF test suite mirroring the Go reference: per-provider token sources, auto-detect
  precedence, the Azure IMDS audience guard (asserts the request resource is `api://...` and
  never `management.azure.com`), redirect-not-followed, the `aws_iam` payload shape, SigV4
  known-answer vectors (full-equality against both spec vectors), https enforcement, and the
  expiry/refresh guard.

## v0.8.0 - 2026-06-16

### Added
- **OpenFeature provider** - new `nexus-kotlin-openfeature` Maven artifact at `openfeature/`.
  Wrap any `NexusClient` in a `NexusProvider` and register it with the global OpenFeature API:
  `OpenFeatureAPI.getInstance().setProvider(NexusProvider(client))`.
- Boolean flags resolved via `NexusClient.getFlag(key, default)`.
- String configs via `getStringEvaluation`; numeric configs (double / int) and object configs
  via `getJson(key)` (`JsonElement?`) for presence detection, with `JsonPrimitive` type
  inspection for `TYPE_MISMATCH` errors. Missing keys yield `FLAG_NOT_FOUND`.
- `EvaluationContext` accepted but ignored - Nexus has no per-user targeting. All successful
  evaluations return `STATIC` reason.

## v0.6.0 - 2026-06-10

### Added
- **SSE reconnect after polling fallback** - after the SSE stream falls back to TTL polling (due to max
  transport errors or rate-limiting), the SDK now schedules a reconnect attempt. `sseReconnectCooldown`
  controls the delay, clamped to `[1 s, 300 s]`. Previously the stream stayed in polling mode
  indefinitely until the client was restarted.



## v0.5.1 - 2026-06-03

### Security
- Response body removed from all exception messages (sync 429, sync unexpected status) to prevent credential leakage to telemetry.
- `NexusSecretNotFoundException` message truncates the secret key name to 128 characters.
- Temp file paths for `file`-type secrets now use SHA-256 hashes of both the key name and value - the secret key name is no longer visible on the filesystem.

### Fixed
- `sessionToken` and `sessionExpiry` replaced with a single `AtomicReference<SessionState>` for atomic read/write of WIF session state, eliminating a TOCTOU race between `applyAuth` and `refreshSession`.
- `refreshSession()` now uses a `Mutex` with double-check to serialise concurrent WIF token exchange calls from write API methods.
- `fileSecretPaths` changed from `mutableMapOf` to `ConcurrentHashMap` for safe concurrent access.
- `materializeFileSecrets` now removes stale file secret entries (and their temp files) on each sync.
- SSE event dispatch now uses an explicit whitelist of recognised event names instead of dispatching all non-empty events.
- `URLEncoder.encode` replaced with proper RFC 3986 path-segment encoding for secret key path parameters.

### CI
- Test stage added before build; tests now run on every merge request and `main` branch push.
- Trigger regex hardened with `$` end anchor.
- `publish:maven` now only runs when the tag commit is on `origin/main` (merge-base ancestry check).

### Breaking changes
None.

## v0.5.0 - 2026-06-01

### Added

- `setSecret(key, value, type)` - creates or updates a secret via `POST /v1/secrets`; SK key only, throws `NexusPublicKeyException` for PK keys
- `deleteSecret(key)` - deletes all versions of a secret via `DELETE /v1/secrets/:key`; SK key only
- `deleteSecretVersion(key, version)` - deletes a specific secret version via `DELETE /v1/secrets/:key?version=N`; SK key only
- `NexusRateLimitedException` - thrown on 429 responses from write endpoints

## v0.4.0 - 2026-05-28

### Added

- Initial release - full feature parity with Go, Node.js, Python, .NET, Spring Boot, Angular, React, and Vue SDKs
- Kotlin/coroutines-first API with suspend functions
- `NexusQuarantinedException` for quarantine 429 responses
- `onQuarantined(reason, expiresAt)` on `NexusObserver`
- All 5 WIF providers: Kubernetes, AWS, GCP, Azure, Developer