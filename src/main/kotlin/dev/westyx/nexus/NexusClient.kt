package dev.westyx.nexus

import dev.westyx.nexus.wif.EntraOptions
import dev.westyx.nexus.wif.EnvReader
import dev.westyx.nexus.wif.WifClients
import dev.westyx.nexus.wif.WifCredentialSource
import dev.westyx.nexus.wif.WifProvider
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.resolveCredentialSource
import dev.westyx.nexus.wif.systemEnvReader
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareDelete
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random
import kotlin.time.Duration

private val DEFAULT_POLLING_SCHEDULE_MS = longArrayOf(
    5 * 60_000L, 10 * 60_000L, 20 * 60_000L, 40 * 60_000L, 60 * 60_000L
)

/**
 * Turns [NexusConfig.sseReconnectCooldown] (minutes) into a millisecond schedule.
 *
 * An out-of-range entry is **rejected**, not clamped: a `0` in that array is a
 * typo, and silently reading it as one minute produces a reconnect rate nobody
 * asked for, days later, with nothing pointing at the cause.
 */
internal fun resolvePollingSchedule(raw: IntArray?): LongArray {
    if (raw == null || raw.isEmpty()) return DEFAULT_POLLING_SCHEDULE_MS.copyOf()
    raw.forEachIndexed { index, minutes ->
        if (minutes < 1) {
            throw NexusConfigException(
                "sseReconnectCooldown",
                "entry at index $index is $minutes; every value is a number of minutes and must be at least 1",
            )
        }
    }
    return LongArray(raw.size) { i -> raw[i].toLong() * 60_000L }
}

internal fun pollingScheduleAt(schedule: LongArray, attempt: Int): Long =
    schedule[minOf(attempt, schedule.size - 1)]

private const val SYNC_PATH = "/v1/sync"
private const val STREAM_PATH = "/v1/stream"
private const val TOKEN_EXCHANGE_PATH = "/v1/auth/token-exchange"
private const val EVALUATE_AB_PATH = "/v1/flags/evaluate-ab"
private const val SECRETS_PATH = "/v1/secrets"
private const val HEADER_API_KEY = "X-Nexus-API-Key"
private const val OP_EVALUATE_AB = "evaluateAB"
private const val AB_ADDON_NOT_ACTIVE_CODE = "ab_testing add-on not active"
private const val SHUTTING_DOWN_CODE = "shutting_down"
private const val TENANT_DELETED_CODE = "tenant_deleted"
private const val MAX_STREAM_ERRORS = 3

private const val INITIAL_BACKOFF_MS = 1_000L
private const val MAX_BACKOFF_MS = 30_000L
private const val MAX_TRANSIENT_SYNC_BACKOFF_MS = 60_000L
private const val MIN_QUARANTINE_WAIT_MS = 5_000L
private const val SHUTTING_DOWN_DEFAULT_WAIT_MS = 1_000L
private const val FORCED_REFRESH_COOLDOWN_MS = 30_000L
private const val UTF8_BOM = '\uFEFF'
private const val BACKOFF_JITTER_MIN = 0.8
private const val BACKOFF_JITTER_RANGE = 0.4

/**
 * How long a connection must stay up to count as healthy. Past this point a
 * disconnect restarts the failure budget instead of counting towards it, so a
 * server that closes the stream on every deploy - or at WIF session expiry -
 * reconnects promptly rather than being pushed towards TTL polling.
 */
private const val STREAM_HEALTHY_MS = 30_000L

/**
 * Cap on one SSE line, so a peer cannot stream an unbounded line into memory.
 * Counted in decoded characters, which is the unit `readLineStrict` takes.
 */
private const val MAX_SSE_LINE_CHARS = 64L * 1024L

/**
 * How long the background refresh waits after a 402 before trying again.
 *
 * The refresh is throttled rather than stopped. A halt-until-resolved flag needs
 * something to clear it, and the only thing that can is the very sync the flag
 * prevents - so the client would serve an ageing cache until it was restarted.
 */
private const val BILLING_BACKOFF_MS = 300_000L

/** How long the background refresh waits between attempts after 401/404 to prevent brute-force quarantine. */
private const val AUTH_ERROR_BACKOFF_MS = 300_000L

/** How long the background refresh waits between attempts while the environment is switched off. */
private const val ENVIRONMENT_BACKOFF_MS = 300_000L

/** Startup summary: at most this many names per kind, then a `+N more` entry. */
internal const val STARTUP_NAMES_LIMIT = 50

/** Longest quarantine the SDK will honour, whatever the backend says. */
internal const val MAX_QUARANTINE_MS = 24L * 60L * 60L * 1_000L

private const val MAX_RETRY_AFTER_SECONDS = MAX_QUARANTINE_MS / 1_000L

/** Pause between two runs of a coalesced sync, so an event burst cannot spin. */
private const val SYNC_COALESCE_DELAY_MS = 50L

// How far before expiry the SDK pre-emptively refreshes the WIF session JWT.
internal const val SESSION_REFRESH_WINDOW_SECONDS = 60L

// The smallest expires_in accepted. It must be comfortably ABOVE the pre-emptive
// refresh window - otherwise a freshly-exchanged session would immediately look
// "expiring soon" and every subsequent call would re-exchange (a refresh storm).
// A missing/zero/negative value is floored to this instead.
private const val MIN_SESSION_TTL_SECONDS = 300L

// Clamp absurdly large expires_in values (e.g. a misconfigured backend) so a
// stale session can never live effectively forever.
private const val MAX_SESSION_TTL_SECONDS = 24L * 60L * 60L

/**
 * Enforces https on the base URL. Credentials (API key, OIDC token, session JWT)
 * travel on every request, so a plaintext base URL is never acceptable outside
 * local development. http is tolerated only for loopback.
 */
internal fun requireSecureBaseUrl(baseUrl: String, source: String = "baseUrl") {
    if (baseUrl.any { it.isISOControl() }) {
        throw NexusConfigException(source, "must not contain control characters")
    }
    val url = runCatching { URI(baseUrl) }.getOrNull()
    val scheme = url?.scheme?.lowercase()
    val host = url?.host
    if (url == null || scheme == null || host == null) {
        throw NexusConfigException(source, "\"${oneLine(baseUrl).take(MAX_URL_IN_MESSAGE)}\" is not a valid URL")
    }
    if (url.rawUserInfo != null) {
        throw NexusConfigException(source, "must not contain userinfo (credentials in URL)")
    }
    if (url.rawQuery != null) {
        throw NexusConfigException(source, "must not contain a query string")
    }
    if (url.rawFragment != null) {
        throw NexusConfigException(source, "must not contain a fragment")
    }
    if (scheme == "https") return
    if (scheme == "http" && isLoopbackHost(host)) return
    throw NexusConfigException(
        source,
        "must use https (got scheme \"$scheme\") - plain http is allowed only for localhost/loopback",
    )
}

/**
 * The endpoint the client talks to: [field] when it is set, else the trimmed
 * [NexusConfig.SERVICE_ENDPOINT_ENV]. Errors name the source the value came from.
 */
internal fun resolveBaseUrl(field: String, env: EnvReader): String {
    val (value, source) = if (field.isNotBlank()) {
        field.trim() to "baseUrl"
    } else {
        val fromEnv = env(NexusConfig.SERVICE_ENDPOINT_ENV)?.trim().orEmpty()
        if (fromEnv.isEmpty()) {
            throw NexusConfigException(
                "baseUrl",
                "is required - pass it in NexusConfig or set ${NexusConfig.SERVICE_ENDPOINT_ENV}",
            )
        }
        fromEnv to NexusConfig.SERVICE_ENDPOINT_ENV
    }
    requireSecureBaseUrl(value, source)
    return value.trimEnd('/')
}

internal fun isLoopbackHost(host: String): Boolean {
    if (host.equals("localhost", ignoreCase = true)) return true
    // Only treat strict literal IPs as loopback - never resolve a hostname (a DNS
    // lookup here would be slow and could be spoofed). 127.0.0.0/8 and ::1.
    val literal = host.trim('[', ']')
    if (!isIpLiteral(literal)) return false
    return runCatching { java.net.InetAddress.getByName(literal).isLoopbackAddress }.getOrDefault(false)
}

internal fun isIpLiteral(host: String): Boolean = isValidIpv4Literal(host) || isValidIpv6Literal(host)

private fun isValidIpv4Literal(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() in 0..255
    }
}

