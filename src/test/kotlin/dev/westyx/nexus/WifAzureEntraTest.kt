package dev.westyx.nexus

import com.sun.net.httpserver.HttpServer
import dev.westyx.nexus.wif.AZURE_AUTHORITY_HOST_ENV
import dev.westyx.nexus.wif.AZURE_CLIENT_ID_ENV
import dev.westyx.nexus.wif.AZURE_FEDERATED_TOKEN_ENV
import dev.westyx.nexus.wif.AZURE_TENANT_ID_ENV
import dev.westyx.nexus.wif.DEFAULT_WIF_AUDIENCE
import dev.westyx.nexus.wif.ENTRA_CLIENT_ASSERTION_TYPE
import dev.westyx.nexus.wif.EntraEndpointConfig
import dev.westyx.nexus.wif.EntraOptions
import dev.westyx.nexus.wif.EnvReader
import dev.westyx.nexus.wif.ExchangeContext
import dev.westyx.nexus.wif.ExchangeCredential
import dev.westyx.nexus.wif.WifClients
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.WifCredentialSource
import dev.westyx.nexus.wif.azureEntraPayloadProvider
import dev.westyx.nexus.wif.azurePayloadProvider
import dev.westyx.nexus.wif.buildEntraTokenClient
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.isValidAzureApiAudience
import dev.westyx.nexus.wif.resolveCredentialSource
import dev.westyx.nexus.wif.validateAzureAuthorityHost
import dev.westyx.nexus.wif.validateAzureClientId
import dev.westyx.nexus.wif.validateAzureTenantId
import dev.westyx.nexus.wif.validateOidcToken
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.http.parseUrlEncodedParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WifAzureEntraTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val log = RecordingLogger()
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun tearDown() {
        toClose.forEach { runCatching { it.close() } }
        toClose.clear()
    }

    @Test
    fun `AKS Entra exchange sends client_assertion form POST and picks up rotated token file`() = runTest {
        val tokenFile = Files.createTempFile("aks-fed-", ".jwt")
        try {
            tokenFile.writeText("aks-federated-jwt-1\n")

            val tenantId = "11111111-2222-3333-4444-555555555555"
            val clientId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
            val audience = "api://99999999-8888-7777-6666-555555555555"
            val calls = AtomicInteger(0)
            var lastMethod: HttpMethod? = null
            var lastPath: String? = null
            var lastContentType: String? = null
            var lastAccept: String? = null
            var lastForm: Map<String, String> = emptyMap()

            val entraEngine = MockEngine { request ->
                val n = calls.incrementAndGet()
                lastMethod = request.method
                lastPath = request.url.encodedPath
                lastContentType = request.body.contentType?.toString() ?: request.headers[HttpHeaders.ContentType]
                lastAccept = request.headers[HttpHeaders.Accept]
                val rawBody = (request.body as OutgoingContent.ByteArrayContent).bytes().toString(Charsets.UTF_8)
                val params = rawBody.parseUrlEncodedParameters()
                lastForm = params.names().associateWith { params[it].orEmpty() }
                respond(
                    """{"token_type":"Bearer","expires_in":3600,"access_token":"entra-v2-access-token-$n"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
            val entraClient = buildEntraTokenClient(entraEngine).also { toClose.add(it) }
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                AZURE_CLIENT_ID_ENV to clientId,
                AZURE_TENANT_ID_ENV to tenantId,
                AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com/",
            )

            val provider = azurePayloadProvider(
                audience = "$audience/",
                metadataClient = noopMetadataClient(),
                env = env,
                entra = EntraOptions(client = entraClient),
            )

            val first = assertIs<ExchangeCredential.Oidc>(
                provider.resolveCredential(ExchangeContext("svc.example.dev", "$audience/"))
            )
            assertEquals("entra-v2-access-token-1", first.token)
            assertEquals(HttpMethod.Post, lastMethod)
            assertEquals("/$tenantId/oauth2/v2.0/token", lastPath)
            assertTrue(lastContentType.orEmpty().startsWith("application/x-www-form-urlencoded"))
            assertEquals("application/json", lastAccept)
            assertEquals("client_credentials", lastForm["grant_type"])
            assertEquals(clientId, lastForm["client_id"])
            assertEquals(ENTRA_CLIENT_ASSERTION_TYPE, lastForm["client_assertion_type"])
            assertEquals("aks-federated-jwt-1", lastForm["client_assertion"])
            assertEquals("$audience/.default", lastForm["scope"])

            // Simulate kubelet rotating the projected token file.
            tokenFile.writeText("aks-federated-jwt-2")
            val second = assertIs<ExchangeCredential.Oidc>(
                provider.resolveCredential(ExchangeContext("svc.example.dev", "$audience/"))
            )
            assertEquals("entra-v2-access-token-2", second.token)
            assertEquals("aks-federated-jwt-2", lastForm["client_assertion"])
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `backward-compatible direct path sends projected JWT when audience is not api-colon-slash-slash`() = runTest {
        val tokenFile = Files.createTempFile("aks-direct-", ".jwt")
        try {
            tokenFile.writeText("direct-aks-jwt")
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                AZURE_CLIENT_ID_ENV to null,
                AZURE_TENANT_ID_ENV to null,
                AZURE_AUTHORITY_HOST_ENV to null,
            )
            for (audience in listOf(null, "", DEFAULT_WIF_AUDIENCE, "https://management.azure.com")) {
                val provider = azurePayloadProvider(
                    audience = audience,
                    metadataClient = noopMetadataClient(),
                    env = env,
                )
                val cred = assertIs<ExchangeCredential.Oidc>(
                    provider.resolveCredential(ExchangeContext("svc.example.dev", audience))
                )
                assertEquals("direct-aks-jwt", cred.token, "audience=$audience")
            }
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `missing Entra environment variables fail closed naming the missing variable`() = runTest {
        val tokenFile = Files.createTempFile("aks-missing-", ".jwt")
        try {
            tokenFile.writeText("aks-jwt")
            val cases = listOf(
                Triple(null, "tenant-1", "https://login.microsoftonline.com/") to AZURE_CLIENT_ID_ENV,
                Triple("client-1", null, "https://login.microsoftonline.com/") to AZURE_TENANT_ID_ENV,
                Triple("client-1", "tenant-1", null) to AZURE_AUTHORITY_HOST_ENV,
            )
            for ((vars, expectedEnv) in cases) {
                val env = envOf(
                    AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                    AZURE_CLIENT_ID_ENV to vars.first,
                    AZURE_TENANT_ID_ENV to vars.second,
                    AZURE_AUTHORITY_HOST_ENV to vars.third,
                )
                val ex = assertFailsWith<NexusWifNotConfiguredException>("missing $expectedEnv") {
                    azurePayloadProvider("api://app-id", noopMetadataClient(), env)
                }
                assertContains(ex.message.orEmpty(), expectedEnv)
            }
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `invalid api audiences are rejected on AKS Entra path and WifCredential_Azure`() = runTest {
        val tokenFile = Files.createTempFile("aks-badaud-", ".jwt")
        try {
            tokenFile.writeText("aks-jwt")
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                AZURE_CLIENT_ID_ENV to "client-1",
                AZURE_TENANT_ID_ENV to "tenant-1",
                AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com/",
            )
            val badAudiences = listOf(
                "api://",
                "api:///",
                " api://x",
                "api://x ",
                "api://x y",
                "api://x?a=1",
                "api://x#frag",
                "api://x\n",
                "api://\u00e9",
            )
            for (bad in badAudiences) {
                assertFalse(isValidAzureApiAudience(bad), "expected invalid: $bad")
                assertFailsWith<IllegalArgumentException>("WifCredential.Azure($bad)") {
                    WifCredential.Azure(audience = bad)
                }
                assertFailsWith<NexusWifNotConfiguredException>("azurePayloadProvider($bad)") {
                    azurePayloadProvider(bad, noopMetadataClient(), env)
                }
            }
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `validateAzureAuthorityHost enforces HTTPS in production and allows loopback seam in tests`() {
        val goodCases = listOf(
            "https://login.microsoftonline.com" to "https://login.microsoftonline.com",
            "https://login.microsoftonline.com/" to "https://login.microsoftonline.com",
            "https://login.microsoftonline.us:443/" to "https://login.microsoftonline.us:443",
            "  https://login.chinacloudapi.cn/  " to "https://login.chinacloudapi.cn",
            "HTTPS://login.microsoftonline.com/" to "https://login.microsoftonline.com",
        )
        for ((raw, want) in goodCases) {
            assertEquals(want, validateAzureAuthorityHost(raw, allowLoopbackHttp = false))
        }

        val badCases = listOf(
            null,
            "",
            "   ",
            "http://login.microsoftonline.com",
            "http://127.0.0.1:8080",
            "http://localhost:8080",
            "ftp://login.microsoftonline.com",
            "file:///etc/passwd",
            "https://user:supersecret@login.microsoftonline.com",
            "https://login.microsoftonline.com?token=supersecret",
            "https://login.microsoftonline.com?",
            "https://login.microsoftonline.com#supersecret",
            "https://login.microsoftonline.com#",
            "https://login.microsoftonline.com/evil/path",
            "https://",
            "https://:443",
            "://bad-url",
            "https://login.\nmicrosoftonline.com",
        )
        for (bad in badCases) {
            val ex = assertFailsWith<NexusWifNotConfiguredException>("bad=$bad") {
                validateAzureAuthorityHost(bad, allowLoopbackHttp = false)
            }
            assertFalse(
                ex.message.orEmpty().contains("supersecret"),
                "error for $bad leaked secret: ${ex.message}",
            )
        }

        assertEquals(
            "http://127.0.0.1:12345",
            validateAzureAuthorityHost("http://127.0.0.1:12345/", allowLoopbackHttp = true),
        )
        assertEquals(
            "http://localhost:8080",
            validateAzureAuthorityHost("http://localhost:8080", allowLoopbackHttp = true),
        )
        assertEquals(
            "http://[::1]:8080",
            validateAzureAuthorityHost("http://[::1]:8080/", allowLoopbackHttp = true),
        )
        assertFailsWith<NexusWifNotConfiguredException> {
            validateAzureAuthorityHost("http://login.microsoftonline.com", allowLoopbackHttp = true)
        }
    }

    @Test
    fun `validateAzureTenantId and validateAzureClientId reject injection and malformed values`() {
        for (good in listOf("11111111-2222-3333-4444-555555555555", "contoso.onmicrosoft.com", "common")) {
            assertEquals(good, validateAzureTenantId("  $good  "))
        }
        val badTenants = listOf(
            null, "", "   ", ".", "..", "../other", "tenant/other", "tenant\\evil",
            "tenant%2fother", "tenant?a=1", "tenant#frag", "tenant id",
            ".leading", "trailing.", "a..b", "a".repeat(256),
        )
        for (bad in badTenants) {
            assertFailsWith<NexusWifNotConfiguredException>("tenant=$bad") {
                validateAzureTenantId(bad)
            }
        }

        assertEquals("client-123", validateAzureClientId("  client-123  "))
        val badClients = listOf(null, "", "  ", "id with space", "id\nnewline", "a".repeat(256), "client\u00e9")
        for (bad in badClients) {
            assertFailsWith<NexusWifNotConfiguredException>("client=$bad") {
                validateAzureClientId(bad)
            }
        }
    }

    @Test
    fun `validateOidcToken rejects blank, whitespace, control chars, and non-ASCII`() {
        assertEquals("hdr.payload.sig", validateOidcToken("  hdr.payload.sig\n"))
        for (bad in listOf(null, "", "   ", "hdr payload.sig", "hdr\tpayload", "hdr\u00e9.sig")) {
            assertFailsWith<NexusWifNotConfiguredException>("token=$bad") {
                validateOidcToken(bad)
            }
        }
    }

    @Test
    fun `non-2xx responses fail and redact error body and client_assertion`() = runTest {
        val secretAssertion = "hdr.super-secret-assertion.sig"
        val secretBodyLeak = "AADSTS70021-sensitive-echo-do-not-leak"
        val tokenFile = Files.createTempFile("aks-redact-", ".jwt")
        try {
            tokenFile.writeText(secretAssertion)
            for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized, HttpStatusCode.InternalServerError)) {
                val engine = MockEngine { _ ->
                    respond(
                        """{"error":"invalid_client","error_description":"$secretBodyLeak $secretAssertion"}""",
                        status,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                val client = buildEntraTokenClient(engine).also { toClose.add(it) }
                val provider = azureEntraPayloadProvider(
                    federatedTokenFile = tokenFile,
                    config = EntraEndpointConfig("https://login.microsoftonline.com", "tenant-1", "client-1", "api://app-1"),
                    entraClient = client,
                )
                val ex = assertFailsWith<NexusWifTokenExchangeFailedException>("status=$status") {
                    provider.resolveCredential(ExchangeContext("svc.example.dev", "api://app-1"))
                }
                val combined = "${ex.message} ${ex.cause?.message}"
                assertContains(ex.message.orEmpty(), status.value.toString())
                assertFalse(combined.contains(secretBodyLeak), "leaked body: $combined")
                assertFalse(combined.contains(secretAssertion), "leaked assertion: $combined")
            }
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `Entra client refuses redirects over real loopback HTTP and never forwards client_assertion`() = runBlocking {
        val secretAssertion = "hdr.redirect-secret.sig"
        val tokenFile = Files.createTempFile("aks-redir-", ".jwt")
        val targetHits = AtomicInteger(0)
        val targetServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        targetServer.createContext("/") { ex ->
            targetHits.incrementAndGet()
            val body = """{"access_token":"stolen"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        targetServer.start()

        val entraServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        entraServer.createContext("/") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${targetServer.address.port}/steal")
            ex.sendResponseHeaders(307, -1)
            ex.close()
        }
        entraServer.start()

        try {
            tokenFile.writeText(secretAssertion)
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                AZURE_CLIENT_ID_ENV to "client-1",
                AZURE_TENANT_ID_ENV to "tenant-1",
                AZURE_AUTHORITY_HOST_ENV to "http://127.0.0.1:${entraServer.address.port}",
            )
            val cioEngine = CIO.create().also { toClose.add(it) }
            val provider = azurePayloadProvider(
                audience = "api://app-1",
                metadataClient = noopMetadataClient(),
                env = env,
                entra = EntraOptions(engine = cioEngine, allowLoopbackHttp = true),
            ).also { toClose.add(it) }

            val ex = assertFailsWith<NexusWifTokenExchangeFailedException> {
                provider.resolveCredential(ExchangeContext("svc.example.dev", "api://app-1"))
            }
            assertEquals(0, targetHits.get(), "Entra client must never follow redirects")
            assertContains(ex.message.orEmpty(), "307")
            assertFalse("${ex.message} ${ex.cause?.message}".contains(secretAssertion))
        } finally {
            entraServer.stop(0)
            targetServer.stop(0)
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `oversized response body, malformed JSON, and empty access_token fail without leaking body`() = runTest {
        val tokenFile = Files.createTempFile("aks-malformed-", ".jwt")
        try {
            tokenFile.writeText("aks-jwt")
            val secretSnippet = "secret-malformed-body-marker"
            val cases = listOf(
                "oversized" to "a".repeat((MAX_METADATA_BYTES + 1).toInt()),
                "invalid json" to "not-json-$secretSnippet",
                "empty access_token" to """{"token_type":"Bearer","access_token":""}""",
                "blank access_token" to """{"token_type":"Bearer","access_token":"   "}""",
            )
            for ((name, responseBody) in cases) {
                val engine = MockEngine { _ ->
                    respond(
                        responseBody,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                val client = buildEntraTokenClient(engine).also { toClose.add(it) }
                val provider = azureEntraPayloadProvider(
                    federatedTokenFile = tokenFile,
                    config = EntraEndpointConfig("https://login.microsoftonline.com", "tenant-1", "client-1", "api://app-1"),
                    entraClient = client,
                )
                val ex = assertFailsWith<NexusWifTokenExchangeFailedException>(name) {
                    provider.resolveCredential(ExchangeContext("svc.example.dev", "api://app-1"))
                }
                assertFalse(
                    "${ex.message} ${ex.cause?.message}".contains(secretSnippet),
                    "$name leaked body content",
                )
            }
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `Entra exchange propagates coroutine cancellation without swallowing`() = runTest {
        val tokenFile = Files.createTempFile("aks-cancel-", ".jwt")
        try {
            tokenFile.writeText("aks-jwt")
            val engine = MockEngine { _ -> awaitCancellation() }
            val client = buildEntraTokenClient(engine).also { toClose.add(it) }
            val provider = azureEntraPayloadProvider(
                federatedTokenFile = tokenFile,
                config = EntraEndpointConfig("https://login.microsoftonline.com", "tenant-1", "client-1", "api://app-1"),
                entraClient = client,
            )
            var caught: Throwable? = null
            val job = launch {
                try {
                    provider.resolveCredential(ExchangeContext("svc.example.dev", "api://app-1"))
                } catch (e: Throwable) {
                    caught = e
                    throw e
                }
            }
            testScheduler.runCurrent()
            job.cancel("caller cancelled")
            job.join()
            assertIs<CancellationException>(caught)
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `auto-detect routes AZURE_FEDERATED_TOKEN_FILE through Entra exchange when audience is api-colon-slash-slash`() = runTest {
        val tokenFile = Files.createTempFile("aks-auto-", ".jwt")
        try {
            tokenFile.writeText("aks-auto-jwt")
            val entraEngine = MockEngine { _ ->
                respond(
                    """{"access_token":"entra-from-auto"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
            val entraClient = buildEntraTokenClient(entraEngine).also { toClose.add(it) }
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                AZURE_CLIENT_ID_ENV to "client-auto",
                AZURE_TENANT_ID_ENV to "tenant-auto",
                AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com",
            )
            val source = resolveCredentialSource(
                config = WifConfig(enabled = true, credential = WifCredential.Auto(audience = "api://auto-app")),
                baseUrl = "https://svc.example.dev",
                clients = WifClients({ noopMetadataClient() }, EntraOptions(client = entraClient)),
                env = env,
                log = log,
            ).also { toClose.add(it) }

            val payload = (source as WifCredentialSource.Exchange).payload()
            val body = json.parseToJsonElement(payload).jsonObject
            assertEquals("entra-from-auto", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `auto-detect with default audience keeps backward-compatible direct federated file path`() = runTest {
        val tokenFile = Files.createTempFile("aks-auto-direct-", ".jwt")
        try {
            tokenFile.writeText("aks-direct-auto-jwt")
            val env = envOf(AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString())
            val source = resolveCredentialSource(
                config = WifConfig(enabled = true, credential = WifCredential.Auto()),
                baseUrl = "https://svc.example.dev",
                clients = WifClients({ noopMetadataClient() }),
                env = env,
                log = log,
            ).also { toClose.add(it) }

            val payload = (source as WifCredentialSource.Exchange).payload()
            val body = json.parseToJsonElement(payload).jsonObject
            assertEquals("aks-direct-auto-jwt", body["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    @Test
    fun `explicit Azure with unreadable federated token file fails closed`() = runTest {
        val missingPath = Files.createTempDirectory("aks-missing-dir-").resolve("does-not-exist.jwt")
        try {
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to missingPath.toString(),
                AZURE_CLIENT_ID_ENV to "client-1",
                AZURE_TENANT_ID_ENV to "tenant-1",
                AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com",
            )
            assertFailsWith<NexusWifNotConfiguredException> {
                azurePayloadProvider("api://app-1", noopMetadataClient(), env)
            }
        } finally {
            Files.deleteIfExists(missingPath.parent)
        }
    }

    @Test
    fun `NexusClient end-to-end AKS Entra exchange authenticates and closes cleanly`() = runTest {
        val tokenFile = Files.createTempFile("aks-e2e-", ".jwt")
        try {
            tokenFile.writeText("aks-e2e-projected-jwt")
            var receivedNexusOidcToken: String? = null
            val engine = MockEngine { request ->
                when (request.url.encodedPath) {
                    "/tenant-e2e/oauth2/v2.0/token" -> respond(
                        """{"access_token":"entra-e2e-access-token"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                    "/v1/auth/token-exchange" -> {
                        val raw = (request.body as OutgoingContent.ByteArrayContent).bytes().toString(Charsets.UTF_8)
                        receivedNexusOidcToken = json.parseToJsonElement(raw).jsonObject["oidc_token"]?.jsonPrimitive?.content
                        jsonOk("""{"session_token":"nexus-sess-1","expires_in":1800,"service_kind":"backend"}""")
                    }
                    "/v1/sync" -> jsonOk(syncBody())
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
            val env = envOf(
                AZURE_FEDERATED_TOKEN_ENV to tokenFile.toString(),
                AZURE_CLIENT_ID_ENV to "client-e2e",
                AZURE_TENANT_ID_ENV to "tenant-e2e",
                AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com",
            )
            val client = NexusClient.createInternal(
                config = testConfig(
                    apiKey = null,
                    wif = WifConfig(enabled = true, credential = WifCredential.Azure(audience = "api://app-e2e")),
                ),
                engine = engine,
                env = env,
            )
            try {
                assertEquals("entra-e2e-access-token", receivedNexusOidcToken)
            } finally {
                client.close()
            }
        } finally {
            Files.deleteIfExists(tokenFile)
        }
    }

    private fun envOf(vararg entries: Pair<String, String?>): EnvReader {
        val overrides = entries.toMap()
        return { name -> overrides[name] }
    }

    private fun noopMetadataClient(): HttpClient = buildMetadataClient(
        MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) },
    ).also { toClose.add(it) }
}
