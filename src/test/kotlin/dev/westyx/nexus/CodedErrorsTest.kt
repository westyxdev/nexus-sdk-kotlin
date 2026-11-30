package dev.westyx.nexus

import dev.westyx.nexus.wif.ExchangeCredential
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.oidcTokenProvider
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val DISABLED = """{"error":"environment_disabled"}"""
private const val LOCKED = """{"error":"service_locked"}"""

/** A clock a test moves by hand. */
private class MovableClock(private var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advanceSeconds(seconds: Long) {
        now = now.plusSeconds(seconds)
    }
}

/** Coded API errors, a switched-off environment, sync omissions, the startup summary, session refresh. */
class CodedErrorsTest {

    /** Sync answers normally - except on [path] after the initial sync - and [path] answers [status]. */
    private fun engineAnswering(path: String, status: HttpStatusCode, body: String): MockEngine {
        val syncs = AtomicInteger()
        return MockEngine { request ->
            val onPath = request.url.encodedPath.startsWith(path)
            when {
                request.isSync() && (!onPath || syncs.incrementAndGet() == 1) -> jsonOk(syncBody())
                onPath -> respond(body, status, jsonHeaders)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
    }

    @Test
    fun `a switched-off environment is its own error and the cache keeps serving`() = runTest {
        val client = NexusClient.create(testConfig(), engine = engineAnswering("/v1/sync", HttpStatusCode.Forbidden, DISABLED))
        try {
            val e = assertFailsWith<NexusEnvironmentDisabledException> { client.sync() }
            assertEquals(403, e.status)
            assertEquals("environment_disabled", e.code)
            assertEquals("sync", e.operation)
            assertIs<NexusApiException>(e)
            assertEquals("hello", client.getString("greeting", ""))
        } finally {
            client.close()
        }
    }

    @Test
    fun `writes and evaluations report it too, and it is not a missing add-on`() = runTest {
        val writes = NexusClient.create(testConfig(), engine = engineAnswering("/v1/secrets", HttpStatusCode.Forbidden, DISABLED))
        try {
            assertFailsWith<NexusEnvironmentDisabledException> { writes.setSecret("k", "v") }
        } finally {
            writes.close()
        }
        val ab = NexusClient.create(testConfig(), engine = engineAnswering("/v1/flags", HttpStatusCode.Forbidden, DISABLED))
        try {
            assertFailsWith<NexusEnvironmentDisabledException> { ab.evaluateAB(listOf("f"), "u") }
        } finally {
            ab.close()
        }
        val addon = NexusClient.create(
            testConfig(),
            engine = engineAnswering("/v1/flags", HttpStatusCode.Forbidden, """{"error":"ab_testing add-on not active"}"""),
        )
        try {
            assertFailsWith<NexusAbAddonNotAvailableException> { addon.evaluateAB(listOf("f"), "u") }
        } finally {
            addon.close()
        }
    }

    @Test
    fun `the background refresh is held with one warning until a sync succeeds`() {
        val log = RecordingLogger()
        val syncs = AtomicInteger()
        val engine = MockEngine { request ->
            if (!request.isSync()) return@MockEngine respond("", HttpStatusCode.NotFound)
            if (syncs.incrementAndGet() == 1) jsonOk(syncBody()) else respond(DISABLED, HttpStatusCode.Forbidden, jsonHeaders)
        }
        runBlocking {
            val client = NexusClient.create(testConfig(logger = log, ttl = 20.milliseconds), engine = engine)
            try {
                assertFailsWith<NexusEnvironmentDisabledException> { client.sync() }
                val held = syncs.get()
                repeat(10) {
                    client.getString("greeting", "")
                    Thread.sleep(30)
                }
                assertEquals(held, syncs.get(), "the background refresh called a switched-off environment")
                assertEquals(1, log.records.count { it.rendered().contains("switched off") })
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `any other status keeps its status and code, never the body`() = runTest {
        val client = NexusClient.create(
            testConfig(),
            engine = engineAnswering("/v1/secrets", HttpStatusCode.Conflict, """{"error":"secret_locked"}"""),
        )
        try {
            val e = assertFailsWith<NexusApiException> { client.deleteSecret("k") }
            assertEquals(409, e.status)
            assertEquals("secret_locked", e.code)
            assertEquals("deleteSecret", e.operation)
        } finally {
            client.close()
        }
        val html = NexusClient.create(
            testConfig(),
            engine = engineAnswering("/v1/secrets", HttpStatusCode.BadGateway, "<html>bad gateway</html>"),
        )
        try {
            val e = assertFailsWith<NexusApiException> { html.deleteSecret("k") }
            assertNull(e.code)
            assertTrue("<html>" !in e.message.orEmpty())
        } finally {
            html.close()
        }
        val forbidden = NexusClient.create(
            testConfig(),
            engine = engineAnswering("/v1/secrets", HttpStatusCode.Forbidden, """{"error":"developer_wif_env_not_allowed"}"""),
        )
        try {
            val e = assertFailsWith<NexusForbiddenException> { forbidden.deleteSecret("k") }
            assertEquals("developer_wif_env_not_allowed", e.code)
        } finally {
            forbidden.close()
        }
    }

    @Test
    fun `a refused token exchange keeps both errors`() = runTest {
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/v1/auth/token-exchange") respond(DISABLED, HttpStatusCode.Forbidden, jsonHeaders)
            else jsonOk(syncBody())
        }
        val config = testConfig(
            apiKey = null,
            wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "oidc" })),
        )
        val init = assertFailsWith<NexusInitException> { NexusClient.create(config, engine = engine) }
        val exchange = assertIs<NexusWifTokenExchangeFailedException>(init.cause)
        assertIs<NexusEnvironmentDisabledException>(exchange.cause)
    }

    @Test
    fun `the stream moves to the cooldown without a strike`() {
        val fallbacks = CopyOnWriteArrayList<String>()
        val attempts = CopyOnWriteArrayList<Int>()
        val fellBack = CountDownLatch(1)
        val observer = object : NexusObserver {
            override fun onFallback(reason: String) {
                fallbacks += reason
                fellBack.countDown()
            }
            override fun onReconnectAttempt(attempt: Int) {
                attempts += attempt
            }
        }
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/stream" -> respond(DISABLED, HttpStatusCode.Forbidden, jsonHeaders)
                else -> jsonOk(syncBody())
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(observer = observer), engine = engine)
            try {
                client.connectStream()
                assertTrue(fellBack.await(5, TimeUnit.SECONDS), "the stream never fell back")
                assertEquals(listOf(FALLBACK_REASON_ENVIRONMENT_DISABLED), fallbacks)
                assertTrue(attempts.isEmpty(), attempts.toString())
                assertEquals(StreamStatus.FALLBACK, client.streamStatus.value)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `423 service_locked maps to NexusServiceLockedException and stops the SSE stream`() {
        val fallbacks = CopyOnWriteArrayList<String>()
        val attempts = CopyOnWriteArrayList<Int>()
        val streamCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val fellBack = CountDownLatch(1)
        val observer = object : NexusObserver {
            override fun onFallback(reason: String) {
                fallbacks += reason
                fellBack.countDown()
            }
            override fun onReconnectAttempt(attempt: Int) {
                attempts += attempt
            }
        }
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/stream" -> {
                    streamCalls.incrementAndGet()
                    respond(LOCKED, HttpStatusCode.Locked, jsonHeaders)
                }
                "/v1/flags/evaluate-ab" -> respond(LOCKED, HttpStatusCode.Locked, jsonHeaders)
                else -> jsonOk(syncBody())
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(observer = observer), engine = engine)
            try {
                val e = assertFailsWith<NexusServiceLockedException> { client.evaluateAB(listOf("f"), "u") }
                assertEquals(423, e.status)
                assertEquals("service_locked", e.code)

                client.connectStream()
                assertTrue(fellBack.await(5, TimeUnit.SECONDS), "the stream never fell back")
                assertEquals(listOf(FALLBACK_REASON_SERVICE_LOCKED), fallbacks)
                assertTrue(attempts.isEmpty(), attempts.toString())
                assertEquals(1, streamCalls.get())
                assertEquals(StreamStatus.FALLBACK, client.streamStatus.value)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `each omission is listed and warned once, and the warning can be turned off`() = runTest {
        val omissions = """
            {"synced_at":"2026-11-12T08:00:00Z","key_type":"sk","service_kind":"backend",
             "errors":[
              {"code":"config_unresolved_secret","resource_type":"config","key":"greeting","secret":"db.url","detail":"line one
forged"},
              {"code":"secret_not_set","resource_type":"secret","key":"API_TOKEN"},
              {"code":42,"resource_type":"secret","key":"broken"},
              "not an object"]}
        """.trimIndent().replace("line one\nforged", "line one\\nforged")
        val log = RecordingLogger()
        val engine = MockEngine { request ->
            if (request.isSync()) jsonOk(omissions) else respond("", HttpStatusCode.NotFound)
        }
        val client = NexusClient.create(testConfig(logger = log), engine = engine)
        try {
            client.sync()
            assertEquals(
                listOf(
                    SyncError("config_unresolved_secret", "config", "greeting", "db.url", "line one\nforged"),
                    SyncError("secret_not_set", "secret", "API_TOKEN"),
                ),
                client.syncErrors,
            )
            val warned = log.records.filter { it.rendered().contains("did not deliver") }
            assertEquals(2, warned.size)
            assertTrue(warned.none { it.rendered().contains('\n') }, "a warning carried a line break")
        } finally {
            client.close()
        }
        val quiet = RecordingLogger()
        val silent = NexusClient.create(testConfig(logger = quiet).copy(logSyncErrors = false), engine = engine)
        try {
            assertEquals(2, silent.syncErrors.size)
            assertTrue(quiet.records.none { it.rendered().contains("did not deliver") })
        } finally {
            silent.close()
        }
    }

    @Test
    fun `the startup summary names what arrived and never a value`() = runTest {
        val log = RecordingLogger()
        val client = NexusClient.create(testConfig(logger = log), engine = syncOnlyEngine())
        try {
            val summary = log.records.map { it.rendered() }.single { it.contains("client loaded") }
            assertEquals("INFO nexus: client loaded configs=[greeting] secrets=[db.url] flags=[feature-x]", summary)
            assertTrue("postgres://" !in log.everything())
        } finally {
            client.close()
        }
        val names = (0 until 53).map { "k%02d".format(it) }
        val listed = startupNames(names.shuffled())
        assertTrue(listed.startsWith("k00, k01, ") && listed.endsWith("k49, +3 more"), listed)
    }

    // ── session refresh ──────────────────────────────────────────────────────

    private class Wif(val clock: MovableClock, apiKey: String?, exchangeStatus: () -> HttpStatusCode) {
        val lastAuth = CopyOnWriteArrayList<String>()
        val log = RecordingLogger()
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> {
                    val status = exchangeStatus()
                    if (status == HttpStatusCode.OK) {
                        jsonOk("""{"session_token":"jwt-1","expires_in":300}""")
                    } else {
                        respond("", status)
                    }
                }
                "/v1/sync" -> {
                    lastAuth += request.headers[HttpHeaders.Authorization] ?: "key:${request.headers["X-Nexus-API-Key"]}"
                    jsonOk(syncBody())
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val config = testConfig(
            apiKey = apiKey,
            logger = log,
            wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "oidc" })),
        )
    }

