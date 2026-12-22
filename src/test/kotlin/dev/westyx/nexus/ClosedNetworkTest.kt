package dev.westyx.nexus

import dev.westyx.nexus.wif.AZURE_AUTHORITY_HOST_ENV
import dev.westyx.nexus.wif.AZURE_CLIENT_ID_ENV
import dev.westyx.nexus.wif.AZURE_FEDERATED_TOKEN_ENV
import dev.westyx.nexus.wif.AZURE_TENANT_ID_ENV
import dev.westyx.nexus.wif.EnvReader
import dev.westyx.nexus.wif.WifConfig
import dev.westyx.nexus.wif.WifCredential
import dev.westyx.nexus.wif.buildMetadataClient
import dev.westyx.nexus.wif.oidcTokenProvider
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.java.Java
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClosedNetworkTest {

    private val tempDir: Path = Files.createTempDirectory("nexus-closed-network-test")
    private val closeables = mutableListOf<AutoCloseable>()
    private val pki: TestPki by lazy { TestPki.generate(tempDir) }

    @AfterTest
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
        tempDir.toFile().deleteRecursively()
    }

    // ── Config precedence & validation ───────────────────────────────────────

    @Test
    fun `explicit proxyUrl with closedNetwork false fails closed`() {
        val cfg = NexusConfig(
            baseUrl = "https://svc.nexus.internal",
            apiKey = "wxs_test",
            closedNetwork = false,
            proxyUrl = "http://127.0.0.1:24790",
        )
        assertFailsWith<NexusConfigException> {
            resolveClosedNetwork(cfg, cfg.baseUrl, emptyEnv())
        }
    }

    @Test
    fun `explicit closedNetwork false overrides env proxy vars`() {
        val cfg = NexusConfig(
            baseUrl = "https://svc.nexus.internal",
            apiKey = "wxs_test",
            closedNetwork = false,
        )
        val env = envOf(
            NexusConfig.CLOSED_NETWORK_ENV to "true",
            NexusConfig.PROXY_URL_ENV to "http://wxnet-sidecar:24790",
        )
        val resolved = resolveClosedNetwork(cfg, cfg.baseUrl, env)
        assertNull(resolved.proxyUrl)
        assertFalse(resolved.isActive)
    }

    @Test
    fun `explicit closedNetwork true honors env proxyUrl over loopback port`() {
        val cfg = NexusConfig(
            baseUrl = "https://svc.nexus.internal",
            apiKey = "wxs_test",
            closedNetwork = true,
            proxyPort = 25000,
        )
        val env = envOf(NexusConfig.PROXY_URL_ENV to "  http://wxnet-sidecar:24790/  ")
        val resolved = resolveClosedNetwork(cfg, cfg.baseUrl, env)
        assertEquals("http://wxnet-sidecar:24790", resolved.proxyUrl)
    }

    @Test
    fun `blank env vars are treated as unset and default port is 24790`() {
        val cfg = NexusConfig(
            baseUrl = "https://svc.nexus.internal",
            apiKey = "wxs_test",
        )
        val env = envOf(
            NexusConfig.CLOSED_NETWORK_ENV to "   ",
            NexusConfig.PROXY_PORT_ENV to "   ",
            NexusConfig.PROXY_URL_ENV to "   ",
            NexusConfig.CA_CERT_ENV to "   ",
        )
        assertFalse(resolveClosedNetwork(cfg, cfg.baseUrl, env).isActive)

        val enabled = resolveClosedNetwork(
            cfg.copy(closedNetwork = true),
            cfg.baseUrl,
            env,
        )
        assertEquals("http://127.0.0.1:24790", enabled.proxyUrl)
    }

    @Test
    fun `proxyUrl redacts scheme-less multi-at passwords query strings and fragments`() {
        assertEquals("***@proxy.internal:24790", redactProxyUrl("user:p@ssword@proxy.internal:24790"))
        assertEquals("http://***@proxy.internal:24790?***", redactProxyUrl("http://user:p@ss@proxy.internal:24790?token=topsecret"))
        assertEquals("http://proxy.internal:24790#***", redactProxyUrl("http://proxy.internal:24790#fragsecret"))

        val querySecret = "q-secret-value"
        val badCfg = NexusConfig(
            baseUrl = "https://svc.nexus.internal",
            apiKey = "wxs_test",
            proxyUrl = "http://proxy.internal:24790 invalid?token=$querySecret#fragsecret",
        )
        val ex = assertFailsWith<NexusConfigException> {
            resolveClosedNetwork(badCfg, badCfg.baseUrl, emptyEnv())
        }
        assertFalse(ex.message.orEmpty().contains(querySecret), "query secret leaked in error: ${ex.message}")
        assertFalse(badCfg.toString().contains(querySecret), "query secret leaked in toString(): $badCfg")
        assertFalse(badCfg.toString().contains("fragsecret"), "fragment secret leaked in toString(): $badCfg")
    }

    @Test
    fun `caCertFile accepts a valid PEM bundle prefixed with UTF-8 BOM`() {
        val bomPem = tempDir.resolve("ca-bom.pem")
        Files.writeString(bomPem, "\uFEFF" + Files.readString(pki.caPem, Charsets.UTF_8), Charsets.UTF_8)
        val cfg = NexusConfig(
            baseUrl = "https://svc.nexus.internal",
            apiKey = "wxs_test",
            caCertFile = bomPem.toString(),
        )
        val resolved = resolveClosedNetwork(cfg, cfg.baseUrl, emptyEnv())
        assertTrue(resolved.isActive)
        assertEquals(bomPem.toString(), resolved.caCertFile)
    }

    @Test
    fun `invalid proxyPort is rejected even when proxy is disabled or proxyUrl is set`() {
        for (badPort in listOf(0, -1, 65536)) {
            val cfg = NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                closedNetwork = false,
                proxyPort = badPort,
            )
            assertFailsWith<NexusConfigException> {
                resolveClosedNetwork(cfg, cfg.baseUrl, emptyEnv())
            }
        }
        for (badEnvPort in listOf("0", "70000", "abc", "24790.5")) {
            val cfg = NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                closedNetwork = false,
                proxyUrl = null,
            )
            assertFailsWith<NexusConfigException> {
                resolveClosedNetwork(cfg, cfg.baseUrl, envOf(NexusConfig.PROXY_PORT_ENV to badEnvPort))
            }
        }
    }

    @Test
    fun `invalid closedNetwork env boolean fails closed`() {
        val cfg = NexusConfig(baseUrl = "https://svc.nexus.internal", apiKey = "wxs_test")
        assertFailsWith<NexusConfigException> {
            resolveClosedNetwork(cfg, cfg.baseUrl, envOf(NexusConfig.CLOSED_NETWORK_ENV to "maybe"))
        }
    }

    @Test
    fun `http baseUrl with active proxy fails closed`() {
        val cfg = NexusConfig(
            baseUrl = "http://localhost:8080",
            apiKey = "wxs_test",
            closedNetwork = true,
        )
        val ex = assertFailsWith<NexusConfigException> {
            resolveClosedNetwork(cfg, cfg.baseUrl, emptyEnv())
        }
        assertContains(ex.message.orEmpty(), "https")
    }

    @Test
    fun `proxyUrl rejects https userinfo query fragment path empty port and control chars`() {
        val secret = "s3cr3t-proxy-pw"
        val badUrls = listOf(
            "https://proxy.internal:24790",
            "http://user:$secret@proxy.internal:24790",
            "http://user@proxy.internal:24790",
            "http://u:p@$secret@proxy.internal:24790",
            "http://proxy.internal:24790?x=1",
            "http://proxy.internal:24790#frag",
            "http://proxy.internal:24790/sub",
            "http://proxy.internal:",
            "http://proxy.internal:24790\r\nX-Injected: 1",
            "not-a-url",
        )
        for (bad in badUrls) {
            val cfg = NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                proxyUrl = bad,
            )
            val ex = assertFailsWith<NexusConfigException>("expected rejection for $bad") {
                resolveClosedNetwork(cfg, cfg.baseUrl, emptyEnv())
            }
            assertFalse(ex.message.orEmpty().contains(secret), "proxy secret leaked in error: ${ex.message}")
            assertFalse(cfg.toString().contains(secret), "proxy secret leaked in toString(): $cfg")
        }
    }

    @Test
    fun `caCertFile rejects missing directory empty comment-only malformed and non-cert files`() {
        val missing = tempDir.resolve("does-not-exist.pem")
        val empty = tempDir.resolve("empty.pem").also { Files.writeString(it, "") }
        val comments = tempDir.resolve("comments.pem").also { Files.writeString(it, "# just a comment\n\n") }
        val malformed = tempDir.resolve("bad.pem").also {
            Files.writeString(it, "-----BEGIN CERTIFICATE-----\nNOT_VALID_BASE64!!!\n-----END CERTIFICATE-----\n")
        }
        val unclosed = tempDir.resolve("unclosed.pem").also {
            Files.writeString(it, "-----BEGIN CERTIFICATE-----\nMIIB\n")
        }
        val privateKey = tempDir.resolve("key.pem").also {
            Files.writeString(it, "-----BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----\n")
        }

        for (file in listOf(missing, tempDir, empty, comments, malformed, unclosed, privateKey)) {
            val cfg = NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                caCertFile = file.toString(),
            )
            assertFailsWith<NexusConfigException>("expected rejection for $file") {
                resolveClosedNetwork(cfg, cfg.baseUrl, emptyEnv())
            }
        }
    }

    // ── Injected engine & CIO fail-closed guards ─────────────────────────────

    @Test
    fun `injected engine fails closed when proxy or caCertFile is active and succeeds otherwise`() = runTest {
        val mockEngine = MockEngine { respond(syncBody(), HttpStatusCode.OK, jsonHeaders) }
        closeables += mockEngine

        val activeCases = listOf(
            NexusConfig(baseUrl = "https://svc.nexus.internal", apiKey = "wxs_test", closedNetwork = true) to emptyEnv(),
            NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                proxyUrl = "http://127.0.0.1:24790",
            ) to emptyEnv(),
            NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                caCertFile = pki.caPem.toString(),
            ) to emptyEnv(),
            NexusConfig(baseUrl = "https://svc.nexus.internal", apiKey = "wxs_test") to
                envOf(NexusConfig.CLOSED_NETWORK_ENV to "true"),
        )
        for ((cfg, env) in activeCases) {
            assertFailsWith<NexusConfigException> {
                NexusClient.createInternal(cfg, engine = mockEngine, env = env)
            }
        }

        // Disabled or proxyPort-only must NOT fail the injected-engine guard.
        val disabledClient = NexusClient.createInternal(
            NexusConfig(
                baseUrl = "https://svc.nexus.internal",
                apiKey = "wxs_test",
                closedNetwork = false,
                proxyPort = 25001,
                logger = RecordingLogger(),
            ),
            engine = mockEngine,
            env = envOf(NexusConfig.PROXY_URL_ENV to "http://wxnet-sidecar:24790"),
        )
        disabledClient.close()
    }

    @Test
    fun `CIO engine fails closed when proxy or caCertFile is active`() = runTest {
        val proxyEx = assertFailsWith<NexusConfigException> {
            NexusClient.createInternal(
                NexusConfig(
                    baseUrl = "https://localhost:443",
                    apiKey = "wxs_test",
                    closedNetwork = true,
                    logger = RecordingLogger(),
                ),
                engineFactory = CIO,
                env = emptyEnv(),
            )
        }
        assertContains(proxyEx.message.orEmpty(), "ktor-client-okhttp")
        assertContains(proxyEx.message.orEmpty(), "ktor-client-java")

        assertFailsWith<NexusConfigException> {
            NexusClient.createInternal(
                NexusConfig(
                    baseUrl = "https://localhost:443",
                    apiKey = "wxs_test",
                    caCertFile = pki.caPem.toString(),
                    logger = RecordingLogger(),
                ),
                engineFactory = CIO,
                env = emptyEnv(),
            )
        }
    }

    // ── End-to-end TLS 1.3 CONNECT proxy + custom CA on OkHttp and Java ──────

    @Test
    fun `OkHttp engine sync stream and token-exchange work over CONNECT proxy with TLS 1_3 custom CA`() = runBlocking {
        verifyEngineOverConnectProxy(OkHttp)
    }

    @Test
    fun `Java engine sync stream and token-exchange work over CONNECT proxy with TLS 1_3 custom CA`() = runBlocking {
        verifyEngineOverConnectProxy(Java)
    }

    @Test
    fun `OkHttp engine supports CA-only direct TLS 1_3 and rejects untrusted CA and wrong hostname`() = runBlocking {
        verifyCaOnlyAndNegativeTls(OkHttp)
    }

    @Test
    fun `Java engine supports CA-only direct TLS 1_3 and rejects untrusted CA and wrong hostname`() = runBlocking {
        verifyCaOnlyAndNegativeTls(Java)
    }

    // ── WIF / Entra / metadata isolation ─────────────────────────────────────

    @Test
    fun `metadata client and Entra token client stay isolated from Nexus proxy and custom CA`() = runBlocking {
        val proxy = LocalConnectProxy().also { closeables += it }
        val entraTlsServer = LocalTlsNexusServer(pki.validSslContext).also { closeables += it }
        val nexusServer = LocalTlsNexusServer(pki.validSslContext).also { closeables += it }
        val metaServer = LocalHttpServer { _ -> "{\"access_token\":\"meta-tok\"}" }.also { closeables += it }
        val fedTokenFile = tempDir.resolve("fed.jwt").also { Files.writeString(it, "test-projected-jwt") }

        val ex = assertFailsWith<NexusInitException> {
            NexusClient.createInternal(
                NexusConfig(
                    baseUrl = "https://localhost:${nexusServer.port}",
                    wif = WifConfig(
                        enabled = true,
                        credential = WifCredential.Azure(audience = "api://nexus-test"),
                    ),
                    proxyUrl = "http://127.0.0.1:${proxy.port}",
                    caCertFile = pki.caPem.toString(),
                    logger = RecordingLogger(),
                ),
                engineFactory = OkHttp,
                env = envOf(
                    AZURE_FEDERATED_TOKEN_ENV to fedTokenFile.toString(),
                    AZURE_AUTHORITY_HOST_ENV to "https://localhost:${entraTlsServer.port}",
                    AZURE_TENANT_ID_ENV to "tenant-123",
                    AZURE_CLIENT_ID_ENV to "client-123",
                ),
            )
        }
        assertTrue(
            ex.cause is NexusWifTokenExchangeFailedException,
            "Entra call must fail custom-CA verification (isolated from caCertFile), got ${ex.cause}",
        )
        assertTrue(
            proxy.connectTargets.none { it.contains(":${entraTlsServer.port}") },
            "Entra client must bypass Nexus CONNECT proxy, got ${proxy.connectTargets}",
        )

        val metadataClient = buildMetadataClient(engine = null)
        closeables += metadataClient
        val metaResp = metadataClient.get("http://127.0.0.1:${metaServer.port}/metadata")
        assertEquals(HttpStatusCode.OK, metaResp.status)
        assertContains(metaResp.bodyAsText(), "meta-tok")
        assertTrue(proxy.connectTargets.isEmpty(), "Metadata client must bypass Nexus CONNECT proxy")
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private suspend fun verifyEngineOverConnectProxy(factory: HttpClientEngineFactory<*>) {
        val proxy = LocalConnectProxy().also { closeables += it }
        val server = LocalTlsNexusServer(pki.validSslContext).also { closeables += it }
        val connected = AtomicBoolean(false)
        val eventReceived = AtomicBoolean(false)

        val observer = object : NexusObserver {
            override fun onConnected() { connected.set(true) }
            override fun onEvent(name: String) { eventReceived.set(true) }
        }

        val client = NexusClient.createInternal(
            NexusConfig(
                baseUrl = "https://localhost:${server.port}",
                wif = WifConfig(
                    enabled = true,
                    credential = WifCredential.Custom(oidcTokenProvider { "test-oidc-jwt" }),
                ),
                observer = observer,
                caCertFile = pki.caPem.toString(),
                proxyUrl = "http://127.0.0.1:${proxy.port}",
                logger = RecordingLogger(),
            ),
            engineFactory = factory,
            env = emptyEnv(),
        )
        closeables += client

        assertEquals("hello-wxnet", client.getString("greeting", ""))
        assertTrue(server.paths.contains("/v1/auth/token-exchange"), "expected token-exchange call")
        assertTrue(server.paths.contains("/v1/sync"), "expected sync call")
        assertTrue(
            proxy.connectTargets.any { it.startsWith("localhost:${server.port}") },
            "expected CONNECT localhost:${server.port}, got ${proxy.connectTargets}",
        )

        client.connectStream()
        withTimeout(5_000) {
            while (!connected.get() || !eventReceived.get()) {
                delay(25)
            }
        }
        assertTrue(server.paths.contains("/v1/stream"), "expected SSE stream call")
        client.close()
    }

    private suspend fun verifyCaOnlyAndNegativeTls(factory: HttpClientEngineFactory<*>) {
        val proxy = LocalConnectProxy().also { closeables += it }
        val validServer = LocalTlsNexusServer(pki.validSslContext).also { closeables += it }

        // CA-only succeeds directly without touching proxy.
        val caOnlyClient = NexusClient.createInternal(
            NexusConfig(
                baseUrl = "https://localhost:${validServer.port}",
                apiKey = "wxs_test",
                caCertFile = pki.caPem.toString(),
                closedNetwork = false,
                logger = RecordingLogger(),
            ),
            engineFactory = factory,
            env = envOf(NexusConfig.PROXY_URL_ENV to "http://127.0.0.1:${proxy.port}"),
        )
        assertEquals("hello-wxnet", caOnlyClient.getString("greeting", ""))
        caOnlyClient.close()
        assertTrue(proxy.connectTargets.isEmpty(), "CA-only mode must not route through disabled proxy")

        // Without custom CA, untrusted server cert fails.
        assertFailsWith<NexusInitException> {
            NexusClient.createInternal(
                NexusConfig(
                    baseUrl = "https://localhost:${validServer.port}",
                    apiKey = "wxs_test",
                    logger = RecordingLogger(),
                ),
                engineFactory = factory,
                env = emptyEnv(),
            )
        }

        // Wrong hostname signed by the trusted custom CA MUST be rejected.
        val wrongHostServer = LocalTlsNexusServer(pki.wrongHostSslContext).also { closeables += it }
        assertFailsWith<NexusInitException> {
            NexusClient.createInternal(
                NexusConfig(
                    baseUrl = "https://localhost:${wrongHostServer.port}",
                    apiKey = "wxs_test",
                    caCertFile = pki.caPem.toString(),
                    logger = RecordingLogger(),
                ),
                engineFactory = factory,
                env = emptyEnv(),
            )
        }
    }

    private fun emptyEnv(): EnvReader = { null }

    private fun envOf(vararg entries: Pair<String, String?>): EnvReader {
        val map = entries.toMap()
        return { name -> map[name] }
    }
}

