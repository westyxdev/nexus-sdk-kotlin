package dev.westyx.nexus.ktor

import dev.westyx.nexus.NexusClient
import dev.westyx.nexus.NexusConfig
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.MonitoringEvent
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.util.AttributeKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** The attribute under which the plugin publishes its client. */
public val NexusClientKey: AttributeKey<NexusClient> = AttributeKey("WestyxNexusClient")

/**
 * Ktor server plugin that owns a [NexusClient] for the application's lifetime.
 *
 * ```kotlin
 * install(Nexus) {
 *     endpoint = "https://my-service.westyx.dev"
 *     apiKey = System.getenv("NEXUS_API_KEY")
 * }
 *
 * routing {
 *     get("/greeting") { call.respondText(nexus.getString("greeting", "hi")) }
 * }
 * ```
 *
 * The client is created and performs its initial sync while the plugin installs,
 * so a misconfiguration fails application startup rather than surfacing on the
 * first request. It is closed on [ApplicationStopping] - which is the reason this
 * plugin exists: a stream coroutine that outlives the application keeps a
 * connection and a thread pool alive in a process that believes it has shut
 * down, and `NexusPluginTest` asserts that it does not.
 *
 * Packaged separately from the SDK (`dev.westyx.nexus:nexus-ktor-plugin`) so a
 * consumer that does not run Ktor never resolves `ktor-server-core`.
 */
public val Nexus: ApplicationPlugin<NexusPluginConfig> = createApplicationPlugin(
    name = "WestyxNexus",
    createConfiguration = ::NexusPluginConfig,
) {
    val config = pluginConfig
    val log = config.logger ?: application.log

    // Ktor's plugin installation is not a suspending context, and the client's
    // constructor is - it performs the initial sync. Blocking here is the
    // deliberate choice: application startup is synchronous, so a bad endpoint or
    // a rejected key fails `embeddedServer(...).start()` instead of turning into
    // a 500 on the first request that happens to touch a config.
    val client = runBlocking(Dispatchers.IO) {
        NexusClient.create(
            NexusConfig(
                baseUrl = config.endpoint,
                apiKey = config.apiKey,
                ttl = config.ttl,
                wif = config.wif,
                observer = config.observer,
                sseReconnectCooldown = config.sseReconnectCooldown,
                logger = log,
                logSyncErrors = config.logSyncErrors,
                closedNetwork = config.closedNetwork,
                proxyPort = config.proxyPort,
                proxyUrl = config.proxyUrl,
                caCertFile = config.caCertFile,
            ),
            engine = config.engine,
            metadataEngine = config.metadataEngine,
        )
    }

    try {
        on(MonitoringEvent(ApplicationStopping)) { app ->
            app.log.debug("nexus: application stopping, closing the Nexus client")
            client.close()
            app.attributes.remove(NexusClientKey)
        }

        application.attributes.put(NexusClientKey, client)

        if (config.connectStream) client.connectStream()
    } catch (t: Throwable) {
        client.close()
        throw t
    }
}

/**
 * The [NexusClient] installed by the [Nexus] plugin.
 *
 * @throws IllegalStateException when the plugin is not installed, naming the fix
 *   rather than surfacing a bare missing-attribute error.
 */
public val Application.nexus: NexusClient
    get() = attributes.getOrNull(NexusClientKey)
        ?: error("The Nexus plugin is not installed. Add install(Nexus) { endpoint = ...; apiKey = ... }.")

/** Convenience: installs [Nexus] with the given configuration block. */
public fun Application.installNexus(configure: NexusPluginConfig.() -> Unit) {
    install(Nexus, configure)
}
