package dev.westyx.nexus

import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.oidcTokenProvider
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drives the SDK's whole credential-handling surface through a capturing logger
 * at the most verbose level and asserts that no secret material reaches it.
 *
 * Both halves matter. The SDK logs a great deal now - sync results, stream
 * transitions, WIF refreshes - and every one of those code paths sits next to a
 * value that must never be written down. A review catches this once; a test
 * catches it on every change.
 */
class LoggingSecretLeakTest {

    private companion object {
        const val TEXT_SECRET_KEY = "db.password"
        const val TEXT_SECRET_VALUE = "s3cr3t-text-value-8f2a1c"
        const val FILE_SECRET_KEY = "tls.key"
        val FILE_SECRET_VALUE = listOf("-----BEGIN ", "PRIVATE KEY-----", "zz9qq4", "-----END ", "PRIVATE KEY-----").joinToString("")
        val API_KEY = listOf("wxs", "live", "apikey", "d41d8cd98f").joinToString("_")
        val OIDC_TOKEN = listOf("eyJhbGciOiJSUzI1NiJ9", "oidc-workload-token-payload", "sig").joinToString(".")
        val SESSION_TOKEN = listOf("eyJhbGciOiJIUzI1NiJ9", "nexus-session-jwt-payload", "sig").joinToString(".")
    }

    private val secretsBody = """
        "$TEXT_SECRET_KEY": {"value": "$TEXT_SECRET_VALUE", "version": 1, "type": "text", "source": "service"},
        "$FILE_SECRET_KEY": {"value": "$FILE_SECRET_VALUE", "version": 2, "type": "file", "source": "service"}
    """.trimIndent()

    @Test
    fun `no secret value, API key or token ever reaches the logger`() = runTest {
        val log = RecordingLogger()
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> respond(
                    """{"session_token":"$SESSION_TOKEN","expires_in":3600,"service_kind":"backend"}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/v1/sync" -> respond(syncBody(secrets = secretsBody), HttpStatusCode.OK, jsonHeaders)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val client = NexusClient.create(
            NexusConfig(
                baseUrl = "https://test.westyx.dev",
                apiKey = API_KEY,
                wif = WifConfig(
                    enabled = true,
                    credential = WifCredential.Custom(oidcTokenProvider { OIDC_TOKEN }),
                ),
                logger = log,
            ),
            engine = engine,
        )

        // Exercise every path that handles credential material.
        client.sync()
        client.getSecret(TEXT_SECRET_KEY)
        client.getSecretFilePath(FILE_SECRET_KEY)
        client.close()

        val output = log.everything()
        assertTrue(output.isNotEmpty(), "the SDK must actually log something, or this test proves nothing")

        for ((what, forbidden) in listOf(
            "text secret value" to TEXT_SECRET_VALUE,
            "file secret value" to FILE_SECRET_VALUE,
            "API key" to API_KEY,
            "workload OIDC token" to OIDC_TOKEN,
            "session JWT" to SESSION_TOKEN,
        )) {
            assertFalse(output.contains(forbidden), "$what leaked into the log output:\n$output")
        }
    }

    @Test
    fun `a failing sync logs the failure without the API key`() = runTest {
        val log = RecordingLogger()
        var call = 0
        val engine = MockEngine { request ->
            call++
            when {
                request.isSync() && call == 1 -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                else -> respond("", HttpStatusCode.InternalServerError)
            }
        }
        val client = NexusClient.create(
            NexusConfig(baseUrl = "https://test.westyx.dev", apiKey = API_KEY, logger = log),
            engine = engine,
        )
        runCatching { client.sync() }
        client.close()

        val output = log.everything()
        assertTrue(output.contains("500"), "the failing status must be logged:\n$output")
        assertFalse(output.contains(API_KEY), "the API key leaked into the log output:\n$output")
    }

    @Test
    fun `NexusConfig toString redacts the API key`() {
        val rendered = NexusConfig(baseUrl = "https://test.westyx.dev", apiKey = API_KEY).toString()
        assertFalse(rendered.contains(API_KEY), "toString leaked the API key: $rendered")
        assertTrue(rendered.contains("***"), "toString should mark the key as redacted: $rendered")
    }

    @Test
    fun `the wire models redact secrets in toString and string templates`() {
        val secretValue = "s3cr3t-in-tostring-9c1"
        val sessionToken = "session-jwt-in-tostring-4b2"
        val secret = SecretEntry(value = secretValue, version = 1, source = "service")
        val sync = SyncResponse(
            syncedAt = "2026-01-01T00:00:00Z", keyType = "sk", serviceKind = "backend",
            secrets = mapOf("db.password" to secret),
        )
        val token = TokenExchangeResponse(token = sessionToken, expiresIn = 3600, serviceKind = "backend")
        val setReq = SetSecretRequest(key = "db.password", value = secretValue, type = "text")

        // Both value.toString() and "$value" - the two ways a leak actually happens.
        val renders = listOf(
            "SecretEntry" to listOf(secret.toString(), "$secret"),
            "SyncResponse" to listOf(sync.toString(), "$sync"),
            "TokenExchangeResponse" to listOf(token.toString(), "$token"),
            "SetSecretRequest" to listOf(setReq.toString(), "$setReq"),
        )
        renders.forEach { (label, forms) ->
            forms.forEach { rendered ->
                assertTrue(rendered.isNotEmpty(), "$label rendered empty")
                assertFalse(rendered.contains(secretValue), "$label leaked the secret value: $rendered")
                assertFalse(rendered.contains(sessionToken), "$label leaked the session token: $rendered")
            }
        }
        // Each still carries something identifying.
        assertContains(secret.toString(), "version=1")
        assertContains(sync.toString(), "secrets=1")
        assertContains(token.toString(), "expiresIn=3600")
        assertContains(setReq.toString(), "key=db.password")
    }
}