private class TestPki(
    val caPem: Path,
    val validSslContext: SSLContext,
    val wrongHostSslContext: SSLContext,
) {
    companion object {
        private const val PASS = "changeit"

        fun generate(dir: Path): TestPki {
            val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val caKs = dir.resolve("ca.p12")
            val caPem = dir.resolve("ca.pem")
            val validKs = dir.resolve("valid.p12")
            val wrongKs = dir.resolve("wrong.p12")

            runKeytool(
                keytool, "-genkeypair", "-alias", "ca", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=Westyx Test Root CA", "-validity", "2",
                "-ext", "bc:c=ca:true", "-ext", "ku:c=keyCertSign,cRLSign",
                "-keystore", caKs.toString(), "-storetype", "PKCS12",
                "-storepass", PASS, "-keypass", PASS,
            )
            runKeytool(
                keytool, "-exportcert", "-rfc", "-alias", "ca",
                "-keystore", caKs.toString(), "-storepass", PASS,
                "-file", caPem.toString(),
            )

            signLeaf(keytool, dir, caKs, validKs, "valid", "localhost", "dns:localhost,ip:127.0.0.1")
            signLeaf(keytool, dir, caKs, wrongKs, "wrong", "wrong.example.internal", "dns:wrong.example.internal")

            return TestPki(caPem, loadSslContext(validKs), loadSslContext(wrongKs))
        }

        private fun signLeaf(
            keytool: String,
            dir: Path,
            caKs: Path,
            leafKs: Path,
            name: String,
            cn: String,
            san: String,
        ) {
            val csr = dir.resolve("$name.csr")
            val cert = dir.resolve("$name.pem")
            runKeytool(
                keytool, "-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=$cn", "-validity", "2",
                "-keystore", leafKs.toString(), "-storetype", "PKCS12",
                "-storepass", PASS, "-keypass", PASS,
            )
            runKeytool(
                keytool, "-certreq", "-alias", name,
                "-keystore", leafKs.toString(), "-storepass", PASS,
                "-file", csr.toString(),
            )
            runKeytool(
                keytool, "-gencert", "-alias", "ca",
                "-keystore", caKs.toString(), "-storepass", PASS,
                "-infile", csr.toString(), "-outfile", cert.toString(),
                "-ext", "san=$san", "-ext", "eku=serverAuth", "-validity", "2",
            )
            runKeytool(
                keytool, "-importcert", "-noprompt", "-alias", "ca",
                "-keystore", leafKs.toString(), "-storepass", PASS,
                "-file", dir.resolve("ca.pem").toString(),
            )
            runKeytool(
                keytool, "-importcert", "-noprompt", "-alias", name,
                "-keystore", leafKs.toString(), "-storepass", PASS,
                "-file", cert.toString(),
            )
        }

        private fun loadSslContext(keystorePath: Path): SSLContext {
            val ks = KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(keystorePath).use { load(it, PASS.toCharArray()) }
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, PASS.toCharArray())
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(kmf.keyManagers, null, null)
            }
        }

        private fun runKeytool(vararg args: String) {
            val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "keytool failed: $out" }
        }
    }
}

