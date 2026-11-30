package dev.westyx.nexus

import dev.westyx.nexus.wif.DEFAULT_WIF_AUDIENCE
import dev.westyx.nexus.wif.ExchangeContext
import dev.westyx.nexus.wif.ExchangeCredential
import dev.westyx.nexus.wif.ExchangePayloadProvider
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.WifCredentialSource
import dev.westyx.nexus.wif.WifProvider
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.resolveCredentialSource
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WifCredentialTest {

    private val log = RecordingLogger()
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun tearDown() {
        toClose.forEach { runCatching { it.close() } }
        toClose.clear()
    }

    // ── the audience guard lives at construction ─────────────────────────────

    @Test
    fun `azure rejects a blank or generic-default audience at construction`() {
        listOf("", "   ", DEFAULT_WIF_AUDIENCE).forEach { audience ->
            val ex = assertFailsWith<IllegalArgumentException>("audience=\"$audience\"") {
                WifCredential.Azure(audience = audience)
            }
            assertContains(ex.message ?: "", "api://")
        }
    }

    @Test
    fun `azure accepts a null audience and a real application id uri`() {
        assertNull(WifCredential.Azure().audience)
        assertEquals("api://abc", WifCredential.Azure("api://abc").audience)
    }

    // ── every case maps to its wire provider ─────────────────────────────────

    @Test
    fun `each credential reports the provider it selects`() {
        assertEquals(WifProvider.KUBERNETES, WifCredential.Kubernetes.provider)
        assertEquals(WifProvider.AWS, WifCredential.Aws.provider)
        assertEquals(WifProvider.DEVELOPER, WifCredential.Developer.provider)
        assertEquals(WifProvider.GCP, WifCredential.Gcp().provider)
        assertEquals(WifProvider.AWS_IAM, WifCredential.AwsIam("eu-central-1").provider)
        assertEquals(WifProvider.AZURE, WifCredential.Azure().provider)
        assertEquals(WifProvider.AUTO, WifCredential.Auto().provider)
        // Custom has no wire provider: the payload is entirely caller-supplied.
        assertNull(WifCredential.Custom(oidcProviderOf("t")).provider)
    }

    // ── Custom must not leak a caller's toString into a redacted surface ─────

    @Test
    fun `Custom hides the caller provider from toString`() {
        val leaky = object : ExchangePayloadProvider {
            override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential = ExchangeCredential.Oidc("t")
            override fun toString(): String = "LeakyProvider(token=$LEAKED)"
        }
        val credential = WifCredential.Custom(leaky)
        assertEquals("WifCredential.Custom", credential.toString())

        val rendered = NexusConfig(
            baseUrl = "https://svc.example.dev",
            wif = WifConfig(enabled = true, credential = credential),
        ).toString()
        assertFalse(rendered.contains(LEAKED), "NexusConfig.toString leaked the provider: $rendered")
    }

    // ── the extension point can express a NON-OIDC credential ────────────────

    @Test
    fun `a custom aws_iam credential is written as the aws_sts_request body`() = runTest {
        val credential = ExchangeCredential.AwsIam(mapOf("Host" to "sts.eu-central-1.amazonaws.com"), "Action=x")
        val source = resolve(WifCredential.Custom(providerReturning(credential)))
        assertEquals(
            """{"provider":"aws_iam","aws_sts_request":{"headers":{"Host":"sts.eu-central-1.amazonaws.com"},"body":"Action=x"}}""",
            (source as WifCredentialSource.Exchange).payload(),
        )
    }

    @Test
    fun `a credential renders neither its token nor its signature`() {
        assertFalse(ExchangeCredential.Oidc(LEAKED).toString().contains(LEAKED))
        assertFalse(ExchangeCredential.AwsIam(mapOf("Authorization" to LEAKED), "b").toString().contains(LEAKED))
        assertFailsWith<NexusWifNotConfiguredException> { ExchangeCredential.Oidc(" ") }
    }

    @Test
    fun `the context carries the base URL host and the declared audience`() = runTest {
        var seen: ExchangeContext? = null
        val provider = object : ExchangePayloadProvider {
            override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential {
                seen = context
                return ExchangeCredential.Oidc("t")
            }
        }
        val source = resolve(WifCredential.Custom(provider, audience = "api://widget"))
        (source as WifCredentialSource.Exchange).payload()

        assertEquals("svc.example.dev", seen?.serverId)
        assertEquals("api://widget", seen?.audience)
    }

    @Test
    fun `closing the client closes the caller provider`() = runTest {
        var closed = false
        val provider = object : ExchangePayloadProvider {
            override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential = ExchangeCredential.Oidc("t")
            override fun close() {
                closed = true
            }
        }
        resolve(WifCredential.Custom(provider)).close()
        assertTrue(closed, "ExchangePayloadProvider.close() was not called")
    }

    // ── D5: the aws_iam-plus-custom-source combination is unrepresentable ────

    @Test
    fun `an aws_iam credential cannot be diverted to a bearer token`() {
        // There is no configuration that combines AwsIam with a custom source -
        // the two are separate cases of a sealed type, so the precedence bug
        // that shape allowed cannot be expressed. What survives is asserted
        // here: AwsIam names aws_iam and carries only a region.
        val credential = WifCredential.AwsIam(region = "eu-central-1")
        assertEquals(WifProvider.AWS_IAM, credential.provider)
        assertEquals("eu-central-1", credential.region)
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private suspend fun resolve(credential: WifCredential): WifCredentialSource =
        resolveCredentialSource(
            WifConfig(enabled = true, credential = credential),
            "https://svc.example.dev",
            buildMetadataClient(MockEngine { _ -> respond("", HttpStatusCode.ServiceUnavailable) })
                .also { toClose.add(it) },
            env = { null },
            log = log,
        ).also { toClose.add(it) }

    private fun providerReturning(credential: ExchangeCredential) = object : ExchangePayloadProvider {
        override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential = credential
    }

    private fun oidcProviderOf(token: String) = object : ExchangePayloadProvider {
        override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential =
            ExchangeCredential.Oidc(token)
    }

    private companion object {
        const val LEAKED = "super-secret-assertion"
    }
}
