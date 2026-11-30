package dev.westyx.nexus

import dev.westyx.nexus.wif.WifConfig
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Configuration for a [NexusClient].
 *
 * Every field is validated once, at [NexusClient.create], and a rejected value
 * names itself in the error - the SDK never quietly coerces a mistake into a
 * working-but-wrong setting.
 */
public data class NexusConfig(
    /**
     * The service endpoint, e.g. `https://my-service.westyx.dev`. Must be https;
     * plain http is accepted only for localhost/loopback, because the API key,
     * the workload OIDC token and the session JWT all travel on every request.
     *
     * Left empty, the endpoint is read from [SERVICE_ENDPOINT_ENV] when the
     * client is created - `westyx dev run` sets it for the script's service.
     */
    val baseUrl: String = "",
    /**
     * The service API key (`wxs_`/`wxm_` for backend services, `wxp_` for
     * browser/public use). Optional when [wif] is enabled.
     */
    val apiKey: String? = null,
    /**
     * How long a cached snapshot is served before a read triggers a background
     * refresh. Must be positive.
     */
    val ttl: Duration = 60.seconds,
    /** Workload Identity Federation. Null or disabled means static API-key auth. */
    val wif: WifConfig? = null,
    /** Live-update stream callbacks. See [NexusObserver]. */
    val observer: NexusObserver = NoopNexusObserver,
    /**
     * Schedule for reconnecting SSE after falling back to TTL polling.
     * Unit: minutes. null = [5, 10, 20, 40, 60] minutes. Single element = fixed.
     * Multi-element = custom schedule (stays at last value). Values below 1 are
     * rejected rather than clamped, so a typo surfaces at construction instead
     * of as an unexplained reconnect rate weeks later.
     */
    val sseReconnectCooldown: IntArray? = null,
    /**
     * Where the SDK writes its diagnostics. Defaults to the SLF4J logger named
     * `dev.westyx.nexus`.
     *
     * SLF4J is a no-op unless the application binds a backend, so the default
     * stays silent in a consumer that has not asked for logging. No log record
     * ever carries a secret value, an API key, a session JWT or a workload OIDC
     * token - `LoggingSecretLeakTest` enforces that.
     */
    val logger: Logger = LoggerFactory.getLogger("dev.westyx.nexus"),
    /**
     * Whether each resource the server reports it did not deliver is logged as a warning, once,
     * when it first appears. [NexusClient.syncErrors] lists them either way.
     */
    val logSyncErrors: Boolean = true,
) {
    public companion object {
        /** The environment variable an empty [baseUrl] falls back to. */
        public const val SERVICE_ENDPOINT_ENV: String = "WESTYX_SERVICE_ENDPOINT"
    }

    // IntArray has identity equals/hashCode, so the generated data-class members
    // would compare two configs with equal schedules as different.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NexusConfig) return false
        return baseUrl == other.baseUrl &&
            apiKey == other.apiKey &&
            ttl == other.ttl &&
            wif == other.wif &&
            observer == other.observer &&
            logger == other.logger &&
            logSyncErrors == other.logSyncErrors &&
            sseReconnectCooldown.contentEquals(other.sseReconnectCooldown)
    }

    override fun hashCode(): Int {
        var result = baseUrl.hashCode()
        result = 31 * result + (apiKey?.hashCode() ?: 0)
        result = 31 * result + ttl.hashCode()
        result = 31 * result + (wif?.hashCode() ?: 0)
        result = 31 * result + observer.hashCode()
        result = 31 * result + logger.hashCode()
        result = 31 * result + logSyncErrors.hashCode()
        result = 31 * result + (sseReconnectCooldown?.contentHashCode() ?: 0)
        return result
    }

    /** Redacts the API key - a config is often logged or printed while debugging. */
    override fun toString(): String =
        "NexusConfig(baseUrl=$baseUrl, apiKey=${if (apiKey.isNullOrEmpty()) "null" else "***"}, " +
            "ttl=$ttl, wif=$wif, observer=${observer::class.simpleName}, " +
            "sseReconnectCooldown=${sseReconnectCooldown?.toList()}, logSyncErrors=$logSyncErrors)"
}
