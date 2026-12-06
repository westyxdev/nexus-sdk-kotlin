package dev.westyx.nexus

import dev.westyx.nexus.wif.AWS_TOKEN_ENV
import dev.westyx.nexus.wif.AZURE_AUTHORITY_HOST_ENV
import dev.westyx.nexus.wif.AZURE_CLIENT_ID_ENV
import dev.westyx.nexus.wif.AZURE_FEDERATED_TOKEN_ENV
import dev.westyx.nexus.wif.AZURE_TENANT_ID_ENV
import dev.westyx.nexus.wif.AutoDetectEnvironment
import dev.westyx.nexus.wif.EntraOptions
import dev.westyx.nexus.wif.EnvReader
import dev.westyx.nexus.wif.WifClients
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.WifCredentialSource
import dev.westyx.nexus.wif.autoDetectCredentialSource
import dev.westyx.nexus.wif.buildMetadataClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.http.parseUrlEncodedParameters
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WifAutoDetectPrecedenceTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val log = RecordingLogger()
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun tearDown() {
        toClose.forEach { runCatching { it.close() } }
        toClose.clear()
    }

    @Test
    fun `auto-detect prefers AWS IRSA file over Azure federated and Kubernetes SA tokens`() = runTest {
        val dir = Files.createTempDirectory("kotlin-wif-aws-prec-")
        val k8sFile = dir.resolve("k8s-token").apply { writeText("k8s-sa-jwt") }
        val awsFile = dir.resolve("aws-token").apply { writeText("aws-irsa-jwt") }
        val azureFile = dir.resolve("azure-token").apply { writeText("azure-aks-jwt") }
        try {
            val awsSource = autoDetectCredentialSource(
                credential = WifCredential.Auto(),
                baseUrl = "https://svc.example.dev",
                clients = WifClients({ noopMetadataClient() }),
                environment = AutoDetectEnvironment(
                    env = envOf(
                        AWS_TOKEN_ENV to awsFile.toString(),
                        AZURE_FEDERATED_TOKEN_ENV to azureFile.toString(),
                    ),
                    k8sTokenPath = k8sFile,
                ),
                log = log,
            ).also { toClose.add(it) }
            val awsBody = json.parseToJsonElement((awsSource as WifCredentialSource.Exchange).payload()).jsonObject
            assertEquals("aws-irsa-jwt", awsBody["oidc_token"]!!.jsonPrimitive.content)
        } finally {
            Files.deleteIfExists(k8sFile)
            Files.deleteIfExists(awsFile)
            Files.deleteIfExists(azureFile)
            Files.deleteIfExists(dir)
        }
    }

    @Test
    fun `auto-detect prefers Azure federated file over Kubernetes SA token for direct and Entra paths`() = runTest {
        val dir = Files.createTempDirectory("kotlin-wif-azure-prec-")
        val k8sFile = dir.resolve("k8s-token").apply { writeText("k8s-sa-jwt") }
        val azureFile = dir.resolve("azure-token").apply { writeText("azure-aks-jwt") }
        try {
            val azureDirect = autoDetectCredentialSource(
                credential = WifCredential.Auto(),
                baseUrl = "https://svc.example.dev",
                clients = WifClients({ noopMetadataClient() }),
                environment = AutoDetectEnvironment(
                    env = envOf(AZURE_FEDERATED_TOKEN_ENV to azureFile.toString()),
                    k8sTokenPath = k8sFile,
                ),
                log = log,
            ).also { toClose.add(it) }
            val azureBody = json.parseToJsonElement((azureDirect as WifCredentialSource.Exchange).payload()).jsonObject
            assertEquals("azure-aks-jwt", azureBody["oidc_token"]!!.jsonPrimitive.content)

            var capturedAssertion: String? = null
            val entraEngine = MockEngine { request ->
                if (request.url.encodedPath == "/tenant-1/oauth2/v2.0/token") {
                    val raw = (request.body as OutgoingContent.ByteArrayContent).bytes().toString(Charsets.UTF_8)
                    capturedAssertion = raw.parseUrlEncodedParameters()["client_assertion"]
                    respond(
                        """{"access_token":"entra-over-k8s-token"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                } else {
                    respond("", HttpStatusCode.NotFound)
                }
            }
            val entraSource = autoDetectCredentialSource(
                credential = WifCredential.Auto(audience = "api://app-1"),
                baseUrl = "https://svc.example.dev",
                clients = WifClients({ noopMetadataClient() }, EntraOptions(engine = entraEngine)),
                environment = AutoDetectEnvironment(
                    env = envOf(
                        AZURE_FEDERATED_TOKEN_ENV to azureFile.toString(),
                        AZURE_CLIENT_ID_ENV to "client-1",
                        AZURE_TENANT_ID_ENV to "tenant-1",
                        AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com",
                    ),
                    k8sTokenPath = k8sFile,
                ),
                log = log,
            ).also { toClose.add(it) }
            val entraBody = json.parseToJsonElement((entraSource as WifCredentialSource.Exchange).payload()).jsonObject
            assertEquals("entra-over-k8s-token", entraBody["oidc_token"]!!.jsonPrimitive.content)
            assertEquals("azure-aks-jwt", capturedAssertion)
        } finally {
            Files.deleteIfExists(k8sFile)
            Files.deleteIfExists(azureFile)
            Files.deleteIfExists(dir)
        }
    }

    @Test
    fun `auto-detect with api audience and missing Entra env fails closed over Kubernetes`() = runTest {
        val dir = Files.createTempDirectory("kotlin-wif-entra-fail-")
        val k8sFile = dir.resolve("k8s-token").apply { writeText("k8s-sa-jwt") }
        val azureFile = dir.resolve("azure-token").apply { writeText("azure-aks-jwt") }
        try {
            val entraEx = assertFailsWith<NexusWifNotConfiguredException> {
                autoDetectCredentialSource(
                    credential = WifCredential.Auto(audience = "api://app-1"),
                    baseUrl = "https://svc.example.dev",
                    clients = WifClients({ noopMetadataClient() }),
                    environment = AutoDetectEnvironment(
                        env = envOf(
                            AZURE_FEDERATED_TOKEN_ENV to azureFile.toString(),
                            AZURE_TENANT_ID_ENV to "tenant-1",
                            AZURE_AUTHORITY_HOST_ENV to "https://login.microsoftonline.com",
                        ),
                        k8sTokenPath = k8sFile,
                    ),
                    log = log,
                )
            }
            assertContains(entraEx.message ?: "", AZURE_CLIENT_ID_ENV)
        } finally {
            Files.deleteIfExists(k8sFile)
            Files.deleteIfExists(azureFile)
            Files.deleteIfExists(dir)
        }
    }

    @Test
    fun `auto-detect falls back to Kubernetes SA token when AWS and Azure env vars are blank or missing`() = runTest {
        val dir = Files.createTempDirectory("kotlin-wif-k8s-fallback-")
        val k8sFile = dir.resolve("k8s-token").apply { writeText("k8s-sa-jwt") }
        try {
            for (awsVal in listOf("   ", dir.resolve("missing-aws").toString())) {
                val k8sSource = autoDetectCredentialSource(
                    credential = WifCredential.Auto(),
                    baseUrl = "https://svc.example.dev",
                    clients = WifClients({ noopMetadataClient() }),
                    environment = AutoDetectEnvironment(
                        env = envOf(
                            AWS_TOKEN_ENV to awsVal,
                            AZURE_FEDERATED_TOKEN_ENV to dir.resolve("missing-azure").toString(),
                        ),
                        k8sTokenPath = k8sFile,
                    ),
                    log = log,
                ).also { toClose.add(it) }
                val k8sBody = json.parseToJsonElement((k8sSource as WifCredentialSource.Exchange).payload()).jsonObject
                assertEquals("k8s-sa-jwt", k8sBody["oidc_token"]!!.jsonPrimitive.content)
            }
        } finally {
            Files.deleteIfExists(k8sFile)
            Files.deleteIfExists(dir)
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
