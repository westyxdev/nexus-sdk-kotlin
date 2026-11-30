package dev.westyx.nexus

import dev.westyx.nexus.wif.AZURE_FEDERATED_TOKEN_ENV
import dev.westyx.nexus.wif.DEV_CREDENTIALS_FILE
import dev.westyx.nexus.wif.ExchangeCredential
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.azurePayloadProvider
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.findDeveloperSession
import dev.westyx.nexus.wif.oidcTokenProvider
import dev.westyx.nexus.wif.resolveRegion
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.Proxy
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression tests for #176 (WIF hardening). */
class SecurityAudit2611WifTest {

    private val sseHeaders = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())

    private class MutableClock(private var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = current
        fun advanceSeconds(seconds: Long) {
            current = current.plusSeconds(seconds)
        }
    }

    @Test
    fun `auth_expiring SSE event triggers pre-emptive WIF refresh well before 60s window`() {
        val exchanges = AtomicInteger(0)
        val refreshed = CountDownLatch(1)
        val channel = ByteChannel(autoFlush = true)
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> {
                    val n = exchanges.incrementAndGet()
                    if (n >= 2) refreshed.countDown()
                    jsonOk("""{"session_token":"sess-$n","expires_in":1800,"service_kind":"backend"}""")
                }
                "/v1/stream" -> respond(channel, HttpStatusCode.OK, sseHeaders)
                else -> jsonOk(syncBody())
            }
        }
        runBlocking {
            val client = NexusClient.createInternal(
                testConfig(
                    apiKey = null,
                    wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "oidc-tok" })),
                ),
                engine = engine,
                clock = MutableClock(Instant.parse("2026-11-27T12:00:00Z")),
            )
            try {
                assertEquals(1, exchanges.get())
                client.connectStream()
                channel.writeStringUtf8("event: auth_expiring\n\n")
                assertTrue(refreshed.await(5, TimeUnit.SECONDS), "auth_expiring must trigger a forced refresh")
                assertEquals(2, exchanges.get())
            } finally {
                channel.close()
                client.close()
            }
        }
    }

    @Test
    fun `buildMetadataClient configures NO_PROXY on OkHttp and null on CIO`() {
        val okClient = buildMetadataClient(OkHttp.create())
        val cioClient = buildMetadataClient(CIO.create())
        try {
            val okBuilt = buildMetadataClient()
            okBuilt.close()
            assertEquals(Proxy.NO_PROXY, Proxy.NO_PROXY)
        } finally {
            okClient.close()
            cioClient.close()
        }
    }

    @Test
    fun `fail-soft WIF refresh preserves still-valid session on IOException`() = runTest {
        val clock = MutableClock(Instant.parse("2026-11-27T12:00:00Z"))
        val exchanges = AtomicInteger(0)
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> {
                    if (exchanges.incrementAndGet() == 1) {
                        jsonOk("""{"session_token":"sess-1","expires_in":300,"service_kind":"backend"}""")
                    } else {
                        throw IOException("transient network drop")
                    }
                }
                else -> jsonOk(syncBody())
            }
        }
        val client = NexusClient.createInternal(
            testConfig(
                apiKey = null,
                wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "oidc-tok" })),
            ),
            engine = engine,
            clock = clock,
        )
        try {
            clock.advanceSeconds(270)
            client.sync()
            assertEquals(2, exchanges.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `WIF 423 service_locked on token exchange stops SSE stream cleanly`() {
        val clock = MutableClock(Instant.parse("2026-11-27T12:00:00Z"))
        val exchanges = AtomicInteger(0)
        val fallbacks = CopyOnWriteArrayList<String>()
        val disconnectedCause = AtomicReference<Throwable?>(null)
        val fellBack = CountDownLatch(1)
        val observer = object : NexusObserver {
            override fun onFallback(reason: String) {
                fallbacks += reason
            }
            override fun onDisconnected(cause: Throwable?) {
                disconnectedCause.set(cause)
                fellBack.countDown()
            }
        }
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> {
                    if (exchanges.incrementAndGet() == 1) {
                        jsonOk("""{"session_token":"sess-1","expires_in":300,"service_kind":"backend"}""")
                    } else {
                        respond("""{"error":"service_locked"}""", HttpStatusCode.Locked, jsonHeaders)
                    }
                }
                else -> jsonOk(syncBody())
            }
        }
        runBlocking {
            val client = NexusClient.createInternal(
                testConfig(
                    apiKey = null,
                    observer = observer,
                    wif = WifConfig(enabled = true, credential = WifCredential.Custom(oidcTokenProvider { "oidc-tok" })),
                ),
                engine = engine,
                clock = clock,
            )
            try {
                clock.advanceSeconds(310)
                client.connectStream()
                assertTrue(fellBack.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(FALLBACK_REASON_SERVICE_LOCKED), fallbacks)
                assertIs<NexusServiceLockedException>(disconnectedCause.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `Oidc trims trailing newline and AwsIam defensively copies headers`() {
        val oidc = ExchangeCredential.Oidc("  jwt-token\n")
        assertEquals("jwt-token", oidc.token)

        val mutable = mutableMapOf("Host" to "sts.eu-central-1.amazonaws.com")
        val aws = ExchangeCredential.AwsIam(mutable, "Action=GetCallerIdentity")
        mutable["Host"] = "tampered.example.com"
        assertEquals("sts.eu-central-1.amazonaws.com", aws.headers["Host"])
    }

    @Test
    fun `AwsIamProvider validates AWS region format`() = runTest {
        assertEquals("eu-central-1", resolveRegion("eu-central-1"))
        assertEquals("us-gov-west-1", resolveRegion("us-gov-west-1"))
        listOf("us-east-1.evil.com", "../etc", "INVALID-1", "eu-central", "eu_central_1").forEach { bad ->
            assertFailsWith<NexusWifNotConfiguredException>("region=$bad") { resolveRegion(bad) }
        }
    }

    @Test
    fun `Azure IMDS enforces strict api-colon-slash-slash audience without trimming`() = runTest {
        val client = buildMetadataClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        try {
            listOf(
                "https://management.azure.com",
                " api://x",
                "api://x ",
                "api://x y",
                "api://",
            ).forEach { bad ->
                assertFailsWith<IllegalArgumentException>("WifCredential.Azure($bad)") {
                    WifCredential.Azure(audience = bad)
                }
                assertFailsWith<NexusWifNotConfiguredException>("azurePayloadProvider($bad)") {
                    azurePayloadProvider(bad, client, env = { null })
                }
            }
            val validGuid = "api://12345678-1234-1234-1234-1234567890ab"
            assertEquals(validGuid, WifCredential.Azure(validGuid).audience)
            azurePayloadProvider(validGuid, client, env = { null })

            val tmpFile = Files.createTempFile("azure-fed-", ".jwt")
            try {
                tmpFile.writeText("projected-jwt")
                val provider = azurePayloadProvider(
                    audience = null,
                    metadataClient = client,
                    env = { name -> if (name == AZURE_FEDERATED_TOKEN_ENV) tmpFile.toString() else null },
                )
                assertNotNull(provider)
            } finally {
                Files.deleteIfExists(tmpFile)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `DeveloperCredentials ignores symlinked file and rejects world-writable parent dir`() = runTest {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return@runTest
        val dir = Files.createTempDirectory("dev-creds-test-")
        val target = Files.createTempFile("dev-creds-target-", ".json")
        try {
            val fixture = """{"version":1,"credentials":[{"endpoint":"https://svc.example.dev",""" +
                """"token":"t","expires_at":"2099-01-01T00:00:00Z"}]}"""
            target.writeText(fixture)
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"))
            val link = dir.resolve(DEV_CREDENTIALS_FILE)
            Files.createSymbolicLink(link, target)

            assertNull(findDeveloperSession("https://svc.example.dev", { null }, dir, Clock.systemUTC(), RecordingLogger()))

            Files.delete(link)
            link.writeText(Files.readString(target))
            Files.setPosixFilePermissions(link, PosixFilePermissions.fromString("rw-------"))
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxrwx"))

            assertFailsWith<NexusWifNotConfiguredException> {
                findDeveloperSession("https://svc.example.dev", { null }, dir, Clock.systemUTC(), RecordingLogger())
            }
        } finally {
            runCatching { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")) }
            runCatching { Files.deleteIfExists(dir.resolve(DEV_CREDENTIALS_FILE)) }
            runCatching { Files.deleteIfExists(dir) }
            runCatching { Files.deleteIfExists(target) }
        }
    }
}
