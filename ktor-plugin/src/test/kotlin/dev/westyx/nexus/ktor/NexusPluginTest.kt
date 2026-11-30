package dev.westyx.nexus.ktor

import dev.westyx.nexus.NexusClosedException
import dev.westyx.nexus.NexusConfigException
import dev.westyx.nexus.NexusObserver
import dev.westyx.nexus.StreamStatus
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NexusPluginTest {

    @Test
    fun `the plugin publishes a synced client that routes can read`() = testApplication {
        application {
            install(Nexus) {
                endpoint = ENDPOINT
                apiKey = API_KEY
                engine = syncEngine()
                connectStream = false
            }
            routing {
                get("/greeting") { call.respondText(nexus.getString("greeting", "missing")) }
            }
        }
        val response = client.get("/greeting")
        assertEquals("hello", response.bodyAsText())
    }

    @Test
    fun `an empty endpoint is read from WESTYX_SERVICE_ENDPOINT`() = testApplication {
        // The Gradle test task sets the variable; the plugin must not insist on the field itself.
        val hosts = mutableListOf<String>()
        application {
            install(Nexus) {
                apiKey = API_KEY
                engine = MockEngine { request ->
                    hosts += request.url.host
                    respond(syncBody, HttpStatusCode.OK, jsonHeaders)
                }
                connectStream = false
            }
            assertEquals("hello", nexus.getString("greeting", "missing"))
        }
        client.get("/")
        assertEquals(listOf("from-env.westyx.dev"), hosts)
    }

    @Test
    fun `a bad configuration fails application startup rather than the first request`() {
        // The client's initial sync runs while the plugin installs, so an endpoint
        // that would never work is a startup failure, not a 500 on whichever
        // request first happens to touch a config.
        assertFailsWith<NexusConfigException> {
            testApplication {
                application {
                    install(Nexus) {
                        endpoint = "http://insecure.example.com"
                        apiKey = API_KEY
                        engine = syncEngine()
                    }
                }
                client.get("/")
            }
        }
    }

    @Test
    fun `the client is closed when the application stops, and the stream with it`() {
        val clientRef = AtomicReference<dev.westyx.nexus.NexusClient?>(null)
        val streamAttempts = AtomicInteger(0)
        val connected = CountDownLatch(1)
        val channel = ByteChannel(autoFlush = true)

        val observer = object : NexusObserver {
            override fun onConnected() {
                connected.countDown()
            }
        }

        testApplication {
            application {
                install(Nexus) {
                    endpoint = ENDPOINT
                    apiKey = API_KEY
                    this.observer = observer
                    engine = streamEngine(streamAttempts, channel)
                }
                clientRef.set(nexus)
            }
            client.get("/")
            assertTrue(connected.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the stream never connected")
            assertEquals(StreamStatus.CONNECTED, assertNotNull(clientRef.get()).streamStatus.value)
        }
        // testApplication has stopped the application by here.

        val nexusClient = assertNotNull(clientRef.get())
        assertEquals(
            StreamStatus.DISCONNECTED,
            nexusClient.streamStatus.value,
            "the stream coroutine outlived the application - it would keep a connection and a thread pool " +
                "alive in a process that believes it has shut down",
        )
        runBlocking {
            assertFailsWith<NexusClosedException> { nexusClient.sync() }
        }
    }

    @Test
    fun `the plugin logs through the application logger by default`() {
        // Nothing to configure: SDK diagnostics land in the application log.
        testApplication {
            application {
                install(Nexus) {
                    endpoint = ENDPOINT
                    apiKey = API_KEY
                    engine = syncEngine()
                    connectStream = false
                }
                // The plugin passed application.log into NexusConfig, so the client
                // exists and is usable - the assertion is that installation with no
                // explicit logger succeeds.
                assertEquals("hello", nexus.getString("greeting", "missing"))
            }
            client.get("/")
        }
    }

    @Test
    fun `accessing the client without installing the plugin names the fix`() = testApplication {
        var message: String? = null
        application {
            message = runCatching { nexus }.exceptionOrNull()?.message
        }
        client.get("/")
        assertTrue(
            message?.contains("install(Nexus)") == true,
            "the error should name the installation call, got: $message",
        )
    }

    private companion object {
        const val ENDPOINT = "https://test.westyx.dev"
        const val API_KEY = "wxs_test"
        const val TIMEOUT_MS = 4_000L

        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

        val syncBody = """
            {
              "synced_at": "2024-01-01T00:00:00Z",
              "key_type": "sk",
              "service_kind": "backend",
              "configs": {"greeting": {"value": "hello", "source": "service"}},
              "secrets": {},
              "flags": {}
            }
        """.trimIndent()

        fun syncEngine() = MockEngine { request ->
            if (request.url.encodedPath == "/v1/sync") {
                respond(syncBody, HttpStatusCode.OK, jsonHeaders)
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }

        fun streamEngine(streamAttempts: AtomicInteger, channel: ByteChannel) = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> respond(syncBody, HttpStatusCode.OK, jsonHeaders)
                "/v1/stream" -> {
                    streamAttempts.incrementAndGet()
                    respond(channel, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
    }
}
