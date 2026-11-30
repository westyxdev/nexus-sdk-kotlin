package dev.westyx.nexus

import dev.westyx.nexus.wif.AWS_IAM_SERVER_ID_HEADER
import dev.westyx.nexus.wif.AWS_TOKEN_ENV
import dev.westyx.nexus.wif.AZURE_FEDERATED_TOKEN_ENV
import dev.westyx.nexus.wif.AwsIamExchangeRequest
import dev.westyx.nexus.wif.DEFAULT_WIF_AUDIENCE
import dev.westyx.nexus.wif.EnvReader
import dev.westyx.nexus.wif.ExchangeContext
import dev.westyx.nexus.wif.ExchangePayloadProvider
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.WifCredentialSource
import dev.westyx.nexus.wif.WifProvider
import dev.westyx.nexus.wif.azurePayloadProvider
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.exchangeRequestBody
import dev.westyx.nexus.wif.oidcTokenProvider
import dev.westyx.nexus.wif.resolveCredentialSource
import dev.westyx.nexus.wif.serverIdOf
import dev.westyx.nexus.wif.signAwsIamPayload
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WifTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val log = RecordingLogger()

    // ── https / loopback enforcement ─────────────────────────────────────────

    @Test
    fun `requireSecureBaseUrl rejects plain http on a non-loopback host`() {
        val ex = assertFailsWith<NexusException> { requireSecureBaseUrl("http://svc.example.com") }
        assertContains(ex.message ?: "", "must use https")
    }

    @Test
    fun `requireSecureBaseUrl accepts https and http loopback`() {
        requireSecureBaseUrl("https://svc.example.com")
        requireSecureBaseUrl("http://localhost:8080")
        requireSecureBaseUrl("http://127.0.0.1:8080")
        requireSecureBaseUrl("http://[::1]:8080")
    }

    @Test
    fun `isLoopbackHost matrix`() {
        assertTrue(isLoopbackHost("localhost"))
        assertTrue(isLoopbackHost("127.0.0.1"))
        assertTrue(isLoopbackHost("::1"))
        assertFalse(isLoopbackHost("svc.example.com"))
        assertFalse(isLoopbackHost("10.0.0.5"))
        assertFalse(isLoopbackHost("169.254.169.254"))
    }

    // ── fail closed ──────────────────────────────────────────────────────────

    @Test
    fun `auto-detect fails closed when no workload credential exists`() = runTest {
        // The one outcome a caller cannot detect is asking for workload identity
        // and silently getting API-key authentication instead.
        val engine = MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) }
        val client = buildMetadataClient(engine)
        try {
            val ex = assertFailsWith<NexusWifNotConfiguredException> {
                resolveCredentialSource(
                    WifConfig(enabled = true, credential = WifCredential.Auto()),
                    "https://svc.example.dev",
                    client,
                    env = envOf(AWS_TOKEN_ENV to null, AZURE_FEDERATED_TOKEN_ENV to null),
                    log = log,
                )
            }
            val message = ex.message ?: ""
            assertContains(message, "will not fall back to API-key authentication")
            // aws_iam is deliberately not auto-detected: resolvable AWS
            // credentials alone are too weak a signal.
            assertFalse(message.contains("aws_iam"), "auto-detect must not offer aws_iam: $message")
        } finally {
            client.close()
        }
    }

    @Test
    fun `a client that asked for WIF is never created when the credential is missing`() = runTest {
        val engine = MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) }
        assertFailsWith<NexusWifNotConfiguredException> {
            NexusClient.create(
                NexusConfig(
                    baseUrl = "https://svc.example.dev",
                    apiKey = "wxs_fallback_key",
                    wif = WifConfig(enabled = true, credential = WifCredential.Aws),
                ),
                engine = engine,
                metadataEngine = engine,
            )
        }
    }

    @Test
    fun `an unknown provider string cannot reach the resolver`() {
        // WifCredential is a closed set, so there is no unknown-provider arm to
        // test any more. fromWire is the single string entry point and it is a
        // parser: the unknown value stops at the caller's own boundary.
        assertNull(WifProvider.fromWire("gcp-v2"))
    }

    // ── provider token sources ───────────────────────────────────────────────

    @Test
    fun `an env-driven file token wraps into an oidc_token exchange body`() = runTest {
        val file = File.createTempFile("irsa", ".tok").apply { writeText("aws-oidc-token") }
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Aws),
                "https://svc.example.dev",
                noopMetadataClient(),
                env = envOf(AWS_TOKEN_ENV to file.absolutePath),
                log = log,
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("aws-oidc-token", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `the token file path is captured at construction, not re-read per refresh`() = runTest {
        val real = File.createTempFile("irsa-real", ".tok").apply { writeText("real-token") }
        val decoy = File.createTempFile("irsa-decoy", ".tok").apply { writeText("decoy-token") }
        var current = real.absolutePath
        val env: EnvReader = { name -> if (name == AWS_TOKEN_ENV) current else null }
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Aws),
                "https://svc.example.dev",
                noopMetadataClient(),
                env = env,
                log = log,
            )
            // The environment changes after the client was built. A provider that
            // resolved the variable per call would silently switch credential
            // files mid-flight.
            current = decoy.absolutePath
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("real-token", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            real.delete()
            decoy.delete()
        }
    }

    @Test
    fun `a missing env variable for the aws provider is reported by name`() = runTest {
        val ex = assertFailsWith<NexusWifNotConfiguredException> {
            resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Aws),
                "https://svc.example.dev",
                noopMetadataClient(),
                env = envOf(AWS_TOKEN_ENV to null),
                log = log,
            )
        }
        assertContains(ex.message ?: "", AWS_TOKEN_ENV)
    }

    @Test
    fun `gcp token source sends the Metadata-Flavor header and the audience`() = runTest {
        var seenHeader: String? = null
        var seenAudience: String? = null
        val engine = MockEngine { request ->
            seenHeader = request.headers["Metadata-Flavor"]
            seenAudience = request.url.parameters["audience"]
            respond("gcp-identity-jwt", HttpStatusCode.OK)
        }
        val client = buildMetadataClient(engine)
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Gcp()),
                "https://svc.example.dev",
                client,
                env = envOf(),
                log = log,
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("gcp-identity-jwt", body["oidc_token"]!!.jsonPrimitive.content)
            assertEquals("Google", seenHeader)
            assertEquals("westyx-nexus", seenAudience)
        } finally {
            client.close()
        }
    }

    // ── Azure IMDS: api://... and never management.azure.com ─────────────────

    @Test
    fun `azure IMDS requests the configured api audience and not management_azure_com`() = runTest {
        var seenResource: String? = null
        var seenHeader: String? = null
        val engine = MockEngine { request ->
            seenResource = request.url.parameters["resource"]
            seenHeader = request.headers["Metadata"]
            respond(
                """{"access_token":"azure-imds-jwt"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = buildMetadataClient(engine)
        try {
            val source = azurePayloadProvider(
                "api://11111111-2222-3333-4444-555555555555",
                client,
                env = envOf(AZURE_FEDERATED_TOKEN_ENV to null),
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("azure-imds-jwt", body["oidc_token"]!!.jsonPrimitive.content)
            assertEquals("true", seenHeader)
            assertEquals("api://11111111-2222-3333-4444-555555555555", seenResource)
            assertFalse((seenResource ?: "").contains("management.azure.com"))
        } finally {
            client.close()
        }
    }

    @Test
    fun `azure IMDS refuses every audience Azure AD cannot use`() = runTest {
        // WifCredential.Azure rejects the blank and default cases at construction,
        // but WifCredential.Auto reaches this path too and its audience defaults
        // to the generic one - so the guard is repeated here, not delegated.
        for (audience in listOf(null, "", "   ", DEFAULT_WIF_AUDIENCE)) {
            val ex = assertFailsWith<NexusWifNotConfiguredException>("audience=$audience") {
                azurePayloadProvider(
                    audience,
                    noopMetadataClient(),
                    env = envOf(AZURE_FEDERATED_TOKEN_ENV to null),
                )
            }
            assertContains(ex.message ?: "", "api://")
        }
    }

    @Test
    fun `auto-detect reaches Azure IMDS with the audience Auto was given`() = runTest {
        var seenResource: String? = null
        val engine = MockEngine { request ->
            when {
                request.url.toString().contains("metadata.google.internal") ->
                    respond("", HttpStatusCode.NotFound)
                request.url.encodedPath.contains("/metadata/identity/oauth2/token") -> {
                    seenResource = request.url.parameters["resource"]
                    respond(
                        """{"access_token":"azure-imds-jwt"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                else -> respond("ok", HttpStatusCode.OK) // the IMDS presence probe
            }
        }
        val client = buildMetadataClient(engine)
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Auto(audience = "api://auto-supplied")),
                "https://svc.example.dev",
                client,
                env = envOf(AWS_TOKEN_ENV to null, AZURE_FEDERATED_TOKEN_ENV to null),
                log = log,
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("azure-imds-jwt", body["oidc_token"]!!.jsonPrimitive.content)
            assertEquals("api://auto-supplied", seenResource)
        } finally {
            client.close()
        }
    }

    @Test
    fun `auto-detect refuses to send the generic default audience to Azure IMDS`() = runTest {
        val engine = MockEngine { request ->
            if (request.url.toString().contains("metadata.google.internal")) {
                respond("", HttpStatusCode.NotFound)
            } else {
                respond("ok", HttpStatusCode.OK) // Azure IMDS answers its probe
            }
        }
        val client = buildMetadataClient(engine)
        try {
            val ex = assertFailsWith<NexusWifNotConfiguredException> {
                resolveCredentialSource(
                    WifConfig(enabled = true, credential = WifCredential.Auto()),
                    "https://svc.example.dev",
                    client,
                    env = envOf(AWS_TOKEN_ENV to null, AZURE_FEDERATED_TOKEN_ENV to null),
                    log = log,
                )
            }
            assertContains(ex.message ?: "", "api://")
        } finally {
            client.close()
        }
    }

    @Test
    fun `azure prefers the federated token file when present`() = runTest {
        val file = File.createTempFile("federated", ".tok").apply { writeText("federated-jwt") }
        try {
            val source = azurePayloadProvider(
                null,
                noopMetadataClient(),
                env = envOf(AZURE_FEDERATED_TOKEN_ENV to file.absolutePath),
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("federated-jwt", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            file.delete()
        }
    }

    // ── the metadata client does not follow redirects ────────────────────────

    @Test
    fun `metadata client does not follow redirects`() = runTest {
        var callCount = 0
        val engine = MockEngine { _ ->
            callCount++
            // A spoofed metadata endpoint tries to redirect the credential-bearing
            // request. The hardened client must not follow it.
            respond(
                "",
                HttpStatusCode.Found,
                headersOf(HttpHeaders.Location, "http://attacker.example.com/steal"),
            )
        }
        val client = buildMetadataClient(engine)
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Gcp()),
                "https://svc.example.dev",
                client,
                env = envOf(),
                log = log,
            )
            assertFailsWith<NexusWifNotConfiguredException> { source.payload() }
            assertEquals(1, callCount, "the redirect was followed")
        } finally {
            client.close()
        }
    }

    @Test
    fun `an oversized metadata response is rejected while reading`() = runTest {
        // The cap has to bound the read, not just truncate an already-buffered
        // body - otherwise a rogue responder still streams unlimited data in.
        val engine = MockEngine { _ ->
            respond(
                "x".repeat(OVERSIZED_METADATA_CHARS),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentLength, OVERSIZED_METADATA_CHARS.toString()),
            )
        }
        val client = buildMetadataClient(engine)
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Gcp()),
                "https://svc.example.dev",
                client,
                env = envOf(),
                log = log,
            )
            // The oversized body yields no token, so the exchange fails closed.
            assertFailsWith<NexusWifNotConfiguredException> { source.payload() }
        } finally {
            client.close()
        }
    }

    // ── auto-detect precedence ───────────────────────────────────────────────

    @Test
    fun `auto-detect selects the AWS IRSA file over a metadata probe`() = runTest {
        val file = File.createTempFile("irsa", ".tok").apply { writeText("irsa-jwt") }
        val engine = MockEngine { _ -> respond("should-not-be-used", HttpStatusCode.OK) }
        val client = buildMetadataClient(engine)
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Auto()),
                "https://svc.example.dev",
                client,
                env = envOf(AWS_TOKEN_ENV to file.absolutePath),
                log = log,
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("irsa-jwt", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            client.close()
            file.delete()
        }
    }

    @Test
    fun `auto-detect probes the GCP metadata server when no token files exist`() = runTest {
        val engine = MockEngine { request ->
            when {
                request.url.toString().contains("metadata.google.internal") &&
                    request.url.encodedPath.endsWith("/v1/") -> respond("ok", HttpStatusCode.OK)
                request.url.toString().contains("metadata.google.internal") ->
                    respond("gcp-jwt", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = buildMetadataClient(engine)
        try {
            val source = resolveCredentialSource(
                WifConfig(enabled = true, credential = WifCredential.Auto()),
                "https://svc.example.dev",
                client,
                env = envOf(AWS_TOKEN_ENV to null, AZURE_FEDERATED_TOKEN_ENV to null),
                log = log,
            )
            val body = json.parseToJsonElement(source.payload()).jsonObject
            assertEquals("gcp-jwt", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            client.close()
        }
    }

    // ── aws_iam: signed GetCallerIdentity payload shape ──────────────────────

    @Test
    fun `aws_iam payload has the required shape and signed headers`() {
        val creds = AwsSessionCredentials.create(
            "ASIAEXAMPLE",
            "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY",
            "IQoJb3JpZ2luX2VjEXAMPLETOKEN",
        )
        val clock = Clock.fixed(Instant.parse("2026-07-03T12:00:00Z"), ZoneOffset.UTC)
        val raw =
            exchangeRequestBody(signAwsIamPayload(creds, "eu-central-1", "ultra-mountain-sisrp.westyx.dev", clock))

        val req = json.decodeFromString(AwsIamExchangeRequest.serializer(), raw)
        assertEquals(WifProvider.AWS_IAM.wire, req.provider)
        assertEquals("Action=GetCallerIdentity&Version=2011-06-15", req.awsStsRequest.body)

        val headers = req.awsStsRequest.headers
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        assertEquals("sts.eu-central-1.amazonaws.com", header("Host"))
        assertEquals("ultra-mountain-sisrp.westyx.dev", header(AWS_IAM_SERVER_ID_HEADER))
        assertEquals("20260703T120000Z", header("X-Amz-Date"))
        assertEquals("IQoJb3JpZ2luX2VjEXAMPLETOKEN", header("X-Amz-Security-Token"))

        val auth = header("Authorization") ?: error("Authorization missing")
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 "))
        val signedHeaders = Regex("SignedHeaders=([^,]+)").find(auth)!!.groupValues[1].split(";")
        for (required in listOf("host", "x-amz-date", "x-nexus-server-id", "x-amz-security-token")) {
            assertContains(signedHeaders, required)
        }
    }

    @Test
    fun `a non-default port survives into the signed X-Nexus-Server-ID`() {
        // The backend validates the signed server-id against c.Request.Host, which
        // carries the port on a non-default deployment; the scheme default is omitted.
        assertEquals("svc.example.dev:8443", serverIdOf("https://svc.example.dev:8443"))
        assertEquals("svc.example.dev", serverIdOf("https://svc.example.dev"))
        assertEquals("svc.example.dev", serverIdOf("https://svc.example.dev:443"))
        assertEquals("svc.example.dev:8080", serverIdOf("http://svc.example.dev:8080"))

        val creds = AwsBasicCredentials.create("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY")
        val clock = Clock.fixed(Instant.parse("2026-07-03T12:00:00Z"), ZoneOffset.UTC)
        val raw =
            exchangeRequestBody(signAwsIamPayload(creds, "eu-central-1", serverIdOf("https://svc.example.dev:8443"), clock))
        val req = json.decodeFromString(AwsIamExchangeRequest.serializer(), raw)
        val serverId = req.awsStsRequest.headers.entries
            .first { it.key.equals(AWS_IAM_SERVER_ID_HEADER, ignoreCase = true) }.value
        assertEquals("svc.example.dev:8443", serverId)
    }

    // ── aws_iam: SigV4 known-answer tests ────────────────────────────────────

    @Test
    fun `aws_iam SigV4 KAT vector 1 - static credentials`() {
        val creds = AwsBasicCredentials.create("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY")
        val clock = Clock.fixed(Instant.parse("2026-07-03T12:00:00Z"), ZoneOffset.UTC)
        val raw =
            exchangeRequestBody(signAwsIamPayload(creds, "eu-central-1", "ultra-mountain-sisrp.westyx.dev", clock))
        val req = json.decodeFromString(AwsIamExchangeRequest.serializer(), raw)
        val auth = req.awsStsRequest.headers.entries
            .first { it.key.equals("Authorization", ignoreCase = true) }.value

        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20260703/eu-central-1/sts/aws4_request, " +
                "SignedHeaders=content-length;content-type;host;x-amz-date;x-nexus-server-id, " +
                "Signature=898a19dcc7c2529cd29fd1cc4434b6c2c94858c2783aa761cc5e23df257db719",
            auth,
        )
    }

    @Test
    fun `aws_iam SigV4 KAT vector 2 - temporary credentials`() {
        val creds = AwsSessionCredentials.create(
            "ASIAEXAMPLE",
            "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY",
            "IQoJb3JpZ2luX2VjEXAMPLETOKEN",
        )
        val clock = Clock.fixed(Instant.parse("2026-07-03T12:00:00Z"), ZoneOffset.UTC)
        val raw =
            exchangeRequestBody(signAwsIamPayload(creds, "eu-central-1", "ultra-mountain-sisrp.westyx.dev", clock))
        val req = json.decodeFromString(AwsIamExchangeRequest.serializer(), raw)
        val auth = req.awsStsRequest.headers.entries
            .first { it.key.equals("Authorization", ignoreCase = true) }.value

        assertEquals(
            "AWS4-HMAC-SHA256 Credential=ASIAEXAMPLE/20260703/eu-central-1/sts/aws4_request, " +
                "SignedHeaders=content-length;content-type;host;x-amz-date;x-amz-security-token;x-nexus-server-id, " +
                "Signature=5f908f741d88ec6f5c732ebe2c68a6b6096c505b2e348a3a3f23119c1003390d",
            auth,
        )
    }

    // ── session TTL guard ────────────────────────────────────────────────────

    @Test
    fun `token exchange with expires_in 0 floors the TTL and does not re-exchange every call`() = runTest {
        var exchangeCount = 0
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> {
                    exchangeCount++
                    respond(
                        """{"session_token":"jwt-abc","expires_in":0,"service_kind":"backend"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                "/v1/sync" -> respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = NexusClient.create(
            NexusConfig(
                baseUrl = "https://svc.example.dev",
                wif = WifConfig(
                    enabled = true,
                    credential = WifCredential.Custom(oidcTokenProvider { "oidc-token" }),
                ),
            ),
            engine = engine,
        )
        client.sync()
        client.sync()
        assertEquals(1, exchangeCount, "expires_in=0 must be floored, not trigger a re-exchange loop")
        client.close()
    }

    @Test
    fun `a WIF-only client fails closed when the token exchange returns 401`() = runTest {
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/token-exchange" -> respond("", HttpStatusCode.Unauthorized)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertFailsWith<NexusInitException> {
            NexusClient.create(
                NexusConfig(
                    baseUrl = "https://svc.example.dev",
                    wif = WifConfig(
                    enabled = true,
                    credential = WifCredential.Custom(oidcTokenProvider { "oidc-token" }),
                ),
                ),
                engine = engine,
            )
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * An environment reader over the given entries; anything not listed is unset.
     *
     * That default is load-bearing for the auto-detect tests: it leaves
     * `WESTYX_DEV_TOKEN`, `HOME` and `XDG_CONFIG_HOME` unset, so the developer
     * step of the chain can never reach a real credential on the machine running
     * the tests. Do not replace it with a reader that falls through to
     * `System.getenv` - a developer credential would then satisfy step 6 and the
     * fails-closed tests would pass in CI and fail locally.
     */
    private fun envOf(vararg entries: Pair<String, String?>): EnvReader {
        val overrides = entries.toMap()
        return { name -> overrides[name] }
    }

    /** Every credential in this suite resolves to an exchange, not a session. */
    private suspend fun WifCredentialSource.payload(): String =
        (this as WifCredentialSource.Exchange).payload()

    private suspend fun ExchangePayloadProvider.payload(): String =
        exchangeRequestBody(resolveCredential(ExchangeContext(serverId = "svc.example.dev")))

    private fun noopMetadataClient(): HttpClient = buildMetadataClient(
        MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) },
    ).also { toClose.add(it) }

    private val toClose = mutableListOf<HttpClient>()

    @AfterTest
    fun tearDown() {
        toClose.forEach { runCatching { it.close() } }
        toClose.clear()
    }

    private companion object {
        /** Comfortably past the 64 KiB metadata cap. */
        const val OVERSIZED_METADATA_CHARS = 200_000
    }
}
