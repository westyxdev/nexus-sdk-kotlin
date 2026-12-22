package dev.westyx.nexus

import dev.westyx.nexus.wif.EnvReader
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.java.JavaHttpConfig
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.http.Url
import java.io.ByteArrayInputStream
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

private const val CIO_ENGINE_CONFIG = "io.ktor.client.engine.cio.CIOEngineConfig"
private const val OKHTTP_ENGINE_CONFIG = "io.ktor.client.engine.okhttp.OkHttpConfig"
private const val JAVA_ENGINE_CONFIG = "io.ktor.client.engine.java.JavaHttpConfig"
private const val MIN_PORT = 1
private const val MAX_PORT = 65_535
private const val PEM_BEGIN = "-----BEGIN CERTIFICATE-----"
private const val PEM_END = "-----END CERTIFICATE-----"
private const val MAX_CA_CERT_BYTES = 10L * 1024L * 1024L

internal data class ResolvedClosedNetwork(
    val proxyUrl: String?,
    val caCertFile: String?,
    val sslContext: SSLContext?,
    val trustManager: X509ExtendedTrustManager?,
) {
    val isActive: Boolean get() = proxyUrl != null || caCertFile != null

    override fun toString(): String =
        "ResolvedClosedNetwork(proxyUrl=${proxyUrl?.let(::redactProxyUrl)}, caCertFile=$caCertFile, " +
            "hasCustomTrust=${trustManager != null})"

    companion object {
        val DISABLED: ResolvedClosedNetwork = ResolvedClosedNetwork(
            proxyUrl = null,
            caCertFile = null,
            sslContext = null,
            trustManager = null,
        )
    }
}

/** Redacts any `userinfo@` segment so proxy credentials never leak in errors, logs, or `toString()`. */
internal fun redactProxyUrl(raw: String): String {
    val cleaned = oneLine(raw)
    val suffixIndex = cleaned.indexOfAny(charArrayOf('?', '#'))
    val base = if (suffixIndex >= 0) cleaned.substring(0, suffixIndex) else cleaned
    val suffix = if (suffixIndex >= 0) "${cleaned[suffixIndex]}***" else ""
    val schemeSep = base.indexOf("://")
    val authorityStart = if (schemeSep >= 0) schemeSep + 3 else 0
    val authorityEnd = base.indexOf('/', startIndex = authorityStart).let { if (it < 0) base.length else it }
    val authority = base.substring(authorityStart, authorityEnd)
    val at = authority.lastIndexOf('@')
    if (at < 0) return "$base$suffix"
    return base.substring(0, authorityStart) + "***@" + base.substring(authorityStart + at + 1) + suffix
}

internal fun resolveClosedNetwork(
    config: NexusConfig,
    baseUrl: String,
    env: EnvReader,
): ResolvedClosedNetwork {
    val effectivePort = resolveProxyPort(config.proxyPort, env)
    val effectiveClosedNetwork = resolveClosedNetworkFlag(config.closedNetwork, env)
    val resolvedProxyUrl = resolveEffectiveProxyUrl(config, effectiveClosedNetwork, effectivePort, env)

    if (resolvedProxyUrl != null) {
        val baseScheme = runCatching { URI(baseUrl).scheme?.lowercase() }.getOrNull()
        if (baseScheme != "https") {
            throw NexusConfigException(
                "baseUrl",
                "must use https when closed-network proxy mode is active",
            )
        }
    }

    val (caCertFile, caSource) = resolveCaCertFile(config.caCertFile, env)
    if (caCertFile == null) {
        return ResolvedClosedNetwork(
            proxyUrl = resolvedProxyUrl,
            caCertFile = null,
            sslContext = null,
            trustManager = null,
        )
    }

    val customCerts = loadPemCertificates(caCertFile, caSource)
    val trustManager = buildCompositeTrustManager(customCerts, caSource)
    val sslContext = SSLContext.getInstance("TLSv1.3").apply {
        init(null, arrayOf<TrustManager>(trustManager), null)
    }
    return ResolvedClosedNetwork(
        proxyUrl = resolvedProxyUrl,
        caCertFile = caCertFile,
        sslContext = sslContext,
        trustManager = trustManager,
    )
}

