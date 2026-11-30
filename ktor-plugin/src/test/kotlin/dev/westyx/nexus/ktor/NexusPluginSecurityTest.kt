package dev.westyx.nexus.ktor

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame

class NexusPluginSecurityTest {

    @Test
    fun `NexusPluginConfig toString redacts apiKey and exposes metadataEngine`() {
        val secretKey = "wxs_super_secret_plugin_key"
        val metaEngine = MockEngine { respond("", HttpStatusCode.OK) }
        try {
            val cfg = NexusPluginConfig().apply {
                endpoint = "https://svc.example.dev"
                apiKey = secretKey
                metadataEngine = metaEngine
            }
            assertFalse(cfg.toString().contains(secretKey), "apiKey leaked in NexusPluginConfig.toString()")
            assertSame(metaEngine, cfg.metadataEngine)
        } finally {
            metaEngine.close()
        }
    }
}
