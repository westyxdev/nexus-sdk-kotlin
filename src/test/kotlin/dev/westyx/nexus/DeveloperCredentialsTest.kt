package dev.westyx.nexus

import dev.westyx.nexus.wif.AWS_TOKEN_ENV
import dev.westyx.nexus.wif.DEV_CREDENTIALS_FILE
import dev.westyx.nexus.wif.DEV_TOKEN_ENV
import dev.westyx.nexus.wif.EnvReader
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.WifCredentialSource
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.defaultWestyxConfigDir
import dev.westyx.nexus.wif.resolveCredentialSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `developer` credential: an already-issued Nexus session the CLI obtained.
 *
 * The behaviour that separates it from every other provider is that it performs
 * NO token exchange, so the exchange endpoint is asserted unreached rather than
 * merely unused.
 */
class DeveloperCredentialsTest {

    private val log = RecordingLogger()
    private val toClose = mutableListOf<AutoCloseable>()
    private lateinit var dir: Path

    @AfterTest
    fun tearDown() {
        toClose.forEach { runCatching { it.close() } }
        toClose.clear()
        if (::dir.isInitialized) {
            Files.walk(dir).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
            }
        }
    }

    // ── discovery and selection ──────────────────────────────────────────────

    @Test
    fun `the matching entry is selected by endpoint, not by file order`() = runTest {
        writeCredentials(twoEntryFixture())

        assertEquals("token-swift-ocean", session(SVC_A).token)
        assertEquals("token-bold-river", session(SVC_B).token)
    }

    @Test
    fun `endpoint matching folds a trailing slash, the default port and case`() = runTest {
        writeCredentials(twoEntryFixture())

        listOf(
            "$SVC_A/",
            "https://Swift-Ocean-A5RX7.Nexus.Westyx.Cloud",
            "https://swift-ocean-a5rx7.nexus.westyx.cloud:443",
        ).forEach { url ->
            assertEquals("token-swift-ocean", session(url).token, "base URL $url")
        }
    }

    @Test
    fun `a different host does not match`() = runTest {
        writeCredentials(twoEntryFixture())
        assertNull(find("https://someone-else.nexus.westyx.cloud"))
    }

    @Test
    fun `an expired entry is skipped and the error names the command`() = runTest {
        writeCredentials(oneEntry(SVC_A, "stale-token", "2020-01-01T00:00:00Z"))

        val ex = assertFailsWith<NexusWifNotConfiguredException> { resolveDeveloper(SVC_A) }
        assertContains(ex.message ?: "", "westyx dev setup")
    }

    @Test
    fun `an entry expiring inside the refresh window counts as expired`() = runTest {
        // 30s is inside SESSION_REFRESH_WINDOW_SECONDS, so the credential would
        // be unusable within the minute. Returning it would make every call
        // re-read the file - the read storm this guard exists to prevent.
        writeCredentials(oneEntry(SVC_A, "about-to-die", NOW.plusSeconds(30).toString()))
        assertNull(find(SVC_A))

        writeCredentials(oneEntry(SVC_A, "still-good", NOW.plusSeconds(600).toString()))
        assertEquals("still-good", session(SVC_A).token)
    }

    @Test
    fun `the environment variable wins and the file is never opened`() = runTest {
        // An unparseable file: if it were read at all, this entry could not
        // produce a token, so a passing assertion proves the file was skipped.
        writeCredentials("not json at all {{{")

        val resolved = session(SVC_A, env = envOf(DEV_TOKEN_ENV to "env-session-token"))
        assertEquals("env-session-token", resolved.token)
    }

    // ── expiry parsing ───────────────────────────────────────────────────────

    @Test
    fun `both expires_at offset forms resolve to the same instant`() = runTest {
        // The CLI writes the offset it was given and does not normalise to UTC,
        // so a reader that assumes Z would reject a valid credential.
        writeCredentials(oneEntry(SVC_A, "utc-form", "2030-06-01T20:00:00Z"))
        val utc = session(SVC_A).expiresAt

        writeCredentials(oneEntry(SVC_A, "offset-form", "2030-06-01T22:00:00+02:00"))
        val offset = session(SVC_A).expiresAt

        assertEquals(utc, offset)
    }

    @Test
    fun `nanosecond fractional seconds parse`() = runTest {
        writeCredentials(oneEntry(SVC_A, "nanos", "2030-06-01T12:30:45.123456789+02:00"))
        assertEquals("nanos", session(SVC_A).token)
    }

    // ── forward compatibility and malformed input ────────────────────────────

    @Test
    fun `unknown keys are ignored so a newer CLI cannot break an older SDK`() = runTest {
        // This pins ignoreUnknownKeys. kotlinx.serialization throws on an unknown
        // key by default, so without it every field the CLI adds later would make
        // this reader fail closed against a perfectly good file.
        writeCredentials(
            """
            {
              "version": 1,
              "generated_by": "westyx-cli/9.9.9",
              "credentials": [
                {
                  "service_id": "svc-1",
                  "service_name": "checkout",
                  "tenant_id": "t-1",
                  "project_id": "p-1",
                  "endpoint": "$SVC_A",
                  "token": "future-proof",
                  "expires_at": "${NOW.plusSeconds(3600)}",
                  "environments": null,
                  "rotation_hint": {"after": "2030-01-01T00:00:00Z"}
                }
              ]
            }
            """.trimIndent()
        )
        assertEquals("future-proof", session(SVC_A).token)
    }

    @Test
    fun `every malformed shape yields no credential rather than a crash`() = runTest {
        val cases = mapOf(
            "empty list" to """{"version":1,"credentials":[]}""",
            "not json" to "]]] nope",
            "truncated" to """{"version":1,"credentials":[{"token":"t"""",
            "future version" to """{"version":2,"credentials":[${entryJson(SVC_A, "t")}]}""",
            "no version key" to """{"credentials":[${entryJson(SVC_A, "t")}]}""",
            "no token" to
                """{"version":1,"credentials":[{"endpoint":"$SVC_A","expires_at":"${NOW.plusSeconds(3600)}"}]}""",
            "unparseable expiry" to
                """{"version":1,"credentials":[{"endpoint":"$SVC_A","token":"t","expires_at":"soon"}]}""",
        )
        cases.forEach { (name, body) ->
            writeCredentials(body)
            assertNull(find(SVC_A), "case: $name")
        }
    }

    @Test
    fun `a file larger than the cap is ignored`() = runTest {
        val padding = "x".repeat(1_100_000)
        writeCredentials("""{"version":1,"padding":"$padding","credentials":[${entryJson(SVC_A, "t")}]}""")
        assertNull(find(SVC_A))
    }

    @Test
    fun `an explicit null credentials list decodes to empty, not a decode failure`() = runTest {
        writeCredentials("""{"version":1,"credentials":null}""")
        assertNull(find(SVC_A))
        assertFalse(
            log.everything().contains("could not be decoded"),
            "credentials:null should coerce to an empty list, not a caught decode error",
        )
    }

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    @Test
    fun `the credentials file is not read on the caller's dispatcher`() = runTest {
        // A malformed file makes readCredentialsFile log "could not be decoded" from
        // inside its withContext(Dispatchers.IO) block, so the record's thread is the
        // one the blocking read actually ran on.
        writeCredentials("not valid json {{{")

        newSingleThreadContext("nexus-caller-thread").use { caller ->
            withContext(caller) {
                runCatching {
                    resolveCredentialSource(
                        WifConfig(enabled = true, credential = WifCredential.Developer),
                        SVC_A,
                        noopMetadataClient(),
                        env = envOf(),
                        credentialsDir = dir,
                        clock = FIXED_CLOCK,
                        log = log,
                    )
                }
            }
        }

        val read = log.records.firstOrNull { it.pattern?.contains("could not be decoded") == true }
        assertNotNull(read, "the file read did not log a decode failure - the seam is gone")
        assertNotEquals(
            "nexus-caller-thread", read.threadName,
            "the credentials file was read on the caller's dispatcher",
        )
    }

    @Test
    fun `the golden fixture the CLI writes deserialises on every field the SDK reads`() = runTest {
        // Produced by the CLI's own devcreds.Save, so a renamed JSON key there fails
        // here rather than silently dropping a developer credential.
        val golden = javaClass.getResourceAsStream("/dev-credentials.golden.json")!!
            .bufferedReader().use { it.readText() }
        writeCredentials(golden)

        val swift = session("https://swift-ocean-a5rx7.nexus.westyx.cloud")
        assertEquals("FAKE-DEV-SESSION-TOKEN-swift-ocean-do-not-use", swift.token)
        assertEquals(Instant.parse("2099-01-01T00:00:00Z"), swift.expiresAt)

        val bold = session("https://bold-river-9xk2m.nexus.westyx.cloud:8443")
        assertEquals("FAKE-DEV-SESSION-TOKEN-bold-river-do-not-use", bold.token)
        // The +02:00 offset form resolves to the same instant as its UTC equivalent.
        assertEquals(Instant.parse("2099-06-01T20:00:00Z"), bold.expiresAt)
    }

    @Test
    fun `no Keycloak refresh token is ever read`() = runTest {
        writeCredentials(
            """
            {
              "version": 1,
              "credentials": [
                {
                  "endpoint": "$SVC_A",
                  "token": "session-token-only",
                  "expires_at": "${NOW.plusSeconds(3600)}",
                  "refresh_token": "$FORBIDDEN_REFRESH_TOKEN"
                }
              ]
            }
            """.trimIndent()
        )
        val resolved = session(SVC_A)
        assertEquals("session-token-only", resolved.token)
        assertFalse(
            log.everything().contains(FORBIDDEN_REFRESH_TOKEN),
            "a refresh token reached the log",
        )
    }

    // ── permissions ──────────────────────────────────────────────────────────

    @Test
    fun `a world-readable credentials file is refused`() = runTest {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return@runTest
        val file = writeCredentials(twoEntryFixture())
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))

        val ex = assertFailsWith<NexusWifNotConfiguredException> { find(SVC_A) }
        assertContains(ex.message ?: "", "chmod 600")
    }

    // ── refresh re-reads the source ──────────────────────────────────────────

    @Test
    fun `refresh picks up a re-run of westyx dev setup without a restart`() = runTest {
        writeCredentials(oneEntry(SVC_A, "first-token", NOW.plusSeconds(600).toString()))
        val source = resolveDeveloper(SVC_A)
        assertEquals("first-token", source.read().token)

        writeCredentials(oneEntry(SVC_A, "second-token", NOW.plusSeconds(7200).toString()))
        assertEquals("second-token", source.read().token)
    }

    @Test
    fun `refresh after the credential expires is actionable`() = runTest {
        writeCredentials(oneEntry(SVC_A, "first-token", NOW.plusSeconds(600).toString()))
        val source = resolveDeveloper(SVC_A)

        writeCredentials(oneEntry(SVC_A, "first-token", "2020-01-01T00:00:00Z"))
        val ex = assertFailsWith<NexusSessionExpiredException> { source.read() }
        assertContains(ex.message ?: "", "westyx dev setup")
    }

    // ── ordering: developer is ALWAYS last ───────────────────────────────────

    @Test
    fun `an AWS IRSA file wins over a developer credential`() = runTest {
        writeCredentials(twoEntryFixture())
        val irsa = Files.createTempFile("irsa", ".tok").also { it.writeText("irsa-jwt") }
        try {
            val source = resolveAuto(
                env = envOf(DEV_TOKEN_ENV to null, AWS_TOKEN_ENV to irsa.toString()),
            )
            assertTrue(source is WifCredentialSource.Exchange, "developer outranked a workload credential")
            assertContains(source.payload(), "irsa-jwt")
        } finally {
            Files.deleteIfExists(irsa)
        }
    }

    @Test
    fun `a GCE metadata server wins over a developer credential`() = runTest {
        writeCredentials(twoEntryFixture())
        val engine = MockEngine { request ->
            when {
                !request.url.toString().contains("metadata.google.internal") ->
                    respond("", HttpStatusCode.NotFound)
                request.url.encodedPath.endsWith("/v1/") -> respond("ok", HttpStatusCode.OK)
                else -> respond("gcp-jwt", HttpStatusCode.OK)
            }
        }
        val source = resolveAuto(engine = engine)
        assertTrue(source is WifCredentialSource.Exchange, "developer outranked the GCE metadata server")
        assertContains(source.payload(), "gcp-jwt")
    }

    @Test
    fun `auto reaches the developer credential only when nothing else answers`() = runTest {
        writeCredentials(twoEntryFixture())
        val source = resolveAuto()
        assertTrue(source is WifCredentialSource.Session)
        assertEquals("token-swift-ocean", source.read().token)
    }

    @Test
    fun `a missing credentials file is not an error under auto`() = runTest {
        dir = Files.createTempDirectory("westyx-dev-empty")
        val ex = assertFailsWith<NexusWifNotConfiguredException> { resolveAuto() }
        assertContains(ex.message ?: "", "will not fall back to API-key authentication")
        assertContains(ex.message ?: "", "westyx dev setup")
    }

    // ── the whole point: no exchange happens ─────────────────────────────────

    @Test
    fun `a developer client authenticates with the stored token and never exchanges`() = runTest {
        // A real expiry, not one pinned to the fixed clock: the client checks the
        // session against Instant.now() in applyAuth, so a fixture that is only
        // valid relative to a test clock expires the moment the wall clock passes it.
        writeCredentials(oneEntry(SVC_A, STORED_TOKEN, "2030-01-01T00:00:00Z"))
        var exchangeCalls = 0
        var syncAuth: String? = null
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> {
                    exchangeCalls++
                    respond("", HttpStatusCode.InternalServerError)
                }
                "/v1/sync" -> {
                    syncAuth = request.headers[HttpHeaders.Authorization]
                    respond(
                        """{"synced_at":"2026-01-01T00:00:00Z","key_type":"sk","service_kind":"backend",""" +
                            """"configs":{},"secrets":{},"flags":{}}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val client = NexusClient.createInternal(
            NexusConfig(baseUrl = SVC_A, wif = WifConfig(enabled = true, credential = WifCredential.Developer)),
            engine = engine,
            metadataEngine = engine,
            credentialsDir = dir,
        )
        client.close()

        assertEquals("Bearer $STORED_TOKEN", syncAuth)
        assertEquals(0, exchangeCalls, "the developer credential must not be exchanged")
    }

    @Test
    fun `an endpoint from WESTYX_SERVICE_ENDPOINT finds the same credential as the field`() = runTest {
        writeCredentials(oneEntry(SVC_A, STORED_TOKEN, "2030-01-01T00:00:00Z"))
        var syncAuth: String? = null
        val engine = MockEngine { request ->
            syncAuth = request.headers[HttpHeaders.Authorization]
            respond(
                """{"synced_at":"2026-01-01T00:00:00Z","key_type":"sk","service_kind":"backend",""" +
                    """"configs":{},"secrets":{},"flags":{}}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }

        NexusClient.createInternal(
            NexusConfig(wif = WifConfig(enabled = true, credential = WifCredential.Developer)),
            engine = engine,
            metadataEngine = engine,
            credentialsDir = dir,
            env = envOf(NexusConfig.SERVICE_ENDPOINT_ENV to " $SVC_A/ "),
        ).close()

        assertEquals("Bearer $STORED_TOKEN", syncAuth)
    }

    // ── the config directory rule mirrors Go's os.UserConfigDir ──────────────

    @Test
    fun `the config directory follows Go's rule per platform`() {
        val env = envOf(
            "HOME" to "/home/dev",
            "XDG_CONFIG_HOME" to "/xdg",
            "AppData" to """C:\Users\dev\AppData\Roaming""",
        )
        assertEquals(Path.of("/xdg/westyx"), defaultWestyxConfigDir(env, "Linux"))
        // Go does not consult XDG_CONFIG_HOME on darwin.
        assertEquals(
            Path.of("/home/dev/Library/Application Support/westyx"),
            defaultWestyxConfigDir(env, "Mac OS X"),
        )
        assertEquals(
            Path.of("""C:\Users\dev\AppData\Roaming""", "westyx"),
            defaultWestyxConfigDir(env, "Windows 11"),
        )
        assertEquals(
            Path.of("/home/dev/.config/westyx"),
            defaultWestyxConfigDir(envOf("HOME" to "/home/dev"), "Linux"),
        )
        assertNull(defaultWestyxConfigDir(envOf(), "Linux"))
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun writeCredentials(body: String): Path {
        if (!::dir.isInitialized) dir = Files.createTempDirectory("westyx-dev")
        dir.createDirectories()
        val file = dir.resolve(DEV_CREDENTIALS_FILE)
        file.writeText(body)
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        }
        return file
    }

    private suspend fun resolveDeveloper(baseUrl: String, env: EnvReader = envOf()): WifCredentialSource.Session =
        resolveCredentialSource(
            WifConfig(enabled = true, credential = WifCredential.Developer),
            baseUrl,
            noopMetadataClient(),
            env = env,
            credentialsDir = dir,
            clock = FIXED_CLOCK,
            log = log,
        ) as WifCredentialSource.Session

    private suspend fun resolveAuto(
        env: EnvReader = envOf(),
        engine: MockEngine = MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) },
    ): WifCredentialSource =
        resolveCredentialSource(
            WifConfig(enabled = true, credential = WifCredential.Auto()),
            SVC_A,
            buildMetadataClient(engine).also { toClose.add(it) },
            env = env,
            credentialsDir = dir,
            clock = FIXED_CLOCK,
            log = log,
        ).also { toClose.add(it) }

    private suspend fun session(baseUrl: String, env: EnvReader = envOf()) =
        resolveDeveloper(baseUrl, env).read()

    private suspend fun find(baseUrl: String): WifCredentialSource.Session? {
        val source = runCatching { resolveDeveloper(baseUrl) }.getOrElse { e ->
            if (e is NexusWifNotConfiguredException && e.message?.contains("chmod 600") == true) throw e
            null
        }
        return source
    }

    private fun envOf(vararg entries: Pair<String, String?>): EnvReader {
        val overrides = entries.toMap()
        return { name -> overrides[name] }
    }

    private fun noopMetadataClient(): HttpClient = buildMetadataClient(
        MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) },
    ).also { toClose.add(it) }

    private fun twoEntryFixture(): String = """
        {
          "version": 1,
          "credentials": [
            {
              "service_id": "c3d4e5f6-a7b8-9012-cdef-123456789012",
              "service_name": "my-backend-api-1",
              "tenant_id": "t-123",
              "project_id": "p-456",
              "endpoint": "$SVC_A",
              "token": "token-swift-ocean",
              "expires_at": "${NOW.plusSeconds(3600)}",
              "environments": ["develop", "test"]
            },
            {
              "service_id": "d4e5f6a7-b8c9-0123-def0-234567890123",
              "service_name": "payments-service",
              "tenant_id": "",
              "project_id": "",
              "endpoint": "$SVC_B",
              "token": "token-bold-river",
              "expires_at": "${NOW.plusSeconds(7200)}",
              "environments": null
            }
          ]
        }
    """.trimIndent()

    private fun oneEntry(endpoint: String, token: String, expiresAt: String): String =
        """{"version":1,"credentials":[{"endpoint":"$endpoint","token":"$token","expires_at":"$expiresAt"}]}"""

    private fun entryJson(endpoint: String, token: String): String =
        """{"endpoint":"$endpoint","token":"$token","expires_at":"${NOW.plusSeconds(3600)}"}"""

    private companion object {
        const val SVC_A = "https://swift-ocean-a5rx7.nexus.westyx.cloud"
        const val SVC_B = "https://bold-river-9xk2m.nexus.westyx.cloud"
        const val STORED_TOKEN = "nxs-session-stored-by-the-cli"
        const val FORBIDDEN_REFRESH_TOKEN = "keycloak-refresh-should-never-be-read"
        val NOW: Instant = Instant.parse("2026-08-07T12:00:00Z")
        val FIXED_CLOCK: Clock = Clock.fixed(NOW, ZoneOffset.UTC)
    }
}
