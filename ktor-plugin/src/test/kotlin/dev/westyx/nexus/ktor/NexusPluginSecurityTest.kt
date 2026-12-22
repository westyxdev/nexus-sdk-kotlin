package dev.westyx.nexus.ktor

import dev.westyx.nexus.NexusConfigException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NexusPluginSecurityTest {

    @Test
    fun `NexusPluginConfig toString redacts apiKey and proxyUrl userinfo and exposes metadataEngine`() {
        val secretKey = "wxs_super_secret_plugin_key"
        val proxySecret = "super_secret_proxy_pass"
        val metaEngine = MockEngine { respond("", HttpStatusCode.OK) }
        try {
            val cfg = NexusPluginConfig().apply {
                endpoint = "https://svc.example.dev"
                apiKey = secretKey
                metadataEngine = metaEngine
                closedNetwork = true
                proxyPort = 24791
                proxyUrl = "http://user:$proxySecret@proxy.internal:24790"
                caCertFile = "/etc/wxnet/nexus-ca.pem"
            }
            val rendered = cfg.toString()
            assertFalse(rendered.contains(secretKey), "apiKey leaked in NexusPluginConfig.toString()")
            assertFalse(rendered.contains(proxySecret), "proxy password leaked in NexusPluginConfig.toString()")
            assertTrue(rendered.contains("***@proxy.internal:24790"), "expected redacted proxyUrl in $rendered")
            assertSame(metaEngine, cfg.metadataEngine)
            assertEquals(true, cfg.closedNetwork)
            assertEquals(24791, cfg.proxyPort)
            assertEquals("/etc/wxnet/nexus-ca.pem", cfg.caCertFile)
        } finally {
            metaEngine.close()
        }
    }

    @Test
    fun `installing plugin with injected engine and closedNetwork fails closed`() {
        val mockEngine = MockEngine { respond("", HttpStatusCode.OK) }
        try {
            assertFailsWith<NexusConfigException> {
                testApplication {
                    application {
                        install(Nexus) {
                            endpoint = "https://svc.example.dev"
                            apiKey = "wxs_test"
                            engine = mockEngine
                            closedNetwork = true
                            connectStream = false
                        }
                    }
                }
            }
        } finally {
            mockEngine.close()
        }
    }
}
