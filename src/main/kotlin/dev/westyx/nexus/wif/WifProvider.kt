package dev.westyx.nexus.wif

import dev.westyx.nexus.MAX_METADATA_BYTES
import dev.westyx.nexus.NexusWifNotConfiguredException
import dev.westyx.nexus.catchingExceptCancellation
import dev.westyx.nexus.newHttpClient
import dev.westyx.nexus.readBounded
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant

/** The audience requested when a provider needs one and the caller sets none. */
public const val DEFAULT_WIF_AUDIENCE: String = "westyx-nexus"

/** Groups lazy/optional HTTP clients used during WIF credential resolution. */
internal class WifClients(
    val metadataClientProvider: () -> HttpClient,
    val entra: EntraOptions = EntraOptions(),
)

/**
 * Threaded as a parameter, never a mutable global: a process-wide test seam is
 * writable by anything on the classpath and would reach production resolution.
 */
internal typealias EnvReader = (String) -> String?

internal val systemEnvReader: EnvReader = { name -> System.getenv(name) }

internal const val K8S_TOKEN_PATH = "/var/run/secrets/kubernetes.io/serviceaccount/token"
internal const val AWS_TOKEN_ENV = "AWS_WEB_IDENTITY_TOKEN_FILE"
internal const val AZURE_FEDERATED_TOKEN_ENV = "AZURE_FEDERATED_TOKEN_FILE"

internal const val GCP_IMDS_URL =
    "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/identity"
internal const val GCP_PROBE_URL = "http://metadata.google.internal/computeMetadata/v1/"
internal const val AZURE_IMDS_URL = "http://169.254.169.254/metadata/identity/oauth2/token"
internal const val AZURE_PROBE_URL = "http://169.254.169.254/metadata/instance?api-version=2018-02-01"

// Short timeout for metadata/IMDS calls - these servers are link-local and
// respond in milliseconds; a hung request must not stall the whole exchange.
internal const val METADATA_TIMEOUT_MS = 2_000L

/**
 * Configures Workload Identity Federation.
 *
 * When [enabled] the SDK presents a workload credential instead of a static API
 * key: it exchanges it for a short-lived Nexus session JWT at
 * `POST /v1/auth/token-exchange`, or - for [WifCredential.Developer] - uses a
 * session token that `westyx dev setup` already obtained.
 *
 * Selection **fails closed**: whichever credential is chosen, a client whose
 * credential material cannot be resolved is never created. Asking for WIF and
 * getting static-API-key authentication instead is the one outcome a caller
 * cannot detect.
 */
public data class WifConfig(
    val enabled: Boolean = false,
    val credential: WifCredential = WifCredential.Auto(),
)

/**
 * Two shapes, because `developer` is not an exchange: the CLI already performed
 * it, so posting that credential to `/v1/auth/token-exchange` would be wrong.
 */
internal sealed interface WifCredentialSource : AutoCloseable {

    /** A case that owns nothing needs no override; [Exchange] owns its provider. */
    override fun close() { /* no-op default; Session owns nothing to release */ }

    /** The credential must be exchanged for a session at the token-exchange endpoint. */
    class Exchange(
        val provider: ExchangePayloadProvider,
        val context: ExchangeContext,
    ) : WifCredentialSource {
        suspend fun payload(): String = exchangeRequestBody(provider.resolveCredential(context))
        override fun close() {
            provider.close()
        }
    }

    /** [read] re-resolves on every refresh, so a re-run of `westyx dev setup` is picked up. */
    class Session(
        val read: suspend () -> DeveloperSession,
    ) : WifCredentialSource
}

/** An already-issued Nexus session token and the instant it stops being usable. */
internal data class DeveloperSession(val token: String, val expiresAt: Instant) {
    override fun toString(): String = "DeveloperSession(expiresAt=$expiresAt, token=***)"
}

@Serializable
internal data class OidcExchangeRequest(
    @SerialName("oidc_token") val oidcToken: String,
) {
    override fun toString(): String = "OidcExchangeRequest(oidcToken=***)"
}

private val exchangeJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }
private val lenientMetadataJson = Json { ignoreUnknownKeys = true }