private fun resolveEffectiveProxyUrl(
    config: NexusConfig,
    effectiveClosedNetwork: Boolean,
    effectivePort: Int,
    env: EnvReader,
): String? {
    val explicitProxyUrl = config.proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitProxyUrl != null && config.closedNetwork == false) {
        throw NexusConfigException(
            "proxyUrl",
            "cannot be set when closedNetwork is explicitly false",
        )
    }
    if (config.closedNetwork == false) {
        return null
    }

    val (rawProxyUrl, proxySource) = if (explicitProxyUrl != null) {
        explicitProxyUrl to "proxyUrl"
    } else {
        env(NexusConfig.PROXY_URL_ENV)?.trim()?.takeIf { it.isNotEmpty() }?.let { it to NexusConfig.PROXY_URL_ENV }
            ?: (null to "")
    }
    return when {
        rawProxyUrl != null -> validateProxyUrl(rawProxyUrl, proxySource)
        effectiveClosedNetwork -> "http://127.0.0.1:$effectivePort"
        else -> null
    }
}

private fun resolveProxyPort(configPort: Int?, env: EnvReader): Int {
    if (configPort != null) {
        validatePortRange(configPort, "proxyPort")
        return configPort
    }
    val raw = env(NexusConfig.PROXY_PORT_ENV)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return NexusConfig.DEFAULT_PROXY_PORT
    val parsed = raw.toIntOrNull()
        ?: throw NexusConfigException(
            NexusConfig.PROXY_PORT_ENV,
            "\"${oneLine(raw)}\" is not a valid integer port in $MIN_PORT..$MAX_PORT",
        )
    validatePortRange(parsed, NexusConfig.PROXY_PORT_ENV)
    return parsed
}

private fun validatePortRange(port: Int, source: String) {
    if (port !in MIN_PORT..MAX_PORT) {
        throw NexusConfigException(source, "must be between $MIN_PORT and $MAX_PORT, got $port")
    }
}

private fun resolveClosedNetworkFlag(configFlag: Boolean?, env: EnvReader): Boolean {
    if (configFlag != null) return configFlag
    val raw = env(NexusConfig.CLOSED_NETWORK_ENV)?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return when (raw.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> throw NexusConfigException(
            NexusConfig.CLOSED_NETWORK_ENV,
            "\"${oneLine(raw)}\" is not a valid boolean (expected true, false, 1, or 0)",
        )
    }
}

private fun validateProxyUrl(raw: String, source: String): String {
    val safeDisplay = redactProxyUrl(raw)
    if (raw.any { it.isISOControl() }) {
        throw NexusConfigException(source, "must not contain control characters")
    }
    if (hasAuthorityAtSign(raw)) {
        throw NexusConfigException(source, "must not contain userinfo (got \"$safeDisplay\")")
    }
    val uri = runCatching { URI(raw) }.getOrNull()
        ?: throw NexusConfigException(source, "\"$safeDisplay\" is not a valid URL")
    val scheme = uri.scheme?.lowercase()
    val rejectReason = proxyUrlRejectReason(raw, uri, scheme)
    if (rejectReason != null) {
        throw NexusConfigException(source, rejectReason)
    }
    return "http://${uri.rawAuthority}"
}

private fun proxyUrlRejectReason(raw: String, uri: URI, scheme: String?): String? = when {
    uri.isOpaque || scheme == null -> "\"${redactProxyUrl(raw)}\" is not a valid URL"
    scheme != "http" -> "must use http:// (got scheme \"$scheme\")"
    uri.rawUserInfo != null -> "must not contain userinfo"
    uri.host.isNullOrEmpty() || uri.rawAuthority.isNullOrEmpty() -> "must have a non-empty host"
    uri.rawAuthority.endsWith(':') -> "must not have an empty port"
    uri.port != -1 && uri.port !in MIN_PORT..MAX_PORT -> "port must be between $MIN_PORT and $MAX_PORT"
    uri.rawQuery != null || '?' in raw -> "must not contain a query string"
    uri.rawFragment != null || '#' in raw -> "must not contain a fragment"
    !uri.rawPath.isNullOrEmpty() && uri.rawPath != "/" -> "must not contain a path"
    else -> null
}

