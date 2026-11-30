package dev.westyx.nexus.ktor

import dev.westyx.nexus.NexusConfig
import dev.westyx.nexus.NexusObserver
import dev.westyx.nexus.NoopNexusObserver
import dev.westyx.nexus.wif.WifConfig
import io.ktor.client.engine.HttpClientEngine
import org.slf4j.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Configuration for the [Nexus] Ktor server plugin. Mirrors [NexusConfig], plus
 * the two lifecycle switches that only make sense in an application context.
 */
public class NexusPluginConfig {
    /**
     * The service endpoint, e.g. `https://my-service.westyx.dev`. Left empty, it
     * is read from [NexusConfig.SERVICE_ENDPOINT_ENV].
     */
    public var endpoint: String = ""

    /** The service API key. Optional when [wif] is enabled. */
    public var apiKey: String? = null

    /** Cache TTL before a read triggers a background refresh. */
    public var ttl: Duration = 60.seconds

    /** Workload Identity Federation. Null or disabled means static API-key auth. */
    public var wif: WifConfig? = null

    /** Live-update stream callbacks. */
    public var observer: NexusObserver = NoopNexusObserver

    /** Schedule for reconnecting SSE after falling back to TTL polling, in minutes. */
    public var sseReconnectCooldown: IntArray? = null

    /** Whether each resource the server reports it did not deliver is logged as a warning, once. */
    public var logSyncErrors: Boolean = true

    /**
     * Whether to open the SSE live-update stream on startup. Leave it on unless
     * the application only wants TTL polling.
     */
    public var connectStream: Boolean = true

    /**
     * The Ktor client engine the SDK should use. When null, the SDK resolves one
     * from the classpath - note that a Ktor *server* dependency does not bring a
     * *client* engine with it, so an engine artifact is still required.
     */
    public var engine: HttpClientEngine? = null

    /**
     * Optional Ktor client engine for cloud metadata/IMDS calls. When null, the SDK
     * creates a dedicated direct (no-proxy, no-redirect) client lazily when IMDS is used.
     */
    public var metadataEngine: HttpClientEngine? = null

    /**
     * Where the SDK logs. Defaults to the Ktor application's own logger, so SDK
     * diagnostics land in the application log with nothing to configure.
     */
    public var logger: Logger? = null

    /** Redacts the API key so printing or logging plugin configuration never leaks credentials. */
    override fun toString(): String =
        "NexusPluginConfig(endpoint=$endpoint, apiKey=${if (apiKey.isNullOrEmpty()) "null" else "***"}, " +
            "ttl=$ttl, wif=$wif, observer=${observer::class.simpleName}, " +
            "sseReconnectCooldown=${sseReconnectCooldown?.toList()}, logSyncErrors=$logSyncErrors, " +
            "connectStream=$connectStream)"
}
