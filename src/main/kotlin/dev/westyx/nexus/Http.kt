package dev.westyx.nexus

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import java.util.Properties

/**
 * HTTP plumbing shared by the client and the WIF providers.
 *
 * Three clients exist, and they are deliberately not one:
 *
 *  - the **API client** - short request timeout, JSON content negotiation;
 *  - the **stream client** - no request timeout (an SSE response never ends on
 *    its own) but a socket idle deadline, so a connection silently dropped by a
 *    load balancer is detected instead of reading as healthy forever;
 *  - the **metadata client** - no redirects, no proxy, a two-second timeout, for
 *    link-local IMDS calls.
 *
 * That last one is why the SDK takes an engine rather than a caller-supplied
 * `HttpClient`: a metadata request must never inherit an application's proxy,
 * and a single injected client cannot express all three configurations.
 */

/** Request timeout for ordinary API calls. */
internal const val API_TIMEOUT_MS: Long = 10_000L

/** Connection-establishment deadline. Applies to the stream too. */
internal const val CONNECT_TIMEOUT_MS: Long = 10_000L

/**
 * Idle deadline for the SSE stream: the longest gap between two reads before the
 * connection is treated as dead.
 *
 * The backend writes an SSE `: ping` comment every 30 seconds, and the read loop
 * consumes those comments, so any live connection resets this timer three times
 * over. A connection reaped by an intermediary produces no bytes at all and is
 * therefore detected within 90 seconds, rather than being held open forever.
 */
internal const val STREAM_IDLE_TIMEOUT_MS: Long = 90_000L

/** Cap on a `/v1/sync` payload. Generous - a large project's full snapshot. */
internal const val MAX_SYNC_BYTES: Long = 8L * 1024L * 1024L

/** Cap on a small JSON response (AB evaluation, token exchange). */
internal const val MAX_SMALL_BODY_BYTES: Long = 256L * 1024L

/** Cap on an error body the SDK inspects (the quarantine payload). */
internal const val MAX_ERROR_BODY_BYTES: Long = 4L * 1024L

/** Cap on a metadata/IMDS response. These are tiny JWTs. */
internal const val MAX_METADATA_BYTES: Long = 64L * 1024L

/** Standardized SDK telemetry header sent on all Nexus HTTP and SSE requests. */
internal const val HEADER_SDK_VERSION: String = "X-Nexus-SDK"

internal val SDK_VERSION: String = loadSdkVersion()

internal val SDK_HEADER_VALUE: String = "kotlin/$SDK_VERSION"