private fun isValidIpv6Literal(host: String): Boolean {
    if (host.count { it == ':' } < 2) return false
    if (host.contains(":::")) return false
    val doubleColonCount = host.split("::").size - 1
    if (doubleColonCount > 1) return false
    return host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
}

/**
 * Clamps a backend-supplied quarantine deadline into a range the SDK will act on.
 *
 * An unbounded value - a malformed date, a clock skew, a misconfiguration -
 * would park the background refresh for the process's lifetime, so a
 * "temporary" measure becomes permanent with no way back.
 */
internal fun clampQuarantine(expiresAt: Instant, now: Instant): Instant {
    val ceiling = now.plusMillis(MAX_QUARANTINE_MS)
    return when {
        expiresAt.isBefore(now) -> now
        expiresAt.isAfter(ceiling) -> ceiling
        else -> expiresAt
    }
}

private val SSE_EVENT_TYPES = setOf(
    "resync",
    "config.created", "config.updated", "config.deleted",
    "flag.created", "flag.updated", "flag.toggled", "flag.deleted",
    "secret.created", "secret.updated", "secret.deleted",
)

/** State of the live-update stream. */
public enum class StreamStatus {
    /** The SSE stream is open and receiving. */
    CONNECTED,

    /** The stream gave up for now; values refresh on the TTL poll instead. */
    FALLBACK,

    /** No stream is running. */
    DISCONNECTED,
}

/** Why a sync ran. Carried into the logs so a refresh can be attributed. */
private enum class SyncTrigger { INITIAL, MANUAL, READ, EVENT }

/**
 * The Nexus client: a cached, self-refreshing view of one service's configs,
 * secrets and feature flags.
 *
 * Create one per service with [create] and keep it for the process's lifetime.
 * Reads are synchronous and served from memory; the client refreshes itself in
 * the background from the TTL and from the live-update stream.
 *
 * The client is [AutoCloseable] - `use { }` works - and [close] is final: it
 * cancels the stream, releases both HTTP clients and removes any materialised
 * file secrets. Nothing restarts a closed client.
 */