private class LocalConnectProxy : Closeable {
    // nosemgrep: kotlin.lang.security.unencrypted-socket.unencrypted-socket
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int = server.localPort
    val connectTargets = CopyOnWriteArrayList<String>()
    private val closed = AtomicBoolean(false)

    init {
        thread(isDaemon = true, name = "test-connect-proxy") {
            while (!closed.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handleClient(client) }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { src ->
            val input = BufferedInputStream(src.getInputStream())
            val header = readHttpHeader(input) ?: return
            val firstLine = header.lineSequence().firstOrNull().orEmpty()
            val parts = firstLine.split(' ')
            if (parts.size < 2 || parts[0] != "CONNECT") return
            val target = parts[1]
            connectTargets += target
            val sep = target.lastIndexOf(':')
            if (sep <= 0) return
            val host = target.substring(0, sep)
            val targetPort = target.substring(sep + 1).toIntOrNull() ?: return
            // nosemgrep: kotlin.lang.security.unencrypted-socket.unencrypted-socket
            val upstream = runCatching { Socket(host, targetPort) }.getOrNull() ?: return
            upstream.use { dst ->
                src.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                src.getOutputStream().flush()
                val t1 = thread(isDaemon = true) { pump(input, dst.getOutputStream()) }
                pump(dst.getInputStream(), src.getOutputStream())
                t1.join(1_000)
            }
        }
    }

    private fun pump(input: InputStream, output: OutputStream) {
        val buf = ByteArray(8192)
        runCatching {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { server.close() }
    }
}

private class LocalTlsNexusServer(sslContext: SSLContext) : Closeable {
    private val server = (sslContext.serverSocketFactory.createServerSocket(
        0,
        50,
        InetAddress.getLoopbackAddress(),
    ) as SSLServerSocket).apply {
        enabledProtocols = arrayOf("TLSv1.3")
    }
    val port: Int = server.localPort
    val paths = CopyOnWriteArrayList<String>()
    private val closed = AtomicBoolean(false)

    init {
        thread(isDaemon = true, name = "test-tls-nexus") {
            while (!closed.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handle(sock) }
            }
        }
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream())
            val header = readHttpHeader(input) ?: return
            val path = header.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1).orEmpty().substringBefore('?')
            paths += path
            consumeBodyIfDeclared(header, input)
            when (path) {
                "/v1/auth/token-exchange" -> writeJson(
                    out,
                    """{"session_token":"sess-jwt-123","expires_in":3600,"service_kind":"backend"}""",
                )
                "/v1/sync" -> writeJson(
                    out,
                    syncBody(configs = """"greeting":{"value":"hello-wxnet","source":"service"}"""),
                )
                "/v1/stream" -> {
                    val head = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n\r\n" +
                        "event: config.updated\ndata: {}\n\n"
                    out.write(head.toByteArray(Charsets.UTF_8))
                    out.flush()
                    Thread.sleep(400)
                }
                else -> {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        }
    }