/**
 * A hardened client for metadata / IMDS calls. No redirects (a spoofed endpoint
 * must not redirect a credential-bearing request) and no proxy, so link-local
 * requests cannot be captured. The caller owns and closes it.
 */
internal fun buildMetadataClient(engine: HttpClientEngine? = null): HttpClient {
    val configure: HttpClientConfig<*>.() -> Unit = {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = METADATA_TIMEOUT_MS
            connectTimeoutMillis = METADATA_TIMEOUT_MS
        }
        // OkHttp and Java engines fall back to ProxySelector.getDefault() (-Dhttp.proxyHost)
        // when proxy is null; Proxy.NO_PROXY forces direct link-local connections. CIO does not
        // consult JVM proxy properties and rejects Proxy.NO_PROXY, so it stays null.
        engine {
            proxy = if (this::class.java.name == "io.ktor.client.engine.cio.CIOEngineConfig") {
                null
            } else {
                Proxy.NO_PROXY
            }
        }
    }
    return newHttpClient(engine, configure)
}

/**
 * The `X-Nexus-Server-ID` an aws_iam request signs. It must equal the Host header
 * the transport sends, which the backend validates against `c.Request.Host`: a
 * non-default port is included, the scheme's default port omitted (a 443 left in
 * would fail on a standard deployment).
 */
internal fun serverIdOf(baseUrl: String): String = runCatching {
    val uri = URI(baseUrl)
    val host = uri.host ?: return@runCatching ""
    val defaultPort = if (uri.scheme?.lowercase() == "http") 80 else 443
    if (uri.port == -1 || uri.port == defaultPort) host else "$host:${uri.port}"
}.getOrNull().orEmpty().trim()

/**
 * Resolves a [WifConfig] to the credential source the client will use.
 *
 * [baseUrl]'s authority - host plus a non-default port - becomes the
 * `X-Nexus-Server-ID` an `aws_iam` request is signed against; the URL itself is
 * what a `developer` entry is matched on.
 *
 * Every path that cannot produce a credential throws
 * [NexusWifNotConfiguredException] - never a null return, never a fall-through
 * to API-key authentication.
 */
internal suspend fun resolveCredentialSource(
    config: WifConfig,
    baseUrl: String,
    metadataClient: HttpClient,
    env: EnvReader = systemEnvReader,
    credentialsDir: Path? = null,
    clock: Clock = Clock.systemUTC(),
    log: Logger,
): WifCredentialSource = resolveCredentialSource(
    config = config,
    baseUrl = baseUrl,
    clients = WifClients({ metadataClient }),
    env = env,
    credentialsDir = credentialsDir,
    clock = clock,
    log = log,
)

internal suspend fun resolveCredentialSource(
    config: WifConfig,
    baseUrl: String,
    clients: WifClients,
    env: EnvReader = systemEnvReader,
    credentialsDir: Path? = null,
    clock: Clock = Clock.systemUTC(),
    log: Logger,
): WifCredentialSource {
    require(config.enabled) { "resolveCredentialSource called with WIF disabled" }

    val serverId = serverIdOf(baseUrl)
    val credential = config.credential
    log.debug("nexus: resolving WIF credential {}", credential.provider ?: "custom")

    return when (credential) {
        WifCredential.Kubernetes -> exchangeOf(
            serverId,
            null,
            fileTokenProvider(
                path = K8S_TOKEN_PATH,
                provider = WifProvider.KUBERNETES,
                hint = "the pod must project a service-account token at $K8S_TOKEN_PATH",
            ),
        )

        WifCredential.Aws -> exchangeOf(
            serverId,
            null,
            fileTokenProvider(
                path = requireEnvPath(env, AWS_TOKEN_ENV, WifProvider.AWS),
                provider = WifProvider.AWS,
                hint = "$AWS_TOKEN_ENV must point at a readable IRSA token file",
            ),
        )

        WifCredential.Developer ->
            requireDeveloperSession(baseUrl, env, credentialsDir, clock, log)

        is WifCredential.Gcp -> {
            val client = clients.metadataClientProvider()
            exchangeOf(
                serverId,
                credential.audience,
                payloadProvider { oidcPayload(readGcpToken(credential.audience, client)) },
            )
        }

        is WifCredential.AwsIam ->
            exchangeOf(serverId, null, awsIamPayloadProvider(credential.region, serverId))

        is WifCredential.Azure -> exchangeOf(
            serverId,
            credential.audience,
            azurePayloadProvider(credential.audience, clients, env),
        )

        is WifCredential.Custom ->
            exchangeOf(serverId, credential.audience, credential.source)

        is WifCredential.Auto -> autoDetectCredentialSource(
            credential = credential,
            baseUrl = baseUrl,
            clients = clients,
            environment = AutoDetectEnvironment(
                env = env,
                credentialsDir = credentialsDir,
                clock = clock,
            ),
            log = log,
        )
    }
}