@Suppress("LargeClass")
public class NexusClient private constructor(
    private val config: NexusConfig,
    private val httpClient: HttpClient,
    private val streamClient: HttpClient,
    private val metadataClient: HttpClient?,
    private val credential: WifCredentialSource?,
    private val baseUrl: String,
    private val pollingSchedule: LongArray,
    private val clock: Clock,
) : AutoCloseable {

    private val log = config.logger
    private val observers = ObserverDispatch(config.observer, log)
    private val fileSecrets = FileSecretStore(log)
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        log.error("nexus: uncaught coroutine exception", throwable)
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + coroutineExceptionHandler)
    private val ttlMs = config.ttl.inWholeMilliseconds

    // A wxp_ key is public (browser); everything else is a backend key.
    private val keyType: String = if (config.apiKey?.startsWith("wxp_") == true) "pk" else "sk"

    // True when WIF is active - the SDK authenticates via a session JWT and must
    // NOT fall back to an empty API-key header if refresh fails.
    private val wifActive: Boolean get() = credential != null

    // Persisted from /v1/auth/token-exchange so frontend guards work even before/without sync service_kind.
    private val exchangedServiceKind = AtomicReference("")

    private data class Snapshot(
        val keyType: String,
        val serviceKind: String,
        val configs: Map<String, ConfigEntry>,
        val secrets: Map<String, SecretEntry>,
        val flags: Map<String, FlagEntry>,
        val etag: String?,
        val syncedAt: Long,
        val errors: List<SyncError> = emptyList(),
    ) {
        override fun toString(): String =
            "Snapshot(keyType=$keyType, serviceKind=$serviceKind, configs=${configs.size}, " +
                "secrets=${secrets.size}, flags=${flags.size}, errors=${errors.size}, etag=$etag, syncedAt=$syncedAt)"
    }

    private val snapshotRef = AtomicReference(
        Snapshot("sk", "", emptyMap(), emptyMap(), emptyMap(), null, clock.millis())
    )

    /** Epoch millis until which the background refresh waits while the environment is switched off. */
    private val environmentBackoffUntilMs = AtomicLong(0L)
    private val environmentWarned = AtomicBoolean(false)
    private val serviceLocked = AtomicBoolean(false)
    private val permanentSyncHalt = AtomicBoolean(false)

    /** Epoch millis until which the background refresh backs off after a 402. */
    private val billingBackoffUntilMs = AtomicLong(0L)
    private val authErrorBackoffUntilMs = AtomicLong(0L)
    private val rateLimitBackoffUntilMs = AtomicLong(0L)
    private val transientBackoffUntilMs = AtomicLong(0L)
    private val transientFailures = AtomicInteger(0)
    private val quarantineUntil = AtomicReference<Instant?>(null)

    private data class SessionState(val token: String, val expiry: Instant) {
        override fun toString(): String = "SessionState(expiry=$expiry, token=***)"
    }

    private val sessionState = AtomicReference<SessionState?>(null)
    private val sessionMutex = Mutex()
    private val lastForcedRefreshAtMs = AtomicLong(0L)
    private val forcedRefreshInFlight = AtomicBoolean(false)

    // One sync applies at a time, so two responses can never land out of order
    // and leave the older snapshot in the cache.
    private val syncMutex = Mutex()

    // Background refreshes coalesce: a burst of stream events produces one sync,
    // plus at most one follow-up for the events that arrived while it ran.
    private val refreshInFlight = AtomicBoolean(false)
    private val syncPending = AtomicBoolean(false)

    private val closed = AtomicBoolean(false)

    private val streamStatusFlow = MutableStateFlow(StreamStatus.DISCONNECTED)

    /** Live state of the update stream. */
    public val streamStatus: StateFlow<StreamStatus> = streamStatusFlow.asStateFlow()

    private val streamJob = AtomicReference<Job?>(null)
    private val streamLock = ReentrantLock()

    public companion object {
        /**
         * Creates a client and performs the initial sync.
         *
         * @param config validated here; an invalid option is rejected with the
         *   option and value named rather than coerced.
         * @param engine the Ktor engine to use. The SDK bundles none, so when
         *   this is null exactly one engine artifact must be on the classpath;
         *   if none is, [NexusNoHttpEngineException] names the dependency to
         *   add. Pass an engine to share an application's own configuration
         *   (proxy, TLS, connection pool).
         * @param metadataEngine engine for cloud metadata/IMDS calls. Defaults to
         *   a separate hardened client on the same engine type - it must never
         *   inherit an application proxy, which is why it is not simply the
         *   caller's own HTTP client.
         */
        public suspend fun create(
            config: NexusConfig,
            engine: HttpClientEngine? = null,
            metadataEngine: HttpClientEngine? = null,
        ): NexusClient = createInternal(config, engine, metadataEngine)

        /**
         * The real body of [create]. [credentialsDir], [clock] and [env] exist so
         * tests can point the developer credential at a temp directory, pin expiry
         * and supply the environment; they are internal so no override reaches the
         * public API.
         */
        internal suspend fun createInternal(
            config: NexusConfig,
            engine: HttpClientEngine? = null,
            metadataEngine: HttpClientEngine? = null,
            credentialsDir: Path? = null,
            clock: Clock = Clock.systemUTC(),
            env: EnvReader = systemEnvReader,
            engineFactory: HttpClientEngineFactory<*>? = null,
        ): NexusClient {
            val baseUrl = validate(config, env)
            val closedNetwork = resolveClosedNetwork(config, baseUrl, env)
            if (engine != null && closedNetwork.isActive) {
                throw NexusConfigException(
                    "engine",
                    "cannot inject a custom HttpClientEngine when closed-network proxy or caCertFile is configured",
                )
            }
            val pollingSchedule = resolvePollingSchedule(config.sseReconnectCooldown)
            val log = config.logger

            val httpClient = buildApiClient(engine, closedNetwork, engineFactory)
            val streamClient = try {
                buildStreamClient(engine, closedNetwork, engineFactory)
            } catch (e: Exception) {
                httpClient.close()
                throw e
            }

            // Resolve the WIF credential once. Most credentials produce an
            // exchange payload; the developer credential IS a session already
            // issued by `westyx dev setup`. A dedicated hardened metadata client
            // (no redirects, no proxy, short timeout) is lazily created only when
            // GCP/Azure IMDS calls or auto-detect probes actually need it.
            var metadataClient: HttpClient? = null
            var credential: WifCredentialSource? = null
            val wif = config.wif
            if (wif?.enabled == true) {
                val metadataClientProvider: () -> HttpClient = {
                    metadataClient ?: buildMetadataClient(metadataEngine).also { metadataClient = it }
                }
                try {
                    credential = resolveCredentialSource(
                        wif, baseUrl, WifClients(metadataClientProvider, EntraOptions(engine = engine)),
                        env = env, credentialsDir = credentialsDir, clock = clock, log = log,
                    )
                } catch (e: Exception) {
                    metadataClient?.close()
                    httpClient.close()
                    streamClient.close()
                    throw e
                }
            }

            val client = NexusClient(
                config, httpClient, streamClient, metadataClient, credential, baseUrl,
                pollingSchedule = pollingSchedule,
                clock = clock,
            )

            try {
                if (credential != null) client.refreshSession()
                client.syncWithLock(SyncTrigger.INITIAL)
            } catch (e: Exception) {
                client.close()
                throw if (e is CancellationException) e else NexusInitException(e)
            }

            log.info(
                "nexus: client ready (endpoint {}, keyType {}, ttl {}, wif {})",
                baseUrl, client.snapshotRef.get().keyType, config.ttl, wif?.enabled == true,
            )
            client.logStartupSummary()
            return client
        }

        /**
         * Resolves and validates every option once, here, so a mistake surfaces
         * at construction with its own name attached instead of days later as
         * unexplained load or a stalled stream. Returns the resolved endpoint.
         */
        private fun validate(config: NexusConfig, env: EnvReader): String {
            val baseUrl = resolveBaseUrl(config.baseUrl, env)
            if (config.ttl <= Duration.ZERO) {
                throw NexusConfigException("ttl", "must be greater than zero, got ${config.ttl}")
            }
            config.apiKey?.let {
                if (it.isBlank()) throw NexusConfigException("apiKey", "is blank; pass null to omit it entirely")
                if (it.any { ch -> ch.isISOControl() }) {
                    throw NexusConfigException("apiKey", "must not contain control characters")
                }
            }
            if (config.apiKey == null && config.wif?.enabled != true) {
                throw NexusConfigException("apiKey", "is required unless wif.enabled is true")
            }
            // Throws NexusConfigException naming the offending index.
            resolvePollingSchedule(config.sseReconnectCooldown)
            return baseUrl
        }
    }

    /** The startup record: the names the first sync delivered, never a value. */
    private fun logStartupSummary() {
        val snap = snapshotRef.get()
        log.info(startupSummary(snap.configs.keys, snap.secrets.keys, snap.flags.keys))
    }

    // ── reads ────────────────────────────────────────────────────────────────

    /**
     * The resources the last sync reported it did not deliver - empty when everything arrived.
     * Each reads as absent; see [NexusConfig.logSyncErrors].
     */
    public val syncErrors: List<SyncError> get() = snapshotRef.get().errors

    /**
     * Returns a string config, or [default] when the key is absent or holds a
     * type that is not a string.
     *
     * A JSON string is returned verbatim - including an intentionally empty one,
     * which is a value the service set and not a missing key. A JSON number or
     * boolean is rendered as its literal text; an object or array yields
     * [default], because there is no meaningful string for it. Use [getJson] for
     * composite values.
     */
    public fun getString(key: String, default: String): String {
        val primitive = readPrimitive(key) ?: return default
        return primitive.content
    }

    /** Returns the raw JSON value of a config, or null when the key is absent. */
    public fun getJson(key: String): JsonElement? {
        ensureFresh()
        return snapshotRef.get().configs[key]?.value
    }

    /**
     * Returns a boolean config, or [default] when the key is absent or its value
     * does not unambiguously denote a boolean.
     *
     * A JSON boolean is used directly; a JSON string is accepted when it reads
     * exactly `true` or `false`, because a config surface may store a boolean as
     * text. Anything else - `"yes"`, `1`, an object - is a type mismatch and
     * yields [default].
     */
    public fun getBoolean(key: String, default: Boolean): Boolean {
        val primitive = readPrimitive(key) ?: return default
        return primitive.content.trim().lowercase().toBooleanStrictOrNull() ?: default
    }

    /**
     * Returns an `Int` config, or [default] when the key is absent, the value is
     * not numeric, has a fractional part, or does not fit in 32 bits.
     *
     * `8.0` reads as `8`: JSON has a single number type, so a whole number is one
     * whether or not it was written with a decimal point. `8.5` does **not** read
     * as `8` - a value outside `Int` range and a fractional one are both
     * mismatches rather than something to truncate or saturate, because a wrong
     * number returned as if it were the configured one cannot be detected by the
     * caller. Use [getLong] for identifiers, amounts in minor units and
     * nanosecond timestamps, and [getDouble] for a genuine fraction.
     */
    public fun getInt(key: String, default: Int): Int {
        val raw = readPrimitive(key)?.content?.trim() ?: return default
        raw.toIntOrNull()?.let { return it }
        val exact = raw.toBigDecimalOrNull() ?: return default
        return try {
            exact.intValueExact()
        } catch (_: ArithmeticException) {
            log.warn("nexus: config \"{}\" {}", key, adviseNumericAccessor(exact, "an Int", "getLong"))
            default
        }
    }

    /**
     * Returns a `Long` config, or [default] when the key is absent, the value is
     * not numeric, has a fractional part, or does not fit in 64 bits.
     *
     * This is the accessor that survives the JSON large-integer problem: values
     * above 2^53 - ids, amounts in minor units, nanosecond timestamps - are
     * carried through exactly, because the SDK keeps the JSON number as text
     * until the caller names the type it wants.
     *
     * As with [getInt], `8.0` reads as `8` and `8.5` does not.
     */
    public fun getLong(key: String, default: Long): Long {
        val raw = readPrimitive(key)?.content?.trim() ?: return default
        raw.toLongOrNull()?.let { return it }
        val exact = raw.toBigDecimalOrNull() ?: return default
        return try {
            exact.longValueExact()
        } catch (_: ArithmeticException) {
            log.warn("nexus: config \"{}\" {}", key, adviseNumericAccessor(exact, "a Long", "getDouble"))
            default
        }
    }

    /**
     * Names which of the two mistakes a rejected number made.
     *
     * "Does not fit" sent a reader looking for a range problem when the value was
     * simply fractional, which is a different fix - the two are worth telling
     * apart in the one line the caller will see.
     */
    private fun adviseNumericAccessor(value: java.math.BigDecimal, typeWithArticle: String, wider: String): String =
        if (value.stripTrailingZeros().scale() > 0) {
            "is not a whole number; use getDouble"
        } else {
            "does not fit in $typeWithArticle; use $wider"
        }

    /** Returns a `Double` config, or [default] when absent, not numeric, or non-finite. */
    public fun getDouble(key: String, default: Double): Double {
        val raw = readPrimitive(key)?.content?.trim() ?: return default
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: default
    }

    /**
     * Returns whether a feature flag is active, or null when the flag does not
     * exist.
     *
     * [getFlag] collapses "absent" and "off" into one boolean, which is usually
     * what a caller wants but leaves no way to report a missing flag. The
     * OpenFeature provider uses this to distinguish the two.
     */
    public fun findFlag(key: String): Boolean? {
        ensureFresh()
        return snapshotRef.get().flags[key]?.isActive
    }

    /** Returns whether a feature flag is active, or [default] when it is absent. */
    public fun getFlag(key: String, default: Boolean = false): Boolean = findFlag(key) ?: default

    /** Returns a defensive copy of every config key and its JSON value in the current snapshot. */
    public fun getAllConfigs(): Map<String, JsonElement> {
        ensureFresh()
        return snapshotRef.get().configs.mapValues { (_, entry) -> entry.value }
    }

    /**
     * Returns every flag in the current snapshot with its active state.
     *
     * The map is a copy taken from one snapshot read, so iterating it cannot observe a
     * refresh happening underneath. Every other Westyx Nexus SDK exposes this; the
     * OpenFeature provider needs it to evaluate a user's whole flag set in one request
     * rather than one request per flag, and it is generally useful for a consumer
     * reporting which flags a service sees.
     */
    public fun getAllFlags(): Map<String, Boolean> {
        ensureFresh()
        return snapshotRef.get().flags.mapValues { (_, entry) -> entry.isActive }
    }

    /**
     * Whether this client holds a public (browser) key, and so must be refused
     * secret access.
     *
     * True if EITHER the key prefix or the backend's sync-reported `key_type`
     * says public: the guard refuses, so a key issued without the `wxp_` prefix
     * is still caught by the server's own classification rather than slipping
     * past a check that only trusted the prefix convention.
     */
    private fun isPublicKey(): Boolean = keyType == "pk" || snapshotRef.get().keyType == "pk"

    private fun isFrontendService(): Boolean =
        snapshotRef.get().serviceKind == "frontend" || exchangedServiceKind.get() == "frontend"

    /** Returns the value of a `text` secret. Backend keys only. */
    public fun getSecret(key: String): String {
        if (isPublicKey()) throw NexusPublicKeyException()
        ensureFresh()
        // Single read of the snapshot: checking kind and reading the value from
        // separate reads could pass the gate against a kind that's already stale.
        val snapshot = snapshotRef.get()
        if (snapshot.serviceKind == "frontend" || exchangedServiceKind.get() == "frontend") {
            throw NexusServiceKindMismatchException()
        }
        return snapshot.secrets[key]?.value ?: throw NexusSecretNotFoundException(key)
    }

    /**
     * Returns the filesystem path of a `file` secret, written `0600` in a
     * per-client `0700` directory. Backend keys only.
     *
     * The same service-kind gate as [getSecret] applies: a path is still the
     * secret's contents, so the frontend restriction cannot be bypassed by
     * asking for the file instead of the value.
     */
    public fun getSecretFilePath(key: String): String {
        if (isPublicKey()) throw NexusPublicKeyException()
        ensureFresh()
        if (isFrontendService()) throw NexusServiceKindMismatchException()
        return fileSecrets.pathFor(key) ?: throw NexusSecretNotFoundException(key)
    }

    /** When the cached snapshot was last confirmed current. */
    public fun syncedAt(): Instant = Instant.ofEpochMilli(snapshotRef.get().syncedAt)

    /**
     * How much longer the background refresh backs off after a 402, in millis.
     *
     * Exposed internally so the test suite can assert this is a **finite window**
     * rather than a latch. The distinction is the whole fix: a boolean "billing
     * overdue" flag could only be cleared by a sync, and the flag was what
     * stopped syncs from running, so the client served an ageing cache until the
     * process restarted.
     */
    internal fun billingBackoffRemainingMs(): Long =
        (billingBackoffUntilMs.get() - clock.millis()).coerceAtLeast(0L)

    /** The quarantine deadline currently in force, or null. Internal, for tests. */
    internal fun quarantinedUntil(): Instant? = quarantineUntil.get()

    private fun readPrimitive(key: String): JsonPrimitive? {
        ensureFresh()
        return snapshotRef.get().configs[key]?.value as? JsonPrimitive
    }

    // ── writes and remote calls ──────────────────────────────────────────────

    /** Evaluates A/B flags for one user. Requires the A/B add-on. */
    public suspend fun evaluateAB(
        keys: List<String>,
        userId: String,
        attributes: Map<String, String> = emptyMap(),
    ): Map<String, Boolean> {
        checkOpen()
        ensureSession()
        return httpClient.preparePost("$baseUrl$EVALUATE_AB_PATH") {
            applyAuth()
            contentType(ContentType.Application.Json)
            setBody(EvaluateABRequest(keys, userId, attributes))
        }.execute { resp ->
            if (!resp.status.isSuccess()) failRequest(OP_EVALUATE_AB, resp)
            resp.decodeBounded<EvaluateABResponse>(EVALUATE_AB_PATH, MAX_SMALL_BODY_BYTES).results
        }
    }

    /** Creates or updates a secret. Backend keys only. */
    public suspend fun setSecret(key: String, value: String, type: String = "text") {
        if (isPublicKey()) throw NexusPublicKeyException()
        if (isFrontendService()) throw NexusServiceKindMismatchException()
        checkOpen()
        validateSecretKey(key)
        require(type == "text" || type == "file") {
            "nexus: secret type must be \"text\" or \"file\""
        }
        ensureSession()
        httpClient.preparePost("$baseUrl$SECRETS_PATH") {
            applyAuth()
            contentType(ContentType.Application.Json)
            setBody(SetSecretRequest(key, value, type))
        }.execute { resp ->
            if (resp.status != HttpStatusCode.Created) failRequest("setSecret", resp)
        }
    }

    /** Deletes a secret and all its versions. Backend keys only. */
    public suspend fun deleteSecret(key: String) {
        if (isPublicKey()) throw NexusPublicKeyException()
        if (isFrontendService()) throw NexusServiceKindMismatchException()
        checkOpen()
        validateSecretKey(key)
        ensureSession()
        httpClient.prepareDelete("$baseUrl$SECRETS_PATH/${encodePathSegment(key)}") {
            applyAuth()
        }.execute { resp ->
            if (resp.status != HttpStatusCode.OK) failRequest("deleteSecret", resp)
        }
    }

    /** Deletes one version of a secret. Backend keys only. */
    public suspend fun deleteSecretVersion(key: String, version: Int) {
        if (isPublicKey()) throw NexusPublicKeyException()
        if (isFrontendService()) throw NexusServiceKindMismatchException()
        checkOpen()
        validateSecretKey(key)
        require(version > 0) { "nexus: secret version must be positive, got $version" }
        ensureSession()
        httpClient.prepareDelete("$baseUrl$SECRETS_PATH/${encodePathSegment(key)}") {
            applyAuth()
            parameter("version", version)
        }.execute { resp ->
            if (resp.status != HttpStatusCode.OK) failRequest("deleteSecretVersion", resp)
        }
    }

    private fun validateSecretKey(key: String) {
        require(
            key.isNotEmpty() &&
                key != "." &&
                key != ".." &&
                '/' !in key &&
                '\\' !in key &&
                key.none { it.isISOControl() }
        ) {
            "nexus: invalid secret key"
        }
    }

    /** Fetches the current snapshot now, regardless of the TTL. */
    public suspend fun sync() {
        checkOpen()
        syncWithLock(SyncTrigger.MANUAL)
    }

    // ── stream ───────────────────────────────────────────────────────────────

    /**
     * Opens the live-update stream. Idempotent: calling it while a stream is
     * already running leaves that stream alone rather than starting a second one
     * whose predecessor could no longer be stopped.
     */
    public fun connectStream() {
        streamLock.withLock {
            checkOpen()
            streamJob.get()?.let { existing ->
                if (existing.isActive) {
                    log.debug("nexus: connectStream() ignored - the stream is already running")
                    return
                }
            }
            streamJob.set(scope.launch { runStream() })
        }
    }

    /** Closes the live-update stream. The client keeps refreshing on its TTL. */
    public fun disconnectStream() {
        val jobToCancel = streamLock.withLock {
            streamStatusFlow.value = StreamStatus.DISCONNECTED
            streamJob.getAndSet(null)
        }
        jobToCancel?.cancel()
    }

    /**
     * Releases everything this client owns: the stream, both HTTP clients, the
     * WIF credential source and every materialised file secret. Idempotent, and
     * final - a closed client throws [NexusClosedException] rather than quietly
     * doing nothing.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val jobToCancel = streamLock.withLock {
            streamStatusFlow.value = StreamStatus.DISCONNECTED
            streamJob.getAndSet(null)
        }
        jobToCancel?.cancel()
        scope.cancel()
        httpClient.close()
        streamClient.close()
        metadataClient?.close()
        runCatching { credential?.close() }
        fileSecrets.close()
        log.debug("nexus: client closed")
    }

    private fun checkOpen() {
        if (closed.get()) throw NexusClosedException()
    }

    private fun setStreamStatus(status: StreamStatus) {
        streamLock.withLock {
            if (!closed.get()) streamStatusFlow.value = status
        }
    }

    // ── refresh scheduling ───────────────────────────────────────────────────

    private fun isBackgroundSyncBlocked(nowMs: Long): Boolean {
        if (closed.get() || serviceLocked.get() || permanentSyncHalt.get()) return true
        if (nowMs < billingBackoffUntilMs.get()) return true
        if (nowMs < authErrorBackoffUntilMs.get()) return true
        if (nowMs < environmentBackoffUntilMs.get()) return true
        if (nowMs < rateLimitBackoffUntilMs.get()) return true
        if (nowMs < transientBackoffUntilMs.get()) return true
        return quarantineUntil.get()?.let { clock.instant().isBefore(it) } == true
    }

    /**
     * Triggers a background refresh when the cached snapshot is past its TTL.
     *
     * Never blocks the caller and never throws: a read is served from cache
     * whatever the network is doing.
     */
    private fun ensureFresh() {
        val nowMs = clock.millis()
        if (isBackgroundSyncBlocked(nowMs)) return
        if (nowMs - snapshotRef.get().syncedAt < ttlMs) return
        launchCoalescedSync(SyncTrigger.READ)
    }

    /**
     * Runs one background sync, folding any trigger that arrives while it is in
     * flight into a single follow-up run without dropping wakeups at exit.
     */
    private fun launchCoalescedSync(trigger: SyncTrigger) {
        if (!acquireSyncSlot()) return
        val job = scope.launch {
            try {
                runCoalescedSyncLoop(trigger)
            } finally {
                releaseSyncSlot(trigger)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) refreshInFlight.set(false)
        }
    }

    private fun acquireSyncSlot(): Boolean {
        if (refreshInFlight.compareAndSet(false, true)) return true
        syncPending.set(true)
        // Dekker re-check: if the previous worker cleared refreshInFlight just before
        // we set syncPending, re-acquire so the pending wakeup cannot be lost.
        return refreshInFlight.compareAndSet(false, true)
    }

    private fun releaseSyncSlot(trigger: SyncTrigger) {
        refreshInFlight.set(false)
        if (syncPending.getAndSet(false) && !isBackgroundSyncBlocked(clock.millis())) {
            launchCoalescedSync(trigger)
        }
    }

    private suspend fun runCoalescedSyncLoop(trigger: SyncTrigger) {
        while (currentCoroutineContext().isActive) {
            syncPending.set(false)
            if (isBackgroundSyncBlocked(clock.millis())) return
            if (!attemptBackgroundSync(trigger)) return
            if (isBackgroundSyncBlocked(clock.millis()) || !syncPending.get()) return
            delay(SYNC_COALESCE_DELAY_MS)
        }
    }

    private suspend fun attemptBackgroundSync(trigger: SyncTrigger): Boolean = try {
        syncWithLock(trigger)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        recordSyncFailureBackoff(e)
        logBackgroundSyncFailure(trigger, e)
        false
    }

    private fun recordSyncFailureBackoff(e: Exception) {
        when (e) {
            is NexusBillingException,
            is NexusQuarantinedException,
            is NexusEnvironmentDisabledException,
            is NexusServiceLockedException,
            is NexusRateLimitedException -> Unit
            is NexusUnauthorizedException -> {
                if (wifActive) sessionState.set(null)
                authErrorBackoffUntilMs.set(clock.millis() + AUTH_ERROR_BACKOFF_MS)
            }
            is NexusNotFoundException -> authErrorBackoffUntilMs.set(clock.millis() + AUTH_ERROR_BACKOFF_MS)
            is NexusApiException -> {
                if (e.status == HttpStatusCode.Gone.value && e.code == TENANT_DELETED_CODE) {
                    permanentSyncHalt.set(true)
                } else {
                    advanceTransientBackoff()
                }
            }
            else -> advanceTransientBackoff()
        }
    }

    private fun advanceTransientBackoff() {
        val attempt = transientFailures.incrementAndGet().coerceAtMost(6)
        val backoffMs = minOf(INITIAL_BACKOFF_MS shl (attempt - 1), MAX_TRANSIENT_SYNC_BACKOFF_MS)
        transientBackoffUntilMs.set(clock.millis() + backoffMs)
    }

    private fun logBackgroundSyncFailure(trigger: SyncTrigger, e: Exception) {
        when (e) {
            is NexusBillingException ->
                log.warn("nexus: sync ({}) blocked by billing; serving cache and retrying later", trigger)
            is NexusQuarantinedException ->
                log.warn("nexus: sync ({}) quarantined until {}; serving cache", trigger, e.expiresAt)
            is NexusEnvironmentDisabledException ->
                log.debug("nexus: sync ({}) held - the environment is switched off", trigger)
            is NexusServiceLockedException ->
                log.debug("nexus: sync ({}) halted - the service is locked (423)", trigger)
            is NexusUnauthorizedException, is NexusNotFoundException ->
                log.warn("nexus: sync ({}) halted due to permanent error; serving cache", trigger, e)
            else ->
                log.warn("nexus: sync ({}) failed; serving cache", trigger, e)
        }
    }

    // ── sync ─────────────────────────────────────────────────────────────────

    private suspend fun syncWithLock(trigger: SyncTrigger) {
        syncMutex.withLock { syncLocked(trigger) }
    }

    private suspend fun syncLocked(trigger: SyncTrigger) {
        ensureSession()
        val previous = snapshotRef.get()
        httpClient.prepareGet("$baseUrl$SYNC_PATH") {
            applyAuth()
            previous.etag?.let { header(HttpHeaders.IfNoneMatch, it) }
        }.execute { resp ->
            if (resp.status == HttpStatusCode.NotModified) {
                snapshotRef.set(previous.copy(syncedAt = clock.millis()))
                onSyncSucceeded()
                log.debug("nexus: sync ({}) not modified", trigger)
                return@execute
            }
            if (resp.status != HttpStatusCode.OK) failRequest("sync", resp)

            val response = resp.decodeBounded<SyncResponse>(SYNC_PATH, MAX_SYNC_BYTES)
            val effectiveServiceKind = response.serviceKind?.takeIf { it.isNotBlank() }
                ?: exchangedServiceKind.get()
            val shouldMaterialiseSecrets = effectiveServiceKind != "frontend" &&
                keyType != "pk" &&
                response.keyType != "pk"
            withContext(Dispatchers.IO) {
                fileSecrets.apply(if (shouldMaterialiseSecrets) response.secrets else emptyMap())
            }
            val parsedErrors = parseSyncErrors(response.errors)
            snapshotRef.set(
                Snapshot(
                    keyType = response.keyType,
                    serviceKind = effectiveServiceKind,
                    configs = response.configs,
                    secrets = response.secrets,
                    flags = response.flags,
                    etag = resp.headers[HttpHeaders.ETag],
                    syncedAt = clock.millis(),
                    errors = parsedErrors,
                )
            )
            onSyncSucceeded()
            reportNewSyncErrors(previous.errors, parsedErrors)
            log.debug(
                "nexus: sync ({}) applied - {} configs, {} secrets, {} flags",
                trigger, response.configs.size, response.secrets.size, response.flags.size,
            )
        }
    }

    /** Any successful sync clears every suspended state. */
    private fun onSyncSucceeded() {
        billingBackoffUntilMs.set(0L)
        authErrorBackoffUntilMs.set(0L)
        rateLimitBackoffUntilMs.set(0L)
        transientBackoffUntilMs.set(0L)
        transientFailures.set(0)
        quarantineUntil.set(null)
        environmentBackoffUntilMs.set(0L)
        environmentWarned.set(false)
        serviceLocked.set(false)
        permanentSyncHalt.set(false)
    }

    private fun reportNewSyncErrors(previous: List<SyncError>, current: List<SyncError>) {
        if (!config.logSyncErrors) return
        val seen = previous.mapTo(HashSet()) { listOf(it.code, it.resourceType, it.key, it.secret) }
        current.filterNot { listOf(it.code, it.resourceType, it.key, it.secret) in seen }.forEach { e ->
            log.warn(
                oneLine(
                    "nexus: the server did not deliver a resource - code=${e.code} resource_type=${e.resourceType} " +
                        "key=${e.key}" + (e.secret?.let { " secret=$it" } ?: "") + " detail=${e.detail}"
                )
            )
        }
    }

    /** Holds the background refresh while the environment is switched off; warns once per episode. */
    private fun holdForDisabledEnvironment() {
        environmentBackoffUntilMs.set(clock.millis() + ENVIRONMENT_BACKOFF_MS)
        if (environmentWarned.compareAndSet(false, true)) {
            log.warn(
                "nexus: the environment is switched off in the Nexus console - serving the cached snapshot " +
                    "and retrying every {} minutes",
                ENVIRONMENT_BACKOFF_MS / 60_000L,
            )
        }
    }

    /** Halts background refreshes until a manual sync succeeds. */
    private fun holdForLockedService() {
        if (serviceLocked.compareAndSet(false, true)) {
            log.warn(
                "nexus: the service is locked in the Nexus console (HTTP 423) - serving the cached snapshot " +
                    "and halting background refreshes",
            )
        }
    }

    // ── errors ───────────────────────────────────────────────────────────────

    /**
     * The single status-to-exception mapping, shared by every endpoint.
     *
     * Per-call `when` blocks drifted: 429 mapped three different ways depending
     * on the method, and several endpoints mapped neither 402 nor 403 at all, so
     * the same server response surfaced as a different type - or as an untyped
     * message - depending on which call produced it.
     */
    private suspend fun failRequest(operation: String, resp: HttpResponse): Nothing {
        val failure = apiFailure(operation, resp)
        log.warn("nexus: {} failed with status {}", operation, resp.status.value)
        throw failure
    }

    /** The exception a refused request raises; also arms the throttle the status implies. */
    private suspend fun apiFailure(operation: String, resp: HttpResponse): NexusException {
        val body = readErrorBody(resp)
        val code = errorCode(body)
        return when (resp.status) {
            HttpStatusCode.Unauthorized -> NexusUnauthorizedException()
            HttpStatusCode.PaymentRequired -> {
                billingBackoffUntilMs.set(clock.millis() + BILLING_BACKOFF_MS)
                observers.notifyBillingOverdue()
                NexusBillingException()
            }
            HttpStatusCode.Forbidden -> forbidden(operation, code)
            HttpStatusCode.NotFound -> NexusNotFoundException()
            HttpStatusCode.Locked -> if (code == NexusServiceLockedException.CODE) {
                holdForLockedService()
                NexusServiceLockedException(operation)
            } else {
                NexusApiException(operation, resp.status.value, code)
            }
            HttpStatusCode.TooManyRequests -> rateLimitFailure(resp, body)
            else -> NexusApiException(operation, resp.status.value, code)
        }
    }

    private fun forbidden(operation: String, code: String?): NexusException = when {
        code == NexusEnvironmentDisabledException.CODE -> {
            holdForDisabledEnvironment()
            NexusEnvironmentDisabledException(operation)
        }
        operation == OP_EVALUATE_AB && code == AB_ADDON_NOT_ACTIVE_CODE -> NexusAbAddonNotAvailableException()
        else -> NexusForbiddenException(operation, code)
    }

    private fun rateLimitFailure(resp: HttpResponse, body: String?): NexusException {
        val quarantine = parseQuarantine(body)
        if (quarantine == null) {
            val waitMs = parseRetryAfterMs(resp.headers[HttpHeaders.RetryAfter], clock.instant())
                ?.coerceAtLeast(MIN_QUARANTINE_WAIT_MS)
                ?: MIN_QUARANTINE_WAIT_MS
            rateLimitBackoffUntilMs.set(clock.millis() + waitMs)
            return NexusRateLimitedException()
        }
        val expiresAt = clampQuarantine(quarantine.expiresAt, clock.instant())
        quarantineUntil.set(expiresAt)
        observers.notifyQuarantined(quarantine.reason, expiresAt)
        return NexusQuarantinedException(quarantine.reason, expiresAt)
    }

    // ── auth ─────────────────────────────────────────────────────────────────

    /**
     * Applies the auth header to a request.
     *
     * When WIF is active the SDK authenticates via the session JWT and must NOT
     * fall back to an empty/absent API-key header. If the session is missing or
     * expired here (refresh already attempted by [ensureSession]), fail closed -
     * unless the user explicitly configured a static API key alongside WIF,
     * which is the only sanctioned fallback.
     */
    private fun HttpRequestBuilder.applyAuth() {
        val state = sessionState.get()
        if (state != null && clock.instant().isBefore(state.expiry)) {
            header(HttpHeaders.Authorization, "Bearer ${state.token}")
            return
        }
        if (wifActive) {
            val apiKey = config.apiKey
            if (apiKey.isNullOrBlank()) throw NexusSessionExpiredException()
            header(HEADER_API_KEY, apiKey)
            return
        }
        config.apiKey?.let { header(HEADER_API_KEY, it) }
    }

    /**
     * Refreshes the WIF session before a request when it is missing or within
     * the pre-emptive refresh window. No-op when WIF is not active. Failures
     * propagate - the client fails closed rather than downgrading to API-key
     * authentication.
     */
    private suspend fun ensureSession() {
        if (!wifActive) return
        val current = sessionState.get()
        val threshold = clock.instant().plusSeconds(SESSION_REFRESH_WINDOW_SECONDS)
        if (current != null && threshold.isBefore(current.expiry)) return
        try {
            refreshSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            afterFailedRefresh(e)
        }
    }

    /**
     * A still-valid session carries the request, then the `apiKey`; a credential that is gone
     * or a service-level hold (423/403 environment_disabled) propagates at once, and otherwise
     * the session has expired.
     */
    private fun afterFailedRefresh(e: Exception) {
        if (e is NexusWifNotConfiguredException) throw e
        unwrapServiceControlException(e)?.let { throw it }
        val held = sessionState.get()
        val now = clock.instant()
        if (held != null && now.isBefore(held.expiry)) {
            log.warn(
                "nexus: WIF session refresh failed - using the current session until it expires ({}s left): {}",
                java.time.Duration.between(now, held.expiry).seconds, e.message,
            )
            return
        }
        if (!config.apiKey.isNullOrBlank()) {
            log.warn("nexus: WIF session refresh failed - falling back to the api key: {}", e.message)
            return
        }
        if (e is NexusSessionExpiredException) throw e
        throw NexusSessionExpiredException("nexus: WIF session expired and refreshing it failed", e)
    }

    private fun unwrapServiceControlException(e: Throwable): NexusException? {
        if (e is NexusServiceLockedException || e is NexusEnvironmentDisabledException) return e
        val cause = e.cause
        if (cause is NexusServiceLockedException || cause is NexusEnvironmentDisabledException) return cause
        return null
    }

    private suspend fun refreshSession(force: Boolean = false) {
        val source = credential ?: return
        sessionMutex.withLock {
            val nowMs = clock.millis()
            if (force) {
                val lastForced = lastForcedRefreshAtMs.get()
                if (lastForced != 0L && nowMs - lastForced < FORCED_REFRESH_COOLDOWN_MS) return
            } else {
                // Double-check: another coroutine may have refreshed while we waited.
                val current = sessionState.get()
                val threshold = clock.instant().plusSeconds(SESSION_REFRESH_WINDOW_SECONDS)
                if (current != null && threshold.isBefore(current.expiry)) return
            }
            when (source) {
                is WifCredentialSource.Exchange -> exchangeForSession(source)
                is WifCredentialSource.Session -> {
                    // The CLI already performed the exchange; this credential IS
                    // a session. Re-read it, so a developer who re-ran
                    // `westyx dev setup` is picked up without a restart.
                    val session = source.read()
                    sessionState.set(SessionState(session.token, session.expiresAt))
                    log.debug("nexus: developer WIF session loaded, valid until {}", session.expiresAt)
                }
            }
            authErrorBackoffUntilMs.set(0L)
            if (force) lastForcedRefreshAtMs.set(clock.millis())
        }
    }

    /** Called under [sessionMutex] by [refreshSession]. */
    private suspend fun exchangeForSession(source: WifCredentialSource.Exchange) {
        val body = source.payload()
        val exchange = httpClient.preparePost("$baseUrl$TOKEN_EXCHANGE_PATH") {
            // The exchange authenticates via the OIDC/aws_iam body, not an
            // auth header - do NOT call applyAuth() here (there is no session
            // yet, and fail-closed applyAuth would throw during bootstrap).
            contentType(ContentType.Application.Json)
            setBody(TextContent(body, ContentType.Application.Json))
        }.execute { resp ->
            if (!resp.status.isSuccess()) {
                if (resp.status == HttpStatusCode.Unauthorized) throw NexusUnauthorizedException()
                throw NexusWifTokenExchangeFailedException(
                    "nexus: token exchange returned ${resp.status.value}",
                    apiFailure("token-exchange", resp),
                )
            }
            resp.decodeBounded<TokenExchangeResponse>(TOKEN_EXCHANGE_PATH, MAX_SMALL_BODY_BYTES)
        }
        if (exchange.token.isBlank()) {
            throw NexusWifTokenExchangeFailedException("nexus: token exchange returned an empty session token")
        }
        // Guard expires_in. A missing/zero/negative value would set the
        // expiry in the past (immediately "expiring soon") and cause a tight
        // re-exchange loop; floor it. Also clamp absurd values.
        val ttlSeconds = exchange.expiresIn.toLong()
            .coerceAtLeast(MIN_SESSION_TTL_SECONDS)
            .coerceAtMost(MAX_SESSION_TTL_SECONDS)
        sessionState.set(SessionState(exchange.token, clock.instant().plusSeconds(ttlSeconds)))
        exchange.serviceKind?.takeIf { it.isNotBlank() }?.let { kind ->
            exchangedServiceKind.set(kind)
            snapshotRef.updateAndGet { snap -> if (snap.serviceKind.isEmpty()) snap.copy(serviceKind = kind) else snap }
        }
        // The token itself is never logged - only that one was obtained.
        log.debug("nexus: WIF session refreshed, valid for {}s", ttlSeconds)
        exchange.wifProvider?.let { raw ->
            val display = WifProvider.fromWire(raw)?.toString() ?: sanitizeServerToken(raw)
            log.debug("nexus: token exchange accepted provider {}", display)
        }
    }

    // ── stream implementation ────────────────────────────────────────────────

    private suspend fun runStream() {
        val backoff = StreamBackoff(pollingSchedule)

        while (currentCoroutineContext().isActive) {
            var transportError: Exception? = null
            var connectedForMs = 0L

            try {
                connectedForMs = connectAndReadStream()
            } catch (e: StreamControlException) {
                if (!handleStreamControl(e, backoff)) return
                continue
            } catch (_: NexusEnvironmentDisabledException) {
                handleStreamEnvironmentDisabled(backoff)
                continue
            } catch (_: NexusServiceLockedException) {
                handleStreamServiceLocked()
                return
            } catch (e: CancellationException) {
                setStreamStatus(StreamStatus.DISCONNECTED)
                observers.notifyDisconnected(null)
                throw e
            } catch (e: Exception) {
                transportError = e
            }

            awaitReconnect(transportError, connectedForMs, backoff)
        }
    }

    /** Handles a non-transport stream control signal; returns true to continue the loop, false to stop. */
    private suspend fun handleStreamControl(e: StreamControlException, backoff: StreamBackoff): Boolean = when (e) {
        is StreamQuarantinedException -> {
            setStreamStatus(StreamStatus.FALLBACK)
            observers.notifyQuarantined(e.reason, e.expiresAt)
            delay(maxOf(e.expiresAt.toEpochMilli() - clock.millis(), MIN_QUARANTINE_WAIT_MS))
            true
        }
        is StreamEnvironmentDisabledException -> {
            handleStreamEnvironmentDisabled(backoff)
            true
        }
        is StreamServiceLockedException -> {
            handleStreamServiceLocked()
            false
        }
        is StreamBillingOverdueException -> {
            setStreamStatus(StreamStatus.FALLBACK)
            observers.notifyDisconnected(NexusBillingException())
            log.warn("nexus: SSE blocked by billing (402); waiting {}ms", BILLING_BACKOFF_MS)
            delay(BILLING_BACKOFF_MS)
            true
        }
        is StreamAuthBackoffException -> {
            setStreamStatus(StreamStatus.FALLBACK)
            observers.notifyDisconnected(e.failure)
            val wait = maxOf(authErrorBackoffUntilMs.get() - clock.millis(), MIN_QUARANTINE_WAIT_MS)
            log.warn("nexus: SSE auth/endpoint error; waiting {}ms before reconnecting", wait, e.failure)
            delay(wait)
            true
        }
        is StreamPermanentFailureException -> {
            setStreamStatus(StreamStatus.FALLBACK)
            observers.notifyDisconnected(e.failure)
            log.warn("nexus: SSE halted due to permanent error; stopping stream reconnects", e.failure)
            false
        }
        is StreamShuttingDownException -> {
            setStreamStatus(StreamStatus.DISCONNECTED)
            observers.notifyDisconnected(null)
            log.info("nexus: SSE server shutting down (503); reconnecting in {}ms", e.retryAfterMs)
            delay(e.retryAfterMs)
            true
        }
        is StreamRateLimitedException -> {
            setStreamStatus(StreamStatus.FALLBACK)
            observers.notifyFallback(FALLBACK_REASON_RATE_LIMITED)
            observers.notifyDisconnected(null)
            delay(e.retryAfterMs)
            true
        }
    }

    private suspend fun handleStreamEnvironmentDisabled(backoff: StreamBackoff) {
        setStreamStatus(StreamStatus.FALLBACK)
        observers.notifyFallback(FALLBACK_REASON_ENVIRONMENT_DISABLED)
        observers.notifyDisconnected(null)
        val wait = backoff.cooldown()
        log.info("nexus: SSE refused - the environment is switched off; reconnecting in {}ms", wait)
        delay(wait)
    }

    private fun handleStreamServiceLocked() {
        setStreamStatus(StreamStatus.FALLBACK)
        observers.notifyFallback(FALLBACK_REASON_SERVICE_LOCKED)
        observers.notifyDisconnected(NexusServiceLockedException("stream"))
        log.warn("nexus: SSE refused - the service is locked (423); stopping stream reconnects")
    }

    /**
     * Handles one disconnect: reports it, resets the budget after a healthy
     * connection, and waits the backoff (or the TTL-polling interval once the
     * error budget is spent) before the loop reconnects.
     */
    private suspend fun awaitReconnect(transportError: Exception?, connectedForMs: Long, backoff: StreamBackoff) {
        setStreamStatus(StreamStatus.DISCONNECTED)
        observers.notifyDisconnected(transportError)
        if (transportError != null) {
            log.warn("nexus: SSE transport error", transportError)
        } else {
            log.info("nexus: SSE stream closed by the server after {}ms", connectedForMs)
        }

        if (connectedForMs >= STREAM_HEALTHY_MS) backoff.onHealthyConnection()

        val wait = backoff.nextWait()
        if (wait.fellBack) {
            setStreamStatus(StreamStatus.FALLBACK)
            observers.notifyFallback(FALLBACK_REASON_MAX_ERRORS)
            log.warn("nexus: SSE fell back to TTL polling; next attempt in {}ms", wait.delayMs)
        } else {
            observers.notifyReconnectAttempt(wait.attempt)
            log.debug("nexus: SSE reconnect attempt {} in {}ms", wait.attempt, wait.delayMs)
        }
        delay(wait.delayMs)
    }

    /** Returns how many milliseconds the stream stayed open after HTTP 200 text/event-stream, or 0L. */
    private suspend fun connectAndReadStream(): Long {
        // Refresh the session before opening the long-lived stream.
        ensureSession()
        var connectedForMs = 0L
        streamClient.prepareGet("$baseUrl$STREAM_PATH") {
            applyAuth()
            header(HttpHeaders.Accept, "text/event-stream")
            header(HttpHeaders.CacheControl, "no-cache")
        }.execute { response ->
            when (response.status) {
                HttpStatusCode.TooManyRequests -> {
                    val quarantine = readQuarantine(response)
                    if (quarantine != null) {
                        val clamped = clampQuarantine(quarantine.expiresAt, clock.instant())
                        quarantineUntil.set(clamped)
                        throw StreamQuarantinedException(quarantine.reason, clamped)
                    }
                    val retryAfterMs = parseRetryAfterMs(response.headers[HttpHeaders.RetryAfter], clock.instant())
                        ?.coerceAtLeast(MIN_QUARANTINE_WAIT_MS)
                        ?: MIN_QUARANTINE_WAIT_MS
                    rateLimitBackoffUntilMs.set(clock.millis() + retryAfterMs)
                    throw StreamRateLimitedException(retryAfterMs)
                }
                HttpStatusCode.OK -> {
                    val contentType = response.contentType()?.withoutParameters()
                    if (contentType != ContentType.Text.EventStream) {
                        throw NexusException(
                            "nexus: unexpected stream content-type: ${sanitizeServerToken(contentType?.toString().orEmpty())}"
                        )
                    }
                    val startedAt = clock.millis()
                    setStreamStatus(StreamStatus.CONNECTED)
                    observers.notifyConnected()
                    log.info("nexus: SSE stream connected")
                    try {
                        readEvents(response)
                    } finally {
                        connectedForMs = (clock.millis() - startedAt).coerceAtLeast(0L)
                    }
                }
                else -> throw classifyStreamError(response)
            }
        }
        return connectedForMs
    }

    private suspend fun classifyStreamError(response: HttpResponse): Exception {
        val failure = apiFailure("stream", response)
        return when {
            failure is NexusEnvironmentDisabledException -> StreamEnvironmentDisabledException()
            failure is NexusServiceLockedException -> StreamServiceLockedException()
            failure is NexusBillingException -> StreamBillingOverdueException()
            failure is NexusUnauthorizedException -> {
                if (wifActive) sessionState.set(null)
                authErrorBackoffUntilMs.set(clock.millis() + AUTH_ERROR_BACKOFF_MS)
                StreamAuthBackoffException(failure)
            }
            failure is NexusNotFoundException -> {
                authErrorBackoffUntilMs.set(clock.millis() + AUTH_ERROR_BACKOFF_MS)
                StreamAuthBackoffException(failure)
            }
            response.status == HttpStatusCode.Gone && failure is NexusApiException && failure.code == TENANT_DELETED_CODE -> {
                permanentSyncHalt.set(true)
                StreamPermanentFailureException(failure)
            }
            response.status == HttpStatusCode.ServiceUnavailable &&
                failure is NexusApiException && failure.code == SHUTTING_DOWN_CODE -> {
                val waitMs = parseRetryAfterMs(response.headers[HttpHeaders.RetryAfter], clock.instant())
                    ?.coerceAtLeast(SHUTTING_DOWN_DEFAULT_WAIT_MS)
                    ?: SHUTTING_DOWN_DEFAULT_WAIT_MS
                StreamShuttingDownException(waitMs)
            }
            else -> NexusException("nexus: unexpected stream status ${response.status.value}", failure)
        }
    }

    private suspend fun readEvents(response: HttpResponse) {
        val channel = response.bodyAsChannel()
        var currentEvent = ""
        var firstLine = true
        while (!channel.isClosedForRead) {
            // Bounded: a peer cannot stream one unterminated line forever. An
            // over-long line raises TooLongLineException and a line truncated by
            // a mid-message close raises EOFException; both are transport errors
            // and reconnect with backoff. A close exactly at a line boundary
            // returns null - that is the clean shutdown the loop reconnects from.
            val rawLine: String? = channel.readLineStrict(MAX_SSE_LINE_CHARS)
            if (rawLine == null) break
            val line = if (firstLine) {
                firstLine = false
                rawLine.removePrefix(UTF8_BOM.toString())
            } else {
                rawLine
            }
            when {
                line.isEmpty() -> {
                    dispatchEvent(currentEvent)
                    currentEvent = ""
                }
                line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                // `: ping` keepalive comments are consumed and ignored - reading
                // them is what keeps the socket idle deadline from firing.
                line.startsWith(":") -> Unit
            }
        }
    }

    private fun dispatchEvent(event: String) {
        when {
            event in SSE_EVENT_TYPES -> {
                observers.notifyEvent(event)
                launchCoalescedSync(SyncTrigger.EVENT)
            }
            event == "auth_expiring" -> {
                if (!forcedRefreshInFlight.compareAndSet(false, true)) return
                val job = scope.launch {
                    try {
                        refreshSession(force = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("nexus: pre-emptive WIF session refresh failed; will retry on the next call", e)
                    } finally {
                        forcedRefreshInFlight.set(false)
                    }
                }
                job.invokeOnCompletion { cause ->
                    if (cause != null) forcedRefreshInFlight.set(false)
                }
            }
        }
    }

    private fun encodePathSegment(segment: String): String = segment.encodeURLPathPart()
}