private fun hasAuthorityAtSign(raw: String): Boolean {
    val schemeSep = raw.indexOf("://")
    if (schemeSep < 0) return false
    val start = schemeSep + 3
    val end = raw.indexOfAny(charArrayOf('/', '?', '#'), startIndex = start).let { if (it < 0) raw.length else it }
    return '@' in raw.substring(start, end)
}

private fun resolveCaCertFile(configPath: String?, env: EnvReader): Pair<String?, String> {
    val explicit = configPath?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit to "caCertFile"
    val fromEnv = env(NexusConfig.CA_CERT_ENV)?.trim()?.takeIf { it.isNotEmpty() }
    return if (fromEnv != null) fromEnv to NexusConfig.CA_CERT_ENV else null to ""
}

private fun loadPemCertificates(filePath: String, source: String): List<X509Certificate> {
    val safePath = oneLine(filePath)
    val path = runCatching { Path.of(filePath) }.getOrElse {
        throw NexusConfigException(source, "invalid file path")
    }
    if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
        throw NexusConfigException(source, "file \"$safePath\" does not exist or is not readable")
    }
    val size = runCatching { Files.size(path) }.getOrElse {
        throw NexusConfigException(source, "cannot stat file \"$safePath\"")
    }
    if (size > MAX_CA_CERT_BYTES) {
        throw NexusConfigException(source, "file \"$safePath\" exceeds the $MAX_CA_CERT_BYTES byte limit")
    }
    val content = runCatching { Files.readString(path, Charsets.UTF_8) }.getOrElse {
        throw NexusConfigException(source, "cannot read file \"$safePath\"")
    }
    return parsePemCertificates(content, source)
}

private fun parsePemCertificates(content: String, source: String): List<X509Certificate> {
    val factory = CertificateFactory.getInstance("X.509")
    val certs = mutableListOf<X509Certificate>()
    val block = StringBuilder()
    var inCert = false

    for (rawLine in content.removePrefix("\uFEFF").lineSequence()) {
        val line = rawLine.trim()
        when {
            line == PEM_BEGIN -> {
                if (inCert) throw NexusConfigException(source, "nested PEM certificate block")
                inCert = true
                block.setLength(0)
            }
            line == PEM_END -> {
                if (!inCert) throw NexusConfigException(source, "unexpected PEM end marker")
                certs += decodeCertificateBlock(factory, block.toString(), source)
                inCert = false
            }
            inCert -> block.append(line)
            line.isNotEmpty() && !line.startsWith('#') -> {
                throw NexusConfigException(source, "unexpected non-certificate content in PEM bundle")
            }
        }
    }
    if (inCert) {
        throw NexusConfigException(source, "unclosed PEM certificate block")
    }
    if (certs.isEmpty()) {
        throw NexusConfigException(source, "must contain at least one valid PEM X.509 certificate")
    }
    return certs
}

private fun decodeCertificateBlock(
    factory: CertificateFactory,
    base64Body: String,
    source: String,
): X509Certificate {
    val der = runCatching { Base64.getDecoder().decode(base64Body) }.getOrElse {
        throw NexusConfigException(source, "contains malformed base64 certificate data")
    }
    val cert = runCatching { factory.generateCertificate(ByteArrayInputStream(der)) }.getOrElse {
        throw NexusConfigException(source, "contains an invalid X.509 certificate")
    }
    return cert as? X509Certificate
        ?: throw NexusConfigException(source, "contains a non-X.509 certificate")
}

private fun buildCompositeTrustManager(
    customCerts: List<X509Certificate>,
    source: String,
): X509ExtendedTrustManager {
    val defaultTm = defaultExtendedTrustManager(null, source)
    val customKeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        customCerts.forEachIndexed { index, cert ->
            setCertificateEntry("wxnet-custom-ca-$index", cert)
        }
    }
    val customTm = defaultExtendedTrustManager(customKeyStore, source)
    return CompositeX509ExtendedTrustManager(defaultTm, customTm)
}

