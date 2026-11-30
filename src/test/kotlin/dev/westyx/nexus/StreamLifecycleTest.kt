package dev.westyx.nexus

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The live-update stream's lifecycle.
 *
 * The behaviours here are the ones a unit test of the read loop cannot show: what
 * happens *after* a connection ends. The backend closes the stream on every
 * deploy and at WIF session expiry, so "reconnects after a clean close" is the
 * normal path, not an edge case.
 */
class StreamLifecycleTest {

    @Test
    fun `the stream reconnects after the server closes it cleanly`() {
        val streamAttempts = AtomicInteger(0)
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                "/v1/stream" -> {
                    streamAttempts.incrementAndGet()
                    // A complete event followed by end-of-stream: exactly what a
                    // deploy or a session rollover produces.
                    respond(ByteReadChannel(": ping\n\n"), HttpStatusCode.OK, sseHeaders)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(), engine = engine)
            client.connectStream()
            // Backoff is 1s, then 2s, so a few seconds is enough to see the loop
            // come back round.
            val reconnected = awaitAtLeast(streamAttempts, 2, RECONNECT_TIMEOUT_MS)
            client.close()
            assertTrue(
                reconnected,
                "the stream did not reconnect after a clean close - it was attempted " +
                    "${streamAttempts.get()} time(s)",
            )
        }
    }

    @Test
    fun `connectStream is idempotent while a stream is running`() {
        val streamAttempts = AtomicInteger(0)
        val connected = CountDownLatch(1)
        val channel = ByteChannel(autoFlush = true)
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                "/v1/stream" -> {
                    streamAttempts.incrementAndGet()
                    respond(channel, HttpStatusCode.OK, sseHeaders)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val observer = object : NexusObserver {
            override fun onConnected() {
                connected.countDown()
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(observer = observer), engine = engine)
            client.connectStream()
            assertTrue(connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the stream never connected")
            channel.writeStringUtf8(": ping\n\n")

            // A second call must leave the running stream alone. Starting another
            // would leave two streams live with the first unreachable, so nothing
            // short of close() could stop it.
            client.connectStream()
            client.connectStream()
            Thread.sleep(SETTLE_MS)

            assertEquals(1, streamAttempts.get(), "connectStream() started a second concurrent stream")
            assertEquals(StreamStatus.CONNECTED, client.streamStatus.value)

            client.close()
            channel.flushAndClose()
        }
    }

    @Test
    fun `disconnectStream stops the stream and connectStream starts a fresh one`() {
        val streamAttempts = AtomicInteger(0)
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                "/v1/stream" -> {
                    streamAttempts.incrementAndGet()
                    respond(ByteReadChannel(": ping\n\n"), HttpStatusCode.OK, sseHeaders)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(), engine = engine)
            client.connectStream()
            assertTrue(awaitAtLeast(streamAttempts, 1, CONNECT_TIMEOUT_MS))
            client.disconnectStream()
            assertEquals(StreamStatus.DISCONNECTED, client.streamStatus.value)

            val afterDisconnect = streamAttempts.get()
            client.connectStream()
            assertTrue(
                awaitAtLeast(streamAttempts, afterDisconnect + 1, CONNECT_TIMEOUT_MS),
                "connectStream() after disconnectStream() did not open a new stream",
            )
            client.close()
        }
    }

    @Test
    fun `a stream event triggers a resync`() {
        val syncCalls = AtomicInteger(0)
        val channel = ByteChannel(autoFlush = true)
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> {
                    syncCalls.incrementAndGet()
                    respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                }
                "/v1/stream" -> respond(channel, HttpStatusCode.OK, sseHeaders)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val events = CountDownLatch(1)
        val observer = object : NexusObserver {
            override fun onEvent(name: String) {
                events.countDown()
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(observer = observer), engine = engine)
            assertEquals(1, syncCalls.get())
            client.connectStream()
            Thread.sleep(SETTLE_MS)
            channel.writeStringUtf8("event: config.updated\n\n")

            assertTrue(events.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the event was never delivered")
            assertTrue(awaitAtLeast(syncCalls, 2, CONNECT_TIMEOUT_MS), "the event did not trigger a resync")

            client.close()
            channel.flushAndClose()
        }
    }

    @Test
    fun `a throwing observer callback is absorbed and the stream survives`() {
        val streamAttempts = AtomicInteger(0)
        val log = RecordingLogger()
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                "/v1/stream" -> {
                    streamAttempts.incrementAndGet()
                    respond(ByteReadChannel(": ping\n\n"), HttpStatusCode.OK, sseHeaders)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val hostile = object : NexusObserver {
            override fun onConnected(): Unit = error("consumer callback blew up")
            override fun onDisconnected(cause: Throwable?): Unit = error("and again")
        }
        runBlocking {
            val client = NexusClient.create(testConfig(observer = hostile, logger = log), engine = engine)
            client.connectStream()
            val survived = awaitAtLeast(streamAttempts, 2, RECONNECT_TIMEOUT_MS)
            client.close()

            assertTrue(survived, "a throwing observer killed the stream coroutine")
            assertTrue(
                log.everything().contains("observer callback"),
                "an absorbed callback failure must still be reported:\n${log.everything()}",
            )
        }
    }

    @Test
    fun `connectStream on a closed client throws`() {
        runBlocking {
            val client = NexusClient.create(testConfig(), engine = syncOnlyEngine())
            client.close()
            assertFailsWith<NexusClosedException> { client.connectStream() }
        }
    }

    private fun awaitAtLeast(counter: AtomicInteger, target: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (counter.get() >= target) return true
            Thread.sleep(POLL_MS)
        }
        return counter.get() >= target
    }

    private companion object {
        val sseHeaders = io.ktor.http.headersOf(
            io.ktor.http.HttpHeaders.ContentType,
            "text/event-stream",
        )
        const val RECONNECT_TIMEOUT_MS = 8_000L
        const val CONNECT_TIMEOUT_MS = 4_000L
        const val SETTLE_MS = 300L
        const val POLL_MS = 25L
    }
}