/**
 * The stream's failure budget and reconnect schedule.
 *
 * A connection healthy for [STREAM_HEALTHY_MS] resets the budget; each disconnect
 * advances the backoff, and once [MAX_STREAM_ERRORS] is reached the client falls
 * back to TTL polling on the configured schedule.
 */
private class StreamBackoff(
    private val pollingSchedule: LongArray,
    private val applyJitter: (Long) -> Long = ::jitteredDelayMs,
) {
    private var failures = 0
    private var backoffMs = INITIAL_BACKOFF_MS
    private var pollingAttempts = 0

    fun onHealthyConnection() {
        failures = 0
        backoffMs = INITIAL_BACKOFF_MS
        pollingAttempts = 0
    }

    /** The next cooldown step; the attempt after it starts the budget and the backoff afresh. */
    fun cooldown(): Long {
        failures = 0
        backoffMs = INITIAL_BACKOFF_MS
        return pollingScheduleAt(pollingSchedule, pollingAttempts++)
    }

    /** Advances the failure budget and returns the next wait to observe. */
    fun nextWait(): Wait {
        failures++
        if (failures >= MAX_STREAM_ERRORS) {
            return Wait(cooldown(), fellBack = true, attempt = 0)
        }
        val wait = applyJitter(backoffMs)
        backoffMs = minOf(backoffMs * 2, MAX_BACKOFF_MS)
        return Wait(wait, fellBack = false, attempt = failures)
    }

    /** [fellBack] means TTL polling; [attempt] counts a normal reconnect from 1. */
    data class Wait(val delayMs: Long, val fellBack: Boolean, val attempt: Int)
}

