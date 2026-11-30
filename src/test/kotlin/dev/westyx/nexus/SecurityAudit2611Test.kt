package dev.westyx.nexus

import dev.westyx.nexus.wif.AwsIamExchangeRequest
import dev.westyx.nexus.wif.AwsStsRequest
import dev.westyx.nexus.wif.AzureTokenResponse
import dev.westyx.nexus.wif.DevCredentialEntry
import dev.westyx.nexus.wif.DevCredentialWire
import dev.westyx.nexus.wif.DeveloperSession
import dev.westyx.nexus.wif.OidcExchangeRequest
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.oidcTokenProvider
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Regression tests for #175, #177, #179, #180, #181, and #266. */
class SecurityAudit2611Test {

    private val sseHeaders = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())

    private class MutableClock(private var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = current
        fun advanceSeconds(seconds: Long) {
            current = current.plusSeconds(seconds)
        }
    }

    // ── #175: Path traversal, rotated file-secret cleanup, post-close race, frontend skip ──

    @Test
    fun `secret write and delete reject traversal keys, invalid types, and non-positive versions`() = runTest {
        val requests = AtomicInteger(0)
        val engine = MockEngine { request ->
            if (request.isSync()) jsonOk(syncBody())
            else {
                requests.incrementAndGet()
                respond("", HttpStatusCode.OK)
            }
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        try {
            listOf("", ".", "..", "../other", "a/b", "a\\b", "bad\u0000key", "bad\nkey").forEach { badKey ->
                assertFailsWith<IllegalArgumentException>("deleteSecret($badKey)") { client.deleteSecret(badKey) }
                assertFailsWith<IllegalArgumentException>("deleteSecretVersion($badKey)") {
                    client.deleteSecretVersion(badKey, 1)
                }
                assertFailsWith<IllegalArgumentException>("setSecret($badKey)") { client.setSecret(badKey, "v") }
            }
            assertFailsWith<IllegalArgumentException> { client.setSecret("valid", "v", "binary") }
            assertFailsWith<IllegalArgumentException> { client.deleteSecretVersion("valid", 0) }
            assertFailsWith<IllegalArgumentException> { client.deleteSecretVersion("valid", -3) }
            assertEquals(0, requests.get(), "invalid inputs must be rejected before any HTTP call")
        } finally {
            client.close()
        }
    }

    @Test
    fun `rotating a file secret deletes the superseded file and uses a per-client keyed filename`() {
        val log = RecordingLogger()
        val storeA = FileSecretStore(log)
        val storeB = FileSecretStore(log)
        try {
            storeA.apply(mapOf("tls" to SecretEntry("secret-v1", 1, "file", "service")))
            storeB.apply(mapOf("tls" to SecretEntry("secret-v1", 1, "file", "service")))
            val pathA1 = assertNotNull(storeA.pathFor("tls"))
            val pathB1 = assertNotNull(storeB.pathFor("tls"))

            val fileA1 = Path.of(pathA1)
            val fileB1 = Path.of(pathB1)
            assertTrue(Files.exists(fileA1))
            assertNotEquals(fileA1.fileName.toString(), fileB1.fileName.toString())

            val unsaltedHash = MessageDigest.getInstance("SHA-256")
                .digest("secret-v1".toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            assertFalse(fileA1.fileName.toString().contains(unsaltedHash))

            storeA.apply(mapOf("tls" to SecretEntry("secret-v2", 2, "file", "service")))
            val pathA2 = assertNotNull(storeA.pathFor("tls"))
            assertNotEquals(pathA1, pathA2)
            assertFalse(Files.exists(fileA1), "superseded rotated file secret must be unlinked")
            assertTrue(Files.exists(Path.of(pathA2)))
            assertEquals("secret-v2", Files.readString(Path.of(pathA2)))
        } finally {
            storeA.close()
            storeB.close()
        }
    }

    @Test
    fun `FileSecretStore apply after close creates nothing on disk`() {
        val store = FileSecretStore(RecordingLogger())
        store.close()
        store.apply(mapOf("tls" to SecretEntry("value", 1, "file", "service")))
        assertNull(store.pathFor("tls"))
    }

    @Test
    fun `frontend service does not materialise file secrets to disk`() = runTest {
        val body = """
            {
              "synced_at": "2026-11-27T00:00:00Z",
              "key_type": "sk",
              "service_kind": "frontend",
              "secrets": {
                "CERT": {"value": "pem-data", "version": 1, "type": "file", "source": "service"}
              }
            }
        """.trimIndent()
        val client = NexusClient.create(
            testConfig(),
            engine = MockEngine { jsonOk(body) },
        )
        try {
            assertFailsWith<NexusServiceKindMismatchException> { client.getSecretFilePath("CERT") }
            assertFailsWith<NexusServiceKindMismatchException> { client.setSecret("CERT", "x") }
            assertFailsWith<NexusServiceKindMismatchException> { client.deleteSecret("CERT") }
            assertFailsWith<NexusServiceKindMismatchException> { client.deleteSecretVersion("CERT", 1) }
        } finally {
            client.close()
        }
    }

    // ── #177: Real backend /v1/sync contract, service_kind from token-exchange, startup log keyType ──

    @Test
    fun `real backend sync payload decodes native typed configs and persists service_kind from token-exchange`() = runTest {
        val log = RecordingLogger()
        val realSyncPayload = """
            {
              "synced_at": "2026-11-27T10:00:00Z",
              "key_type": "wif",
              "service_kind": "",
              "configs": {
                "str": {"value": "hello", "source": "service"},
                "num": {"value": 42, "source": "service"},
                "big": {"value": 9007199254740993, "source": "service"},
                "flag_cfg": {"value": true, "source": "service"},
                "obj": {"value": {"nested": [1, 2]}, "source": "service"}
              },
              "flags": {
                "rollout": {"is_active": true, "source": "service"}
              }
            }
        """.trimIndent()
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> jsonOk(
                    """{"session_token":"sess","expires_in":600,"service_kind":"frontend"}"""
                )
                else -> jsonOk(realSyncPayload)
            }
        }
        val client = NexusClient.create(
            testConfig(
                apiKey = null,
                logger = log,
                wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "tok" })),
            ),
            engine = engine,
        )
        try {
            assertEquals("hello", client.getString("str", ""))
            assertEquals(42, client.getInt("num", 0))
            assertEquals(9007199254740993L, client.getLong("big", 0L))
            assertEquals(true, client.getBoolean("flag_cfg", false))
            val obj = assertIs<JsonObject>(client.getJson("obj"))
            assertIs<JsonArray>(obj["nested"])

            assertFailsWith<NexusServiceKindMismatchException> { client.setSecret("k", "v") }
            assertFailsWith<NexusServiceKindMismatchException> { client.getSecret("k") }

            val readyRecord = log.records.single { it.pattern?.contains("client ready") == true }
            assertContains(
                readyRecord.rendered(),
                " wif ",
                message = "expected startup log to report effective synced keyType wif, got: ${readyRecord.rendered()}",
            )
        } finally {
            client.close()
        }
    }

    // ── #179: Sync/SSE storm throttling, Retry-After clamping, BOM, non-SSE 200 rejection ──

    @Test
    fun `401 backs off for 5 minutes and 410 tenant_deleted halts background sync storms`() {
        val clock401 = MutableClock(Instant.parse("2026-11-27T12:00:00Z"))
        val syncs401 = AtomicInteger(0)
        val hit401 = CountDownLatch(1)
        val engine401 = MockEngine { request ->
            if (!request.isSync()) return@MockEngine respond("", HttpStatusCode.NotFound)
            if (syncs401.incrementAndGet() == 1) {
                jsonOk(syncBody())
            } else {
                hit401.countDown()
                respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, jsonHeaders)
            }
        }
        runBlocking {
            val client = NexusClient.createInternal(
                testConfig(ttl = 20.milliseconds),
                engine = engine401,
                clock = clock401,
            )
            try {
                clock401.advanceSeconds(1)
                client.getString("greeting", "")
                assertTrue(hit401.await(5, TimeUnit.SECONDS))
                clock401.advanceSeconds(120)
                val countAfter401 = syncs401.get()
                repeat(5) { client.getString("greeting", "") }
                Thread.sleep(50)
                assertEquals(countAfter401, syncs401.get(), "401 must back off for 5 minutes")
            } finally {
                client.close()
            }
        }

        val clock410 = MutableClock(Instant.parse("2026-11-27T12:00:00Z"))
        val syncs410 = AtomicInteger(0)
        val hit410 = CountDownLatch(1)
        val engine410 = MockEngine { request ->
            if (!request.isSync()) return@MockEngine respond("", HttpStatusCode.NotFound)
            if (syncs410.incrementAndGet() == 1) {
                jsonOk(syncBody())
            } else {
                hit410.countDown()
                respond("""{"error":"tenant_deleted"}""", HttpStatusCode.Gone, jsonHeaders)
            }
        }
        runBlocking {
            val client = NexusClient.createInternal(
                testConfig(ttl = 20.milliseconds),
                engine = engine410,
                clock = clock410,
            )
            try {
                clock410.advanceSeconds(1)
                client.getString("greeting", "")
                assertTrue(hit410.await(5, TimeUnit.SECONDS))
                clock410.advanceSeconds(3600)
                val countAfter410 = syncs410.get()
                repeat(5) { client.getString("greeting", "") }
                Thread.sleep(50)
                assertEquals(countAfter410, syncs410.get(), "410 tenant_deleted must halt background syncs")
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `parseRetryAfterMs clamps overflow seconds and parses HTTP-date`() {
        val now = Instant.parse("2026-11-27T12:00:00Z")
        assertEquals(MAX_QUARANTINE_MS, parseRetryAfterMs(Long.MAX_VALUE.toString(), now))
        assertEquals(MAX_QUARANTINE_MS, parseRetryAfterMs("999999999", now))
        assertEquals(0L, parseRetryAfterMs("-5", now))
        assertEquals(15_000L, parseRetryAfterMs("15", now))
        assertEquals(60_000L, parseRetryAfterMs("Fri, 27 Nov 2026 12:01:00 GMT", now))
    }

    @Test
    fun `SSE rejects non-event-stream 200 OK and strips leading UTF-8 BOM`() {
        val received = CopyOnWriteArrayList<String>()
        val eventLatch = CountDownLatch(1)
        val channel = ByteChannel(autoFlush = true)
        val streamCalls = AtomicInteger(0)
        val observer = object : NexusObserver {
            override fun onEvent(name: String) {
                received += name
                eventLatch.countDown()
            }
        }
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/stream" -> {
                    if (streamCalls.incrementAndGet() == 1) {
                        respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders)
                    } else {
                        respond(channel, HttpStatusCode.OK, sseHeaders)
                    }
                }
                else -> jsonOk(syncBody())
            }
        }
        runBlocking {
            val client = NexusClient.create(testConfig(observer = observer), engine = engine)
            try {
                client.connectStream()
                channel.writeStringUtf8("\uFEFFevent: config.updated\n\n")
                assertTrue(eventLatch.await(5, TimeUnit.SECONDS), "BOM-prefixed SSE event must dispatch")
                assertEquals(listOf("config.updated"), received)
                assertTrue(streamCalls.get() >= 2, "non-SSE 200 OK must trigger reconnect")
            } finally {
                channel.close()
                client.close()
            }
        }
    }

    // ── #180: evaluateAB 403 narrowing, offset quarantine parsing, >4KiB error body prefix ──

    @Test
    fun `non-addon 403 on evaluateAB throws NexusForbiddenException rather than NexusAbAddonNotAvailableException`() = runTest {
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/v1/flags/evaluate-ab") {
                respond("""{"error":"developer_wif_env_not_allowed"}""", HttpStatusCode.Forbidden, jsonHeaders)
            } else {
                jsonOk(syncBody())
            }
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        try {
            val ex = assertFailsWith<NexusForbiddenException> { client.evaluateAB(listOf("f"), "u") }
            assertEquals("developer_wif_env_not_allowed", ex.code)
        } finally {
            client.close()
        }
    }

    @Test
    fun `quarantine parses non-UTC RFC 3339 offset and large error bodies keep bounded prefix`() = runTest {
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/flags/evaluate-ab" -> respond(
                    """{"error":"quarantined","reason":"burst","expires_at":"2026-11-27T14:30:00+02:00"}""",
                    HttpStatusCode.TooManyRequests,
                    jsonHeaders,
                )
                "/v1/secrets" -> respond(
                    """{"error":"service_locked","padding":"${"a".repeat(5_000)}"}""",
                    HttpStatusCode.Locked,
                    jsonHeaders,
                )
                else -> jsonOk(syncBody())
            }
        }
        val client = NexusClient.createInternal(
            testConfig(),
            engine = engine,
            clock = MutableClock(Instant.parse("2026-11-27T12:00:00Z")),
        )
        try {
            val q = assertFailsWith<NexusQuarantinedException> { client.evaluateAB(listOf("f"), "u") }
            assertEquals(Instant.parse("2026-11-27T12:30:00Z"), q.expiresAt)
            assertFailsWith<NexusApiException> { client.setSecret("k", "v") }
        } finally {
            client.close()
        }
    }

    // ── #181: URL/apiKey validation, IP literal check, redaction, log sanitization, non-finite Double ──

    @Test
    fun `URL and apiKey validation reject userinfo, query, fragment, control chars, and invalid IP literals`() {
        listOf(
            "https://user:pass@svc.example.dev",
            "https://svc.example.dev?foo=bar",
            "https://svc.example.dev#frag",
            "https://svc.example.dev\r\nX-Inject: 1",
        ).forEach { badUrl ->
            assertFailsWith<NexusConfigException>("url=$badUrl") { requireSecureBaseUrl(badUrl) }
        }
        assertFalse(isIpLiteral("1.2.3.4.5"))
        assertFalse(isIpLiteral("999.0.0.1"))
        assertTrue(isIpLiteral("127.0.0.1"))
        assertTrue(isIpLiteral("::1"))

        assertFailsWith<NexusConfigException> {
            runBlocking {
                NexusClient.create(testConfig(apiKey = "wxs_abc\r\nX-Evil: 1"), engine = syncOnlyEngine())
            }
        }
    }

    @Test
    fun `internal credential models redact secrets in toString and oneLine strips ANSI and Unicode separators`() {
        val secret = "SUPER-SECRET-TOKEN-VALUE"
        listOf(
            DeveloperSession(secret, Instant.EPOCH).toString(),
            DevCredentialWire("svc", "https://e", secret, "2099-01-01T00:00:00Z").toString(),
            DevCredentialEntry("svc", "https://e", secret, Instant.EPOCH).toString(),
            OidcExchangeRequest(secret).toString(),
            AwsStsRequest(mapOf("Authorization" to secret), secret).toString(),
            AwsIamExchangeRequest("aws_iam", AwsStsRequest(mapOf("Authorization" to secret), secret)).toString(),
            AzureTokenResponse(secret).toString(),
        ).forEach { rendered ->
            assertFalse(rendered.contains(secret), "leaked secret in toString: $rendered")
        }

        val cleaned = oneLine("hello\u001B[31mred\u001B[0m\u0085line2\u2028line3\u2029line4\u0007")
        assertFalse(cleaned.contains('\u001B'))
        assertFalse(cleaned.contains('\u0085'))
        assertFalse(cleaned.contains('\u2028'))
        assertFalse(cleaned.contains('\u2029'))
        assertFalse(cleaned.contains('\u0007'))
        assertContains(cleaned, "hellored")
    }

    @Test
    fun `getDouble rejects NaN and Infinity`() = runTest {
        val body = """
            {
              "synced_at": "2026-11-27T00:00:00Z",
              "key_type": "sk",
              "service_kind": "backend",
              "configs": {
                "nan": {"value": "NaN", "source": "service"},
                "inf": {"value": "Infinity", "source": "service"},
                "ok": {"value": 2.5, "source": "service"}
              }
            }
        """.trimIndent()
        val client = NexusClient.create(testConfig(), engine = MockEngine { jsonOk(body) })
        try {
            assertEquals(1.0, client.getDouble("nan", 1.0))
            assertEquals(1.0, client.getDouble("inf", 1.0))
            assertEquals(2.5, client.getDouble("ok", 1.0))
        } finally {
            client.close()
        }
    }

    // ── #266: X-Nexus-SDK header on HTTP and SSE requests ──

    @Test
    fun `X-Nexus-SDK header is sent on all HTTP and SSE requests`() {
        val seenHeaders = CopyOnWriteArrayList<Pair<String, String?>>()
        val streamConnected = CountDownLatch(1)
        val channel = ByteChannel(autoFlush = true)
        val engine = MockEngine { request ->
            seenHeaders += request.url.encodedPath to request.headers[HEADER_SDK_VERSION]
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> jsonOk("""{"session_token":"sess","expires_in":600,"service_kind":"backend"}""")
                "/v1/flags/evaluate-ab" -> jsonOk("""{"results":{"feature-x":true}}""")
                "/v1/secrets" -> respond("", HttpStatusCode.Created)
                "/v1/stream" -> {
                    streamConnected.countDown()
                    respond(channel, HttpStatusCode.OK, sseHeaders)
                }
                else -> jsonOk(syncBody())
            }
        }
        runBlocking {
            val client = NexusClient.create(
                testConfig(
                    apiKey = null,
                    wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "tok" })),
                ),
                engine = engine,
            )
            try {
                client.evaluateAB(listOf("feature-x"), "u1")
                client.setSecret("k", "v")
                client.connectStream()
                assertTrue(streamConnected.await(5, TimeUnit.SECONDS))
                val paths = seenHeaders.map { it.first }.toSet()
                assertTrue("/v1/auth/token-exchange" in paths)
                assertTrue("/v1/sync" in paths)
                assertTrue("/v1/flags/evaluate-ab" in paths)
                assertTrue("/v1/secrets" in paths)
                assertTrue("/v1/stream" in paths)
                seenHeaders.forEach { (path, headerVal) ->
                    assertEquals(SDK_HEADER_VALUE, headerVal, "missing or wrong X-Nexus-SDK on $path")
                    assertTrue(headerVal!!.startsWith("kotlin/"), "expected kotlin/<ver>, got $headerVal")
                }
            } finally {
                channel.close()
                client.close()
            }
        }
    }
}