private fun exchangeOf(
    serverId: String,
    audience: String?,
    provider: ExchangePayloadProvider,
): WifCredentialSource.Exchange =
    WifCredentialSource.Exchange(provider, ExchangeContext(serverId, audience))

private inline fun payloadProvider(
    crossinline block: suspend () -> ExchangeCredential,
): ExchangePayloadProvider = object : ExchangePayloadProvider {
    override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential = block()
}

/** A raw OIDC token as the credential; null or blank is a missing credential. */
internal fun oidcPayload(token: String?): ExchangeCredential {
    if (token.isNullOrBlank()) throw NexusWifNotConfiguredException()
    return ExchangeCredential.Oidc(token)
}

/** The token-exchange request body for a credential - the one place the wire shape is written. */
internal fun exchangeRequestBody(credential: ExchangeCredential): String = when (credential) {
    is ExchangeCredential.Oidc ->
        exchangeJson.encodeToString(OidcExchangeRequest.serializer(), OidcExchangeRequest(credential.token))
    is ExchangeCredential.AwsIam -> exchangeJson.encodeToString(
        AwsIamExchangeRequest.serializer(),
        AwsIamExchangeRequest(WifProvider.AWS_IAM.wire, AwsStsRequest(credential.headers, credential.body)),
    )
}

internal suspend fun isReadableRegularFile(path: Path): Boolean = withContext(Dispatchers.IO) {
    Files.isRegularFile(path) && Files.isReadable(path)
}

/**
 * Captures one concrete path, verified readable now, so a later refresh cannot
 * be moved to a different file by an environment change.
 */
private suspend fun fileTokenProvider(
    path: String,
    provider: WifProvider,
    hint: String,
): ExchangePayloadProvider {
    val file = Path.of(path)
    if (!isReadableRegularFile(file)) {
        throw NexusWifNotConfiguredException(
            "nexus: WIF provider \"$provider\" found no readable token file at \"$path\" - $hint"
        )
    }
    return payloadProvider { oidcPayload(readTokenFile(file)) }
}

private fun requireEnvPath(env: EnvReader, name: String, provider: WifProvider): String =
    env(name)?.takeIf { it.isNotBlank() }
        ?: throw NexusWifNotConfiguredException(
            "nexus: WIF provider \"$provider\" requires the $name environment variable to name a token file"
        )

internal suspend fun readTokenFile(path: Path): String? = withContext(Dispatchers.IO) {
    runCatching {
        if (!Files.isRegularFile(path)) return@runCatching null
        val bytes = Files.newInputStream(path).use { stream ->
            stream.readNBytes((MAX_METADATA_BYTES + 1).toInt())
        }
        if (bytes.size.toLong() > MAX_METADATA_BYTES) return@runCatching null
        bytes.toString(Charsets.UTF_8).trim()
    }.getOrNull()
}

internal data class AutoDetectEnvironment(
    val env: EnvReader = systemEnvReader,
    val credentialsDir: Path? = null,
    val k8sTokenPath: Path = Path.of(K8S_TOKEN_PATH),
    val clock: Clock = Clock.systemUTC(),
)

@Suppress("LongParameterList")
internal suspend fun autoDetectCredentialSource(
    credential: WifCredential.Auto,
    baseUrl: String,
    metadataClient: HttpClient,
    env: EnvReader = systemEnvReader,
    credentialsDir: Path? = null,
    clock: Clock = Clock.systemUTC(),
    log: Logger,
): WifCredentialSource = autoDetectCredentialSource(
    credential = credential,
    baseUrl = baseUrl,
    clients = WifClients({ metadataClient }),
    environment = AutoDetectEnvironment(
        env = env,
        credentialsDir = credentialsDir,
        clock = clock,
    ),
    log = log,
)