private fun jitteredDelayMs(baseMs: Long): Long =
    (baseMs * (BACKOFF_JITTER_MIN + Random.nextDouble() * BACKOFF_JITTER_RANGE)).toLong().coerceAtLeast(1L)

/** Parses an HTTP `Retry-After` header (delta-seconds or RFC 1123 HTTP-date), clamped to [0, MAX_QUARANTINE_MS]. */
internal fun parseRetryAfterMs(headerValue: String?, now: Instant): Long? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val seconds = trimmed.toLongOrNull()
    if (seconds != null) {
        return when {
            seconds <= 0L -> 0L
            seconds >= MAX_RETRY_AFTER_SECONDS -> MAX_QUARANTINE_MS
            else -> seconds * 1_000L
        }
    }
    val date = runCatching { ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
        .getOrNull() ?: return null
    val deltaMs = java.time.Duration.between(now, date).toMillis()
    return deltaMs.coerceIn(0L, MAX_QUARANTINE_MS)
}

private data class QuarantineInfo(val reason: String, val expiresAt: Instant)

/** Parses a quarantine error body, bounded while reading. */
private suspend fun readQuarantine(resp: HttpResponse): QuarantineInfo? = parseQuarantine(readErrorBody(resp))

/** An error body read up to a bounded [MAX_ERROR_BODY_BYTES] prefix so large bodies remain inspectable. */
private suspend fun readErrorBody(resp: HttpResponse): String? =
    catchingExceptCancellation { resp.readBoundedPrefix(MAX_ERROR_BODY_BYTES) }