private fun defaultExtendedTrustManager(
    keyStore: KeyStore?,
    source: String,
): X509ExtendedTrustManager {
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    tmf.init(keyStore)
    val tm = tmf.trustManagers.filterIsInstance<X509ExtendedTrustManager>().firstOrNull()
    return tm ?: throw NexusConfigException(
        source,
        "JVM trust manager provider does not expose an X509ExtendedTrustManager for HTTPS hostname verification",
    )
}

/**
 * Checks the default JVM trust store first, then the custom CA store, forwarding
 * `Socket`/`SSLEngine` on every overload so HTTPS endpoint identification remains active.
 */
private class CompositeX509ExtendedTrustManager(
    private val defaultTm: X509ExtendedTrustManager,
    private val customTm: X509ExtendedTrustManager,
) : X509ExtendedTrustManager() {

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        defaultTm.checkClientTrusted(chain, authType)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) {
        defaultTm.checkClientTrusted(chain, authType, socket)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) {
        defaultTm.checkClientTrusted(chain, authType, engine)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        try {
            defaultTm.checkServerTrusted(chain, authType)
        } catch (_: CertificateException) {
            customTm.checkServerTrusted(chain, authType)
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) {
        try {
            defaultTm.checkServerTrusted(chain, authType, socket)
        } catch (_: CertificateException) {
            customTm.checkServerTrusted(chain, authType, socket)
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) {
        try {
            defaultTm.checkServerTrusted(chain, authType, engine)
        } catch (_: CertificateException) {
            customTm.checkServerTrusted(chain, authType, engine)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> =
        defaultTm.acceptedIssuers + customTm.acceptedIssuers
}

/**
 * Applies resolved proxy and custom CA settings to a classpath-discovered engine.
 * Separate helper objects ensure optional engine classes load only when selected.
 */
internal fun configureClosedNetworkEngine(
    engineConfig: HttpClientEngineConfig,
    resolved: ResolvedClosedNetwork,
) {
    if (!resolved.isActive) return
    when (engineConfig::class.java.name) {
        CIO_ENGINE_CONFIG -> throw NexusConfigException(
            "engine",
            "Ktor CIO supports TLS 1.2 only and is incompatible with wxnet closed-network TLS 1.3; " +
                "add io.ktor:ktor-client-okhttp or io.ktor:ktor-client-java instead",
        )
        OKHTTP_ENGINE_CONFIG -> OkHttpEngineConfigurator.configure(engineConfig, resolved)
        JAVA_ENGINE_CONFIG -> JavaEngineConfigurator.configure(engineConfig, resolved)
        else -> throw NexusConfigException(
            "engine",
            "unsupported Ktor HTTP client engine \"${engineConfig::class.java.name}\" for closed-network proxy or custom CA; " +
                "use io.ktor:ktor-client-okhttp or io.ktor:ktor-client-java",
        )
    }
}

private object OkHttpEngineConfigurator {
    fun configure(engineConfig: HttpClientEngineConfig, resolved: ResolvedClosedNetwork) {
        val okConfig = engineConfig as OkHttpConfig
        resolved.proxyUrl?.let { okConfig.proxy = ProxyBuilder.http(Url(it)) }
        val sslContext = resolved.sslContext
        val trustManager = resolved.trustManager
        if (sslContext != null && trustManager != null) {
            okConfig.config {
                sslSocketFactory(sslContext.socketFactory, trustManager)
            }
        }
    }
}

private object JavaEngineConfigurator {
    fun configure(engineConfig: HttpClientEngineConfig, resolved: ResolvedClosedNetwork) {
        val javaConfig = engineConfig as JavaHttpConfig
        resolved.proxyUrl?.let { javaConfig.proxy = ProxyBuilder.http(Url(it)) }
        val sslContext = resolved.sslContext
        if (sslContext != null) {
            javaConfig.config {
                sslContext(sslContext)
            }
        }
    }
}