internal suspend fun autoDetectCredentialSource(
    credential: WifCredential.Auto,
    baseUrl: String,
    clients: WifClients,
    environment: AutoDetectEnvironment = AutoDetectEnvironment(),
    log: Logger,
): WifCredentialSource {
    // Derived here rather than passed in - it is always serverIdOf(baseUrl).
    val serverId = serverIdOf(baseUrl)
    environment.env(AWS_TOKEN_ENV)?.takeIf { it.isNotBlank() && isReadableRegularFile(Path.of(it)) }?.let { path ->
        log.debug("nexus: WIF auto-detected the AWS IRSA token file")
        return exchangeOf(serverId, null, fileTokenProvider(path, WifProvider.AWS, ""))
    }
    environment.env(AZURE_FEDERATED_TOKEN_ENV)?.takeIf { it.isNotBlank() && isReadableRegularFile(Path.of(it)) }?.let {
        log.debug("nexus: WIF auto-detected the Azure federated token file")
        return exchangeOf(
            serverId,
            credential.audience,
            azurePayloadProvider(credential.audience, clients, environment.env),
        )
    }
    if (isReadableRegularFile(environment.k8sTokenPath)) {
        log.debug("nexus: WIF auto-detected the Kubernetes projected token")
        return exchangeOf(serverId, null, fileTokenProvider(environment.k8sTokenPath.toString(), WifProvider.KUBERNETES, ""))
    }
    val metadataClient = clients.metadataClientProvider()
    if (probeMetadata(metadataClient, GCP_PROBE_URL, "Metadata-Flavor", "Google")) {
        log.debug("nexus: WIF auto-detected the GCE metadata server")
        return exchangeOf(
            serverId,
            credential.audience,
            payloadProvider { oidcPayload(readGcpToken(credential.audience, metadataClient)) },
        )
    }
    if (probeMetadata(metadataClient, AZURE_PROBE_URL, "Metadata", "true")) {
        log.debug("nexus: WIF auto-detected Azure IMDS")
        return exchangeOf(
            serverId,
            credential.audience,
            azurePayloadProvider(credential.audience, WifClients({ metadataClient }, clients.entra), environment.env),
        )
    }
    developerSessionOrNull(baseUrl, environment.env, environment.credentialsDir, environment.clock, log)?.let {
        log.debug("nexus: WIF auto-detected a Westyx developer credential")
        return it
    }
    throw NexusWifNotConfiguredException(
        "nexus: WIF is enabled with the auto credential but no workload credential was found. " +
            "Probed: \$$AWS_TOKEN_ENV, \$$AZURE_FEDERATED_TOKEN_ENV, " +
            "the Kubernetes projected token ($K8S_TOKEN_PATH), " +
            "the GCE metadata server, Azure IMDS, and a Westyx " +
            "developer credential (\$$DEV_TOKEN_ENV or $DEV_CREDENTIALS_FILE - run " +
            "\"westyx dev setup --service=<your-service>\" for local development). Select a " +
            "credential explicitly, supply WifCredential.Custom, or disable WIF - the SDK will " +
            "not fall back to API-key authentication for a client that asked for WIF."
    )
}

internal suspend fun azurePayloadProvider(
    audience: String?,
    metadataClient: HttpClient,
    env: EnvReader = systemEnvReader,
    entra: EntraOptions = EntraOptions(),
): ExchangePayloadProvider = azurePayloadProvider(audience, WifClients({ metadataClient }, entra), env)