/** The body's `error` code; null for a missing, non-JSON or code-less body. */
private fun errorCode(body: String?): String? {
    if (body.isNullOrEmpty()) return null
    val root = runCatching { nexusJson.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
    return (root["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
}

private fun parseQuarantine(body: String?): QuarantineInfo? {
    if (body == null) return null
    return runCatching {
        val parsed = nexusJson.decodeFromString(QuarantineBody.serializer(), body)
        if (parsed.error != "quarantined") {
            null
        } else {
            QuarantineInfo(
                sanitizeServerToken(parsed.reason),
                OffsetDateTime.parse(parsed.expiresAt.trim()).toInstant(),
            )
        }
    }.getOrNull()
}

private sealed class StreamControlException(cause: Throwable? = null) : Exception(cause)
private class StreamQuarantinedException(val reason: String, val expiresAt: Instant) : StreamControlException()
private class StreamRateLimitedException(val retryAfterMs: Long) : StreamControlException()
private class StreamEnvironmentDisabledException : StreamControlException()
private class StreamServiceLockedException : StreamControlException()
private class StreamBillingOverdueException : StreamControlException()
private class StreamAuthBackoffException(val failure: NexusException) : StreamControlException(failure)
private class StreamPermanentFailureException(val failure: NexusException) : StreamControlException(failure)
private class StreamShuttingDownException(val retryAfterMs: Long) : StreamControlException()

/** Sorted, capped at [STARTUP_NAMES_LIMIT] with a `+N more` entry, on one line. */
internal fun startupNames(keys: Collection<String>): String {
    val names = keys.sorted()
    val listed = names.take(STARTUP_NAMES_LIMIT).toMutableList()
    if (names.size > STARTUP_NAMES_LIMIT) listed += "+${names.size - STARTUP_NAMES_LIMIT} more"
    return oneLine(listed.joinToString(", "))
}

internal fun startupSummary(configs: Collection<String>, secrets: Collection<String>, flags: Collection<String>): String =
    "nexus: client loaded configs=[${startupNames(configs)}] secrets=[${startupNames(secrets)}] flags=[${startupNames(flags)}]"

private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
private val UNSAFE_LINE_SEPARATORS = setOf('\u0085', '\u2028', '\u2029')

/** Server-supplied text reaches the logger as one sanitized record with no control or ANSI escapes. */
internal fun oneLine(text: String): String {
    val stripped = ANSI_ESCAPE_REGEX.replace(text, "")
    val out = StringBuilder(stripped.length)
    for (ch in stripped) {
        if (ch.isISOControl() || ch in UNSAFE_LINE_SEPARATORS) {
            out.append(' ')
        } else {
            out.append(ch)
        }
    }
    return out.toString()
}

private const val MAX_URL_IN_MESSAGE = 128