private fun loadSdkVersion(): String {
    val stream = NexusClient::class.java.getResourceAsStream("/dev/westyx/nexus/sdk-version.properties")
    if (stream != null) {
        val props = Properties()
        runCatching { stream.use { props.load(it) } }
        props.getProperty("version")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return NexusClient::class.java.`package`?.implementationVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: "0.0.0-local"
}

internal val nexusJson: Json = Json {
    ignoreUnknownKeys = true
}

/**
 * Runs [block], returning null on any failure EXCEPT a [CancellationException],
 * which is rethrown so the coroutine stays cooperatively cancellable. This is the
 * safe form of `runCatching { suspendCall() }.getOrNull()`, whose swallowing of
 * cancellation would leave a cancelled coroutine running.
 */
internal suspend fun <T> catchingExceptCancellation(block: suspend () -> T): T? =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

/**
 * Builds an [HttpClient] on the given engine, or on the one Ktor finds on the
 * classpath when [engine] is null.
 *
 * Ktor's classpath resolution throws a bare `IllegalStateException` naming none
 * of the things a consumer would need to do about it; this translates that into
 * [NexusNoHttpEngineException], which names the Gradle line to add.
 */
internal fun newHttpClient(
    engine: HttpClientEngine?,
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = newHttpClient(engine = engine, engineFactory = null, block = block)

internal fun newHttpClient(
    engine: HttpClientEngine?,
    engineFactory: HttpClientEngineFactory<*>?,
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient =
    when {
        engine != null -> HttpClient(engine, block)
        engineFactory != null -> HttpClient(engineFactory, block)
        else -> try {
            HttpClient(block)
        } catch (e: IllegalStateException) {
            throw NexusNoHttpEngineException(e)
        } catch (e: java.util.ServiceConfigurationError) {
            // A malformed or half-present engine artifact fails in the
            // ServiceLoader rather than in Ktor's own check.
            throw NexusNoHttpEngineException(e)
        }
    }

/** The client used for ordinary API calls. */
internal fun buildApiClient(
    engine: HttpClientEngine?,
    closedNetwork: ResolvedClosedNetwork = ResolvedClosedNetwork.DISABLED,
    engineFactory: HttpClientEngineFactory<*>? = null,
): HttpClient = newHttpClient(
    engine = engine,
    engineFactory = engineFactory,
    block = {
        // Every request carries a credential (API key or session JWT), so a redirect
        // to another origin must not be chased - it would resend the header there.
        followRedirects = false
        if (closedNetwork.isActive) {
            engine { configureClosedNetworkEngine(this, closedNetwork) }
        }
        install(DefaultRequest) {
            header(HEADER_SDK_VERSION, SDK_HEADER_VALUE)
        }
        install(ContentNegotiation) { json(nexusJson) }
        install(HttpTimeout) {
            requestTimeoutMillis = API_TIMEOUT_MS
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
        }
    },
)

/**
 * The client used for the SSE stream.
 *
 * `requestTimeoutMillis` is deliberately left unset: a stream response is
 * open-ended, and a request deadline would tear down a perfectly healthy
 * connection on a fixed schedule. Liveness is instead enforced by
 * `socketTimeoutMillis` - the maximum gap between two reads - which is the
 * deadline that actually distinguishes "quiet" from "gone". The connect
 * deadline stays in place; lifting the read deadline must not lift that too.
 */
internal fun buildStreamClient(
    engine: HttpClientEngine?,
    closedNetwork: ResolvedClosedNetwork = ResolvedClosedNetwork.DISABLED,
    engineFactory: HttpClientEngineFactory<*>? = null,
): HttpClient = newHttpClient(
    engine = engine,
    engineFactory = engineFactory,
    block = {
        // The stream request carries the same credential; refuse a redirect for the
        // same reason the API client does.
        followRedirects = false
        if (closedNetwork.isActive) {
            engine { configureClosedNetworkEngine(this, closedNetwork) }
        }
        install(DefaultRequest) {
            header(HEADER_SDK_VERSION, SDK_HEADER_VALUE)
        }
        install(ContentNegotiation) { json(nexusJson) }
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            socketTimeoutMillis = STREAM_IDLE_TIMEOUT_MS
        }
    },
)

/**
 * Reads a response body with a hard size cap.
 *
 * The cap is applied twice: once against `Content-Length` when the server
 * declares one, and once while reading, so a chunked response that lies about
 * its size is still bounded. Exceeding the cap raises
 * [NexusResponseTooLargeException] - it never yields a truncated document,
 * because a truncated JSON body that happens to parse is worse than an error.
 */
internal suspend fun HttpResponse.readBounded(endpoint: String, maxBytes: Long): String {
    contentLength()?.let { declared ->
        if (declared > maxBytes) throw NexusResponseTooLargeException(endpoint, maxBytes)
    }
    // Read at most one byte beyond the cap: enough to know the body was too big,
    // without buffering whatever else the peer wanted to send.
    val bytes = bodyAsChannelBoundedBytes(maxBytes + 1)
    if (bytes.size.toLong() > maxBytes) throw NexusResponseTooLargeException(endpoint, maxBytes)
    return bytes.toString(Charsets.UTF_8)
}

/**
 * Decodes a bounded response body.
 *
 * Decoding happens on the assembled byte array rather than per chunk, so a
 * multi-byte UTF-8 sequence split across a transport chunk boundary decodes
 * correctly instead of turning into replacement characters inside a document
 * that still parses.
 */
internal suspend inline fun <reified T> HttpResponse.decodeBounded(endpoint: String, maxBytes: Long): T =
    nexusJson.decodeFromString(readBounded(endpoint, maxBytes))

/** Reads up to [maxBytes] from the response body as a bounded UTF-8 prefix, never failing on overflow. */
internal suspend fun HttpResponse.readBoundedPrefix(maxBytes: Long): String =
    bodyAsChannelBoundedBytes(maxBytes).toString(Charsets.UTF_8)

/** Reads at most [limit] bytes from the response channel. */
private suspend fun HttpResponse.bodyAsChannelBoundedBytes(limit: Long): ByteArray =
    bodyAsChannel().readRemaining(limit).readByteArray()
