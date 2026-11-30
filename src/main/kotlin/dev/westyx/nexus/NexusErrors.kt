package dev.westyx.nexus

import java.time.Instant

/** Base type for every error the SDK raises. */
public open class NexusException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * A [NexusConfig] value was rejected at construction. The message names the
 * option, the offending value and, for a list option, the index - so the cause
 * is in the exception rather than in a later symptom.
 */
public class NexusConfigException(option: String, detail: String) :
    NexusException("nexus: invalid configuration for \"$option\": $detail")

/** The initial sync (or the initial WIF exchange) failed, so no client was created. */
public class NexusInitException(cause: Throwable? = null) :
    NexusException("nexus: initial sync failed", cause)

/** The client has been closed; create a new one. */
public class NexusClosedException :
    NexusException("nexus: client is closed")

public class NexusUnauthorizedException :
    NexusException("nexus: unauthorized - invalid API key or endpoint mismatch")

/**
 * The API answered with a status no more specific exception describes.
 *
 * [status] is the HTTP status, [code] the server's `error` code when the body carried one - read
 * from a bounded prefix of the body, never the body text - and [operation] the call that was refused.
 */
public open class NexusApiException(
    public val operation: String,
    public val status: Int,
    public val code: String?,
    message: String = "nexus: $operation failed: HTTP $status" +
        (code?.let { " (${sanitizeServerToken(it)})" } ?: ""),
) : NexusException(message)

/** HTTP 403 for anything but a switched-off environment: this key may not perform the operation. */
public class NexusForbiddenException(operation: String = "", code: String? = null) : NexusApiException(
    operation, 403, code,
    "nexus: forbidden - this key is not permitted to perform that operation" +
        (code?.let { " (${sanitizeServerToken(it)})" } ?: ""),
)

/**
 * The environment this service runs in is switched off in the console (`403 environment_disabled`).
 * Not a credential problem: the key stays valid and requests succeed again once it is switched back
 * on. While it holds, the background refresh and the stream wait five minutes between attempts.
 */
public class NexusEnvironmentDisabledException(operation: String) : NexusApiException(
    operation, 403, CODE, "nexus: $operation refused - the environment is switched off in the Nexus console",
) {
    public companion object {
        /** The server's code for a switched-off environment. */
        public const val CODE: String = "environment_disabled"
    }
}

/**
 * The service is locked down in the Nexus console (`423 service_locked`).
 * Background refreshes and the SSE stream stop immediately until unlocked.
 */
public class NexusServiceLockedException(operation: String) : NexusApiException(
    operation, 423, CODE, "nexus: $operation refused - the service is locked in the Nexus console",
) {
    public companion object {
        /** The server's code for a locked service. */
        public const val CODE: String = "service_locked"
    }
}

public class NexusNotFoundException :
    NexusException("nexus: resource not found")

public class NexusPublicKeyException :
    NexusException("nexus: secrets are not accessible with a public (wxp_) key")

public class NexusSecretNotFoundException(key: String) :
    NexusException("nexus: secret not found in cache: \"${key.take(MAX_KEY_IN_MESSAGE)}\"")

public class NexusBillingException :
    NexusException("nexus: payment required - tenant has overdue invoices")

public class NexusServiceKindMismatchException :
    NexusException("nexus: secrets are not allowed on frontend services")

/**
 * A response body exceeded the SDK's size cap and was rejected.
 *
 * The cap is enforced while reading, so an oversized body is never buffered in
 * full and never reaches the parser as a truncated document.
 */
public class NexusResponseTooLargeException(endpoint: String, limitBytes: Long) :
    NexusException("nexus: $endpoint response exceeded the $limitBytes byte limit")

/**
 * No HTTP engine is available. Ktor deliberately ships its engines separately;
 * the SDK does not bundle one, so the application chooses.
 */
public class NexusNoHttpEngineException(cause: Throwable? = null) : NexusException(
    "nexus: no Ktor HTTP client engine found on the classpath. Add exactly one engine - for example " +
        "implementation(\"io.ktor:ktor-client-cio:<ktor-version>\") - or pass one explicitly with " +
        "NexusClient.create(config, engine = OkHttp.create()). The SDK does not bundle an engine so that " +
        "an application already using one does not end up carrying two.",
    cause,
)

public class NexusWifNotConfiguredException(
    message: String = "nexus: workload identity federation is not configured for this environment",
) : NexusException(message)

/** The token exchange failed; for a refused exchange the [cause] is the [NexusApiException]. */
public class NexusWifTokenExchangeFailedException(message: String, cause: Throwable? = null) :
    NexusException(message, cause)

/**
 * The WIF session has expired and could not be renewed - the refresh failed and no `apiKey` is
 * configured to fall back to. The refresh error is the [cause].
 */
public class NexusSessionExpiredException @JvmOverloads constructor(
    message: String = "nexus: WIF session token expired and refresh failed",
    cause: Throwable? = null,
) : NexusException(message, cause)

public class NexusAbAddonNotAvailableException :
    NexusException("nexus: AB testing add-on is not active for this project")

public class NexusRateLimitedException :
    NexusException("nexus: rate limit exceeded - too many requests")

/**
 * The backend quarantined the service. [expiresAt] is already clamped to at most
 * 24 hours from now, so it is a bound a caller can schedule against.
 */
public class NexusQuarantinedException(public val reason: String, public val expiresAt: Instant) :
    NexusException("nexus: service quarantined until $expiresAt (reason: ${sanitizeServerToken(reason)})")

/** Cap on how much of a caller-supplied key is echoed into an error message. */
private const val MAX_KEY_IN_MESSAGE = 128

/** Cap on server-supplied codes/reasons echoed into error messages and logs. */
internal const val MAX_SERVER_TOKEN_LENGTH = 128

internal fun sanitizeServerToken(text: String): String =
    oneLine(text).take(MAX_SERVER_TOKEN_LENGTH)
