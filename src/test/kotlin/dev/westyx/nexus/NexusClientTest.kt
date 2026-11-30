package dev.westyx.nexus

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class NexusClientTest {

    // ── construction and reads ───────────────────────────────────────────────

    @Test
    fun `create() performs initial sync and exposes values`() = runTest {
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine())
        assertEquals("hello", client.getString("greeting", ""))
        assertTrue(client.getFlag("feature-x"))
        assertEquals("postgres://...", client.getSecret("db.url"))
        client.close()
    }

    @Test
    fun `create() rejects a plaintext endpoint before any request is sent`() = runTest {
        val engine = syncOnlyEngine()
        assertFailsWith<NexusException> {
            NexusClient.create(
                NexusConfig(baseUrl = "http://svc.example.com", apiKey = "wxs_test"),
                engine = engine,
            )
        }
        assertEquals(0, engine.requestHistory.size, "no request may be issued for a rejected endpoint")
    }

    @Test
    fun `create() rejects a non-positive ttl naming the option`() = runTest {
        val ex = assertFailsWith<NexusConfigException> {
            NexusClient.create(testConfig(ttl = 0.milliseconds), engine = syncOnlyEngine())
        }
        assertTrue(ex.message!!.contains("ttl"), ex.message!!)
    }

    @Test
    fun `create() rejects a client with neither an API key nor WIF`() = runTest {
        val ex = assertFailsWith<NexusConfigException> {
            NexusClient.create(testConfig(apiKey = null), engine = syncOnlyEngine())
        }
        assertTrue(ex.message!!.contains("apiKey"), ex.message!!)
    }

    @Test
    fun `create() rejects an sseReconnectCooldown entry below one minute, naming the index`() = runTest {
        val ex = assertFailsWith<NexusConfigException> {
            NexusClient.create(
                NexusConfig(baseUrl = "https://test.westyx.dev", apiKey = "wxs_test", sseReconnectCooldown = intArrayOf(5, 0, 10)),
                engine = syncOnlyEngine(),
            )
        }
        assertTrue(ex.message!!.contains("index 1"), ex.message!!)
    }

    // ── value accessors ──────────────────────────────────────────────────────

    @Test
    fun `getLong carries an integer beyond 2 to the 53 exactly`() = runTest {
        val body = syncBody(configs = """"big": {"value": 9007199254740993, "source": "service"}""")
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertEquals(9007199254740993L, client.getLong("big", -1L))
        client.close()
    }

    @Test
    fun `getInt reports a value that does not fit rather than truncating it`() = runTest {
        val body = syncBody(configs = """"big": {"value": 9007199254740993, "source": "service"}""")
        val log = RecordingLogger()
        val client = NexusClient.create(testConfig(logger = log), engine = syncOnlyEngine(body))
        assertEquals(-1, client.getInt("big", -1), "an out-of-range value must yield the caller's default")
        assertTrue(
            log.everything().contains("does not fit in an Int"),
            "the mismatch must be reported, not silent:\n${log.everything()}",
        )
        client.close()
    }

    @Test
    fun `getInt reads a whole number written with a decimal point`() = runTest {
        // JSON has a single number type, so 8.0 is the integer 8 - and the
        // OpenFeature provider resolves it that way, so the accessor must agree.
        val body = syncBody(configs = """"limit": {"value": 8.0, "source": "service"}""")
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertEquals(8, client.getInt("limit", -1))
        assertEquals(8L, client.getLong("limit", -1))
        client.close()
    }

    @Test
    fun `getInt refuses a fractional value and says which mistake it was`() = runTest {
        val body = syncBody(configs = """"ratio": {"value": 0.5, "source": "service"}""")
        val log = RecordingLogger()
        val client = NexusClient.create(testConfig(logger = log), engine = syncOnlyEngine(body))
        // Truncation towards zero maps every fraction below 1 to 0, and a zero
        // limit or ratio reads as a legitimate config weeks later.
        assertEquals(-1, client.getInt("ratio", -1))
        assertTrue(
            log.everything().contains("is not a whole number"),
            "the message must name the actual mistake rather than a range problem:\n${log.everything()}",
        )
        client.close()
    }

    @Test
    fun `getString returns a deliberately empty config value`() = runTest {
        val body = syncBody(configs = """"blank": {"value": "", "source": "service"}""")
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertEquals("", client.getString("blank", "fallback"), "an empty string is a value, not a missing key")
        assertEquals("fallback", client.getString("absent", "fallback"))
        client.close()
    }

    @Test
    fun `getString renders numbers and rejects composites`() = runTest {
        val body = syncBody(
            configs = """
                "n": {"value": 42, "source": "service"},
                "obj": {"value": {"a": 1}, "source": "service"}
            """.trimIndent()
        )
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertEquals("42", client.getString("n", ""))
        assertEquals("fallback", client.getString("obj", "fallback"))
        assertNotNull(client.getJson("obj"), "getJson is the accessor for composite values")
        client.close()
    }

    @Test
    fun `getBoolean accepts a JSON boolean and a quoted true or false`() = runTest {
        val body = syncBody(
            configs = """
                "real": {"value": true, "source": "service"},
                "quoted": {"value": "true", "source": "service"},
                "upper": {"value": "FALSE", "source": "service"},
                "one": {"value": 1, "source": "service"},
                "yes": {"value": "yes", "source": "service"}
            """.trimIndent()
        )
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertTrue(client.getBoolean("real", false))
        assertTrue(client.getBoolean("quoted", false), "a config surface may store a boolean as text")
        assertEquals(false, client.getBoolean("upper", true))
        assertEquals(true, client.getBoolean("one", true), "1 is not a boolean; the default stands")
        assertEquals(true, client.getBoolean("yes", true), "\"yes\" is not a boolean; the default stands")
        client.close()
    }

    @Test
    fun `findFlag distinguishes an absent flag from one that is off`() = runTest {
        val body = syncBody(flags = """"off-flag": {"is_active": false, "source": "service"}""")
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertEquals(false, client.findFlag("off-flag"))
        assertNull(client.findFlag("no-such-flag"))
        assertTrue(client.getFlag("no-such-flag", default = true), "getFlag still collapses absent into the default")
        client.close()
    }

    /**
     * The OpenFeature provider evaluates a user's whole flag set in one request rather than one
     * request per flag, which needs the key set; every other Westyx Nexus SDK exposes this.
     */
    @Test
    fun `getAllFlags returns every flag with its active state`() = runTest {
        val body = syncBody(
            flags = """"on-flag": {"is_active": true, "source": "service"}, """ +
                """"off-flag": {"is_active": false, "source": "service"}""",
        )
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertEquals(mapOf("on-flag" to true, "off-flag" to false), client.getAllFlags())
        client.close()
    }

    @Test
    fun `getAllFlags is empty when the snapshot holds no flags`() = runTest {
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(flags = "")))
        assertTrue(client.getAllFlags().isEmpty())
        client.close()
    }

    // ── service-kind and key-type gates ──────────────────────────────────────

    @Test
    fun `getSecret() throws NexusPublicKeyException for a wxp_ key`() = runTest {
        val client = NexusClient.create(
            testConfig(apiKey = "wxp_test"),
            engine = syncOnlyEngine(syncBody(keyType = "pk")),
        )
        assertFailsWith<NexusPublicKeyException> { client.getSecret("db.url") }
        client.close()
    }

    @Test
    fun `getSecretFilePath enforces the same frontend gate as getSecret`() = runTest {
        val body = syncBody(
            serviceKind = "frontend",
            secrets = """"tls.key": {"value": "material", "version": 1, "type": "file", "source": "service"}""",
        )
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(body))
        assertFailsWith<NexusServiceKindMismatchException> { client.getSecret("tls.key") }
        assertFailsWith<NexusServiceKindMismatchException> {
            // A path is still the secret's contents: the gate cannot be bypassed
            // by asking for the file instead of the value.
            client.getSecretFilePath("tls.key")
        }
        client.close()
    }

    // ── 304, TTL and coalescing ──────────────────────────────────────────────

    @Test
    fun `a 304 resets the TTL so unchanged data does not re-request on every read`() {
        var calls = 0
        val engine = MockEngine { _ ->
            calls++
            if (calls == 1) {
                respond(syncBody(), HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"v1\""))
            } else {
                respond("", HttpStatusCode.NotModified)
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(ttl = 20.milliseconds), engine = engine)
            val firstSyncedAt = client.syncedAt()
            Thread.sleep(SHORT_WAIT_MS)
            client.sync()
            assertTrue(
                client.syncedAt().isAfter(firstSyncedAt),
                "a 304 confirms the cache is current and must advance syncedAt; otherwise the snapshot " +
                    "stays permanently overdue and every read past the TTL issues another request",
            )
            client.close()
        }
    }

    @Test
    fun `a burst of stale reads coalesces into one refresh plus one follow-up`() {
        val gate = CompletableDeferred<Unit>()
        var syncCalls = 0
        val engine = MockEngine { _ ->
            syncCalls++
            // Hold the second sync open so the reads below are guaranteed to
            // arrive while a refresh is genuinely in flight.
            if (syncCalls == 2) gate.await()
            respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
        }
        runBlocking {
            val client = NexusClient.create(testConfig(ttl = 1.milliseconds), engine = engine)
            assertEquals(1, syncCalls)
            Thread.sleep(SHORT_WAIT_MS)

            repeat(READ_BURST) { client.getString("greeting", "") }
            // Let the in-flight sync start before releasing it.
            Thread.sleep(SHORT_WAIT_MS)
            gate.complete(Unit)
            Thread.sleep(SETTLE_WAIT_MS)

            assertTrue(
                syncCalls <= 3,
                "$READ_BURST stale reads produced $syncCalls syncs; they must coalesce into the in-flight " +
                    "one plus at most one follow-up",
            )
            client.close()
        }
    }

    // ── billing and quarantine ───────────────────────────────────────────────

    @Test
    fun `a 402 backs the refresh off for a finite window rather than latching`() = runTest {
        var calls = 0
        val engine = MockEngine { _ ->
            calls++
            if (calls == 1) {
                respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
            } else {
                respond("", HttpStatusCode.PaymentRequired)
            }
        }
        var billingNotices = 0
        val observer = object : NexusObserver {
            override fun onBillingOverdue() {
                billingNotices++
            }
        }
        val client = NexusClient.create(testConfig(observer = observer), engine = engine)

        assertFailsWith<NexusBillingException> { client.sync() }
        assertEquals(1, billingNotices)
        val remaining = client.billingBackoffRemainingMs()
        assertTrue(remaining in 1..MAX_BILLING_BACKOFF_MS, "expected a finite backoff window, got $remaining ms")

        // The cache keeps serving while billing is unresolved.
        assertEquals("hello", client.getString("greeting", ""))
        client.close()
    }

    @Test
    fun `a successful sync clears the billing backoff`() = runTest {
        var calls = 0
        val engine = MockEngine { _ ->
            calls++
            if (calls == 2) {
                respond("", HttpStatusCode.PaymentRequired)
            } else {
                respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
            }
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        assertFailsWith<NexusBillingException> { client.sync() }
        assertTrue(client.billingBackoffRemainingMs() > 0)
        client.sync()
        assertEquals(0L, client.billingBackoffRemainingMs(), "any success must clear the suspended state")
        client.close()
    }

    @Test
    fun `sync() throws NexusQuarantinedException on quarantine 429 and clamps the deadline`() = runTest {
        // A backend value a century out must not park the refresh for the
        // process's life.
        val absurd = Instant.now().plusSeconds(100L * 365 * 24 * 3600)
        var calls = 0
        val engine = MockEngine { _ ->
            calls++
            if (calls == 1) {
                respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
            } else {
                respond(
                    """{"error":"quarantined","reason":"abuse","expires_at":"$absurd"}""",
                    HttpStatusCode.TooManyRequests,
                    jsonHeaders,
                )
            }
        }
        val observed = mutableListOf<Pair<String, Instant>>()
        val observer = object : NexusObserver {
            override fun onQuarantined(reason: String, expiresAt: Instant) {
                observed += reason to expiresAt
            }
        }
        val client = NexusClient.create(testConfig(observer = observer), engine = engine)

        val ex = assertFailsWith<NexusQuarantinedException> { client.sync() }
        assertEquals("abuse", ex.reason)
        assertEquals(1, observed.size)
        val ceiling = Instant.now().plusMillis(MAX_QUARANTINE_MS + SETTLE_WAIT_MS)
        assertTrue(ex.expiresAt.isBefore(ceiling), "quarantine deadline was not clamped: ${ex.expiresAt}")
        assertTrue(observed.single().second.isBefore(ceiling), "the observer must see the clamped deadline")
        client.close()
    }

    @Test
    fun `a 429 without a quarantine body is a rate limit, on every endpoint`() = runTest {
        var calls = 0
        val engine = MockEngine { _ ->
            calls++
            if (calls == 1) respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
            else respond("slow down", HttpStatusCode.TooManyRequests)
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        assertFailsWith<NexusRateLimitedException> { client.sync() }
        client.close()
    }

    @Test
    fun `clampQuarantine bounds a deadline in both directions`() {
        val now = Instant.parse("2026-07-29T12:00:00Z")
        assertEquals(now, clampQuarantine(now.minusSeconds(60), now), "a past deadline collapses to now")
        val within = now.plusSeconds(600)
        assertEquals(within, clampQuarantine(within, now), "a reasonable deadline is honoured verbatim")
        assertEquals(
            now.plusMillis(MAX_QUARANTINE_MS),
            clampQuarantine(now.plusSeconds(999_999), now),
            "an absurd deadline is capped at 24 hours",
        )
    }

    // ── write API ────────────────────────────────────────────────────────────

    @Test
    fun `setSecret sends key, value and type and succeeds on 201`() = runTest {
        var capturedBody = ""
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                "/v1/secrets" -> {
                    capturedBody = request.body.toByteArray().toString(Charsets.UTF_8)
                    respond("", HttpStatusCode.Created)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        client.setSecret("db.password", "s3cr3t", "text")
        assertTrue(capturedBody.contains("db.password"))
        assertTrue(capturedBody.contains("s3cr3t"))
        assertTrue(capturedBody.contains("text"))
        client.close()
    }

    @Test
    fun `setSecret PK throws NexusPublicKeyException`() = runTest {
        val client = NexusClient.create(
            testConfig(apiKey = "wxp_test"),
            engine = syncOnlyEngine(syncBody(keyType = "pk")),
        )
        assertFailsWith<NexusPublicKeyException> { client.setSecret("my-key", "my-value") }
        client.close()
    }

    @Test
    fun `every write maps the same status to the same exception`() = runTest {
        val writes: List<Pair<String, suspend (NexusClient) -> Unit>> = listOf(
            "setSecret" to { it.setSecret("k", "v") },
            "deleteSecret" to { it.deleteSecret("k") },
            "deleteSecretVersion" to { it.deleteSecretVersion("k", 1) },
        )
        val cases = listOf(
            HttpStatusCode.Unauthorized to NexusUnauthorizedException::class,
            HttpStatusCode.PaymentRequired to NexusBillingException::class,
            HttpStatusCode.Forbidden to NexusForbiddenException::class,
            HttpStatusCode.NotFound to NexusNotFoundException::class,
            HttpStatusCode.TooManyRequests to NexusRateLimitedException::class,
            HttpStatusCode.InternalServerError to NexusApiException::class,
        )
        for ((name, write) in writes) {
            for ((status, expected) in cases) {
                var calls = 0
                val engine = MockEngine { _ ->
                    calls++
                    if (calls == 1) respond(syncBody(), HttpStatusCode.OK, jsonHeaders) else respond("", status)
                }
                val client = NexusClient.create(testConfig(), engine = engine)
                val thrown = runCatching { write(client) }.exceptionOrNull()
                assertEquals(
                    expected,
                    thrown!!::class,
                    "$name mapped $status to ${thrown::class.simpleName}",
                )
                client.close()
            }
        }
    }

    @Test
    fun `deleteSecretVersion sends the version query parameter`() = runTest {
        var capturedVersion: String? = null
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                request.method == HttpMethod.Delete -> {
                    capturedVersion = request.url.parameters["version"]
                    respond("", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        client.deleteSecretVersion("db.password", 3)
        assertEquals("3", capturedVersion)
        client.close()
    }

    @Test
    fun `deleteSecret sends a DELETE to the key path and succeeds on 200`() = runTest {
        var capturedPath: String? = null
        var capturedMethod: HttpMethod? = null
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                request.method == HttpMethod.Delete -> {
                    capturedPath = request.url.encodedPath
                    capturedMethod = request.method
                    respond("", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        client.deleteSecret("db.password")
        assertEquals(HttpMethod.Delete, capturedMethod)
        assertEquals("/v1/secrets/db.password", capturedPath)
        client.close()
    }

    // ── bounded bodies ───────────────────────────────────────────────────────

    @Test
    fun `an oversized sync body is rejected instead of parsed`() = runTest {
        // A genuinely oversized body, not a lie in Content-Length: the guarantee
        // is that the cap bounds the *read*, so an over-large response never
        // reaches the parser - as a truncated JSON document that happens to parse
        // would be worse than an error.
        val padding = "x".repeat((MAX_SYNC_BYTES + 1024).toInt())
        val oversized = syncBody(configs = """"pad": {"value": "$padding", "source": "service"}""")
        val engine = MockEngine { _ ->
            respond(ByteReadChannel(oversized), HttpStatusCode.OK, jsonHeaders)
        }
        val ex = assertFailsWith<NexusInitException> {
            NexusClient.create(testConfig(), engine = engine)
        }
        assertTrue(
            ex.cause is NexusResponseTooLargeException,
            "expected a size error, got ${ex.cause}",
        )
    }

    // ── lifecycle ────────────────────────────────────────────────────────────

    @Test
    fun `a closed client refuses further work instead of quietly doing nothing`() = runTest {
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine())
        client.close()
        client.close() // idempotent
        assertFailsWith<NexusClosedException> { client.sync() }
        assertFailsWith<NexusClosedException> { client.connectStream() }
        assertEquals(StreamStatus.DISCONNECTED, client.streamStatus.value)
        // Cached reads still work - they touch nothing that was released.
        assertEquals("hello", client.getString("greeting", ""))
    }

    @Test
    fun `use() closes the client`() = runTest {
        val engine = syncOnlyEngine()
        val client = NexusClient.create(testConfig(), engine = engine)
        client.use { assertEquals("hello", it.getString("greeting", "")) }
        assertFailsWith<NexusClosedException> { client.sync() }
    }

    private companion object {
        const val SHORT_WAIT_MS = 60L
        const val SETTLE_WAIT_MS = 400L
        const val READ_BURST = 20
        const val MAX_BILLING_BACKOFF_MS = 600_000L
    }
}