internal suspend fun azurePayloadProvider(
    audience: String?,
    clients: WifClients,
    env: EnvReader = systemEnvReader,
): ExchangePayloadProvider {
    val federated = env(AZURE_FEDERATED_TOKEN_ENV)
    if (!federated.isNullOrBlank()) {
        if (audience != null && audience.trim().startsWith(AZURE_AUDIENCE_PREFIX)) {
            return resolveAzureEntraProvider(federated, audience, clients.entra, env)
        }
        return fileTokenProvider(
            path = federated,
            provider = WifProvider.AZURE,
            hint = "$AZURE_FEDERATED_TOKEN_ENV must point at a readable projected token file",
        )
    }
    if (audience == null || !isValidAzureApiAudience(audience)) {
        throw NexusWifNotConfiguredException(
            "nexus: the Azure IMDS path requires an audience set to your app registration's " +
                "Application ID URI (api://<client-id>) with no whitespace - WifCredential.Azure(audience = ...), or " +
                "WifCredential.Auto(audience = ...) when auto-detection reaches IMDS"
        )
    }
    val metadataClient = clients.metadataClientProvider()
    return payloadProvider { oidcPayload(readAzureImdsToken(audience, metadataClient)) }
}

private suspend fun resolveAzureEntraProvider(
    federatedPath: String,
    audience: String,
    entra: EntraOptions,
    env: EnvReader,
): ExchangePayloadProvider {
    if (!isValidAzureApiAudience(audience)) {
        throw NexusWifNotConfiguredException(
            "nexus: the AKS Entra ID path requires an audience set to your app registration's " +
                "Application ID URI (api://<client-id>) with no whitespace, query string, or fragment"
        )
    }
    val file = Path.of(federatedPath)
    if (!isReadableRegularFile(file)) {
        throw NexusWifNotConfiguredException(
            "nexus: WIF provider \"${WifProvider.AZURE}\" found no readable token file at \"$federatedPath\" - " +
                "$AZURE_FEDERATED_TOKEN_ENV must point at a readable projected token file"
        )
    }
    val config = EntraEndpointConfig(
        authorityHost = validateAzureAuthorityHost(env(AZURE_AUTHORITY_HOST_ENV), entra.allowLoopbackHttp),
        tenantId = validateAzureTenantId(env(AZURE_TENANT_ID_ENV)),
        clientId = validateAzureClientId(env(AZURE_CLIENT_ID_ENV)),
        audience = audience,
    )
    val hc = entra.client ?: buildEntraTokenClient(entra.engine)
    return azureEntraPayloadProvider(file, config, hc, ownsClient = entra.client == null)
}

private suspend fun readGcpToken(audience: String, client: HttpClient): String? = catchingExceptCancellation {
    client.prepareGet(GCP_IMDS_URL) {
        parameter("audience", audience)
        parameter("format", "full")
        header("Metadata-Flavor", "Google")
    }.execute { resp ->
        if (!resp.isSuccess()) return@execute null
        resp.readBoundedMetadata("GCP metadata identity").trim()
    }
}?.takeIf { it.isNotBlank() }

@Serializable
internal data class AzureTokenResponse(
    @SerialName("access_token") val accessToken: String? = null,
) {
    override fun toString(): String = "AzureTokenResponse(accessToken=***)"
}

/** `resource` is the caller-validated api://<client-id>; never ARM. */
private suspend fun readAzureImdsToken(audience: String, client: HttpClient): String? = catchingExceptCancellation {
    client.prepareGet(AZURE_IMDS_URL) {
        parameter("api-version", "2018-02-01")
        parameter("resource", audience)
        header("Metadata", "true")
    }.execute { resp ->
        if (!resp.isSuccess()) return@execute null
        lenientMetadataJson
            .decodeFromString(AzureTokenResponse.serializer(), resp.readBoundedMetadata("Azure IMDS token"))
            .accessToken
    }
}?.takeIf { it.isNotBlank() }

/** The cap is enforced while reading, so a rogue responder cannot stream unbounded data in. */
private suspend fun HttpResponse.readBoundedMetadata(what: String): String =
    readBounded(what, MAX_METADATA_BYTES)

private fun HttpResponse.isSuccess(): Boolean = status.value in HTTP_OK_RANGE

/** True only on 2xx. Probes for presence using streaming prepareGet so the body is never buffered. */
private suspend fun probeMetadata(
    client: HttpClient,
    url: String,
    headerName: String,
    headerValue: String,
): Boolean = catchingExceptCancellation {
    client.prepareGet(url) { header(headerName, headerValue) }.execute { resp -> resp.isSuccess() }
} ?: false

private val HTTP_OK_RANGE = 200..299