    @Test
    fun `a failed refresh while the session is valid carries on with it`() = runTest {
        val calls = AtomicInteger()
        val wif = Wif(MovableClock(Instant.parse("2030-01-01T00:00:00Z")), null) {
            if (calls.incrementAndGet() == 1) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
        }
        val client = NexusClient.createInternal(wif.config, engine = wif.engine, clock = wif.clock)
        try {
            wif.clock.advanceSeconds(250) // inside the 60 s refresh window of a 300 s session
            client.sync()
            assertEquals("Bearer jwt-1", wif.lastAuth.last())
            assertTrue(wif.log.records.any { it.rendered().contains("using the current session") })
        } finally {
            client.close()
        }
    }

    @Test
    fun `an expired session is session-expired with the refresh error as its cause, or falls back to the key`() = runTest {
        val calls = AtomicInteger()
        val failAfterFirst = { if (calls.incrementAndGet() == 1) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable }
        val noKey = Wif(MovableClock(Instant.parse("2030-01-01T00:00:00Z")), null, failAfterFirst)
        val client = NexusClient.createInternal(noKey.config, engine = noKey.engine, clock = noKey.clock)
        try {
            noKey.clock.advanceSeconds(400)
            val e = assertFailsWith<NexusSessionExpiredException> { client.sync() }
            assertIs<NexusWifTokenExchangeFailedException>(e.cause)
        } finally {
            client.close()
        }

        val calls2 = AtomicInteger()
        val withKey = Wif(MovableClock(Instant.parse("2030-01-01T00:00:00Z")), "wxs_fallback") {
            if (calls2.incrementAndGet() == 1) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
        }
        val keyed = NexusClient.createInternal(withKey.config, engine = withKey.engine, clock = withKey.clock)
        try {
            withKey.clock.advanceSeconds(400)
            keyed.sync()
            assertEquals("key:wxs_fallback", withKey.lastAuth.last())
        } finally {
            keyed.close()
        }
    }

    @Test
    fun `a credential that is gone fails closed at once`() = runTest {
        val clock = MovableClock(Instant.parse("2030-01-01T00:00:00Z"))
        val resolved = AtomicInteger()
        val provider = object : dev.westyx.nexus.wif.ExchangePayloadProvider {
            override suspend fun resolveCredential(context: dev.westyx.nexus.wif.ExchangeContext): ExchangeCredential {
                if (resolved.incrementAndGet() > 1) throw NexusWifNotConfiguredException("credential removed")
                return ExchangeCredential.Oidc("oidc")
            }
        }
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/v1/auth/token-exchange") jsonOk("""{"session_token":"jwt-1","expires_in":300}""")
            else jsonOk(syncBody())
        }
        val config = testConfig(
            apiKey = "wxs_fallback",
            wif = WifConfig(enabled = true, credential = WifCredential.Custom(provider)),
        )
        val client = NexusClient.createInternal(config, engine = engine, clock = clock)
        try {
            clock.advanceSeconds(250)
            assertFailsWith<NexusWifNotConfiguredException> { client.sync() }
        } finally {
            client.close()
        }
    }
}