    private fun writeJson(out: OutputStream, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    override fun close() {
        closed.set(true)
        runCatching { server.close() }
    }
}

private class LocalHttpServer(private val handler: (String) -> String) : Closeable {
    // nosemgrep: kotlin.lang.security.unencrypted-socket.unencrypted-socket
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int = server.localPort
    private val closed = AtomicBoolean(false)

    init {
        thread(isDaemon = true, name = "test-http-server") {
            while (!closed.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { s ->
                        val input = BufferedInputStream(s.getInputStream())
                        val header = readHttpHeader(input) ?: return@use
                        consumeBodyIfDeclared(header, input)
                        val body = handler(header).toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().write(body)
                        s.getOutputStream().flush()
                    }
                }
            }
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { server.close() }
    }
}

private fun readHttpHeader(input: InputStream): String? {
    val buf = StringBuilder()
    while (buf.length < 16_384) {
        val ch = input.read()
        if (ch < 0) return null
        buf.append(ch.toChar())
        if (buf.endsWith("\r\n\r\n")) return buf.toString()
    }
    return null
}

private fun consumeBodyIfDeclared(header: String, input: InputStream) {
    val contentLength = header.lineSequence()
        .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.toIntOrNull()
        ?: return
    var remaining = contentLength
    val skipBuf = ByteArray(1024)
    while (remaining > 0) {
        val n = input.read(skipBuf, 0, minOf(remaining, skipBuf.size))
        if (n < 0) break
        remaining -= n
    }
}
