package dev.westyx.nexus

import java.time.Instant

/**
 * Optional callbacks describing the live-update stream's state.
 *
 * Every method has a no-op default, so an implementation overrides only what it
 * cares about. Callbacks are invoked from the SDK's own coroutine scope on
 * [kotlinx.coroutines.Dispatchers.IO].
 *
 * **A callback that throws cannot damage the SDK.** Every invocation goes
 * through a single guarded dispatcher that absorbs the exception and reports it
 * through [NexusConfig.logger] at warn level, so a faulty observer degrades to
 * "no notifications" rather than killing the stream. Keep the work short - the
 * dispatcher is on the SDK's stream path, so a blocking callback delays event
 * processing.
 */
public interface NexusObserver {
    /** The SSE stream connected and the server accepted the subscription. */
    public fun onConnected() { /* no-op default; an observer overrides only the callbacks it needs */ }

    /**
     * The SSE stream ended. [cause] is the transport error when one occurred, or
     * null for a clean server-side close (a deploy, or WIF session expiry).
     */
    public fun onDisconnected(cause: Throwable?) { /* no-op default; an observer overrides only the callbacks it needs */ }

    /** A change event arrived; [name] is the server's event type. */
    public fun onEvent(name: String) { /* no-op default; an observer overrides only the callbacks it needs */ }

    /** A reconnect is about to be attempted; [attempt] counts from 1. */
    public fun onReconnectAttempt(attempt: Int) { /* no-op default; an observer overrides only the callbacks it needs */ }

    /**
     * The stream gave up for now and the client fell back to TTL polling.
     * [reason] is one of [FALLBACK_REASON_MAX_ERRORS], [FALLBACK_REASON_RATE_LIMITED] or
     * [FALLBACK_REASON_ENVIRONMENT_DISABLED].
     */
    public fun onFallback(reason: String) { /* no-op default; an observer overrides only the callbacks it needs */ }

    /**
     * The service was quarantined by the backend. [expiresAt] is the clamped
     * end of the quarantine window - the SDK never honours a value further than
     * 24 hours out, so this is a bound the caller can act on.
     */
    public fun onQuarantined(reason: String, expiresAt: Instant) { /* no-op default; an observer overrides only the callbacks it needs */ }

    /**
     * The backend reported the tenant's billing as overdue (HTTP 402). The
     * client keeps serving its cached values and retries on a slow schedule
     * until a sync succeeds.
     */
    public fun onBillingOverdue() { /* no-op default; an observer overrides only the callbacks it needs */ }
}

/** The default observer: every callback is a no-op. */
public object NoopNexusObserver : NexusObserver

/** [NexusObserver.onFallback] reason: the transport-error budget was exhausted. */
public const val FALLBACK_REASON_MAX_ERRORS: String = "max-errors"

/** [NexusObserver.onFallback] reason: the backend rate-limited the stream. */
public const val FALLBACK_REASON_RATE_LIMITED: String = "rate-limited"

/** The environment is switched off in the console; the stream retries on the cooldown schedule. */
public const val FALLBACK_REASON_ENVIRONMENT_DISABLED: String = "environment-disabled"

/** The service is locked down in the console (HTTP 423); the stream stops reconnecting. */
public const val FALLBACK_REASON_SERVICE_LOCKED: String = "service-locked"
