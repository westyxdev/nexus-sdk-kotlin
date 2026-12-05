package dev.westyx.nexus.wif

import dev.westyx.nexus.MAX_METADATA_BYTES
import dev.westyx.nexus.NexusWifNotConfiguredException
import dev.westyx.nexus.NexusWifTokenExchangeFailedException
import dev.westyx.nexus.isLoopbackHost
import dev.westyx.nexus.newHttpClient
import dev.westyx.nexus.readBounded
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Path

internal const val AZURE_CLIENT_ID_ENV = "AZURE_CLIENT_ID"
internal const val AZURE_TENANT_ID_ENV = "AZURE_TENANT_ID"
internal const val AZURE_AUTHORITY_HOST_ENV = "AZURE_AUTHORITY_HOST"
internal const val ENTRA_CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
internal const val ENTRA_TOKEN_TIMEOUT_MS = 10_000L

internal const val AZURE_AUDIENCE_PREFIX = "api://"
private const val MAX_AZURE_ID_LENGTH = 255
private const val PRINTABLE_ASCII_MIN = 0x21
private const val PRINTABLE_ASCII_MAX = 0x7e

private val entraJson = Json { ignoreUnknownKeys = true }

/**
 * Configuration for creating or injecting the Entra ID HTTP client.
 * [allowLoopbackHttp] is an internal test seam for loopback mock servers.
 */
internal class EntraOptions(
    val engine: HttpClientEngine? = null,
    val client: HttpClient? = null,
    val allowLoopbackHttp: Boolean = false,
)

/** Validated parameters for an Entra ID v2.0 `client_assertion` token exchange. */
internal data class EntraEndpointConfig(
    val authorityHost: String,
    val tenantId: String,
    val clientId: String,
    val audience: String,
)

/**
 * Validates an Entra ID Application ID URI (`api://<client-id>`) without trimming:
 * must start with `api://`, contain only printable non-whitespace ASCII (`0x21..0x7e`),
 * contain no `?` or `#`, and carry a non-empty identifier after stripping `api://`
 * and trailing `/`.
 */
internal fun isValidAzureApiAudience(audience: String): Boolean {
    if (!audience.startsWith(AZURE_AUDIENCE_PREFIX)) return false
    if (audience.any { it.code !in PRINTABLE_ASCII_MIN..PRINTABLE_ASCII_MAX }) return false
    if ('?' in audience || '#' in audience) return false
    val id = audience.removePrefix(AZURE_AUDIENCE_PREFIX).trimEnd('/')
    return id.isNotEmpty()
}

/**
 * Validates a projected OIDC token: non-empty after trim, printable non-whitespace
 * ASCII (`0x21..0x7e`) only.
 */
internal fun validateOidcToken(raw: String?): String {
    val token = raw?.trim().orEmpty()
    if (token.isEmpty()) {
        throw NexusWifNotConfiguredException("nexus: the OIDC token is empty")
    }
    if (token.any { it.code !in PRINTABLE_ASCII_MIN..PRINTABLE_ASCII_MAX }) {
        throw NexusWifNotConfiguredException(
            "nexus: the OIDC token contains whitespace, a control character, or non-ASCII"
        )
    }
    return token
}

/** Validates `AZURE_CLIENT_ID`: non-empty after trim, max 255 chars, printable ASCII `0x21..0x7e`. */
internal fun validateAzureClientId(raw: String?): String {
    val clientId = raw?.trim().orEmpty()
    if (clientId.isEmpty()) {
        throw NexusWifNotConfiguredException("nexus: $AZURE_CLIENT_ID_ENV is not set")
    }
    if (clientId.length > MAX_AZURE_ID_LENGTH ||
        clientId.any { it.code !in PRINTABLE_ASCII_MIN..PRINTABLE_ASCII_MAX }
    ) {
        throw NexusWifNotConfiguredException("nexus: invalid $AZURE_CLIENT_ID_ENV")
    }
    return clientId
}

/**
 * Validates `AZURE_TENANT_ID` to prevent path traversal or URL injection into the
 * Entra ID token endpoint: non-empty after trim, max 255 chars, no leading/trailing `.`,
 * no `..`, only `[A-Za-z0-9-.]`.
 */
internal fun validateAzureTenantId(raw: String?): String {
    val tenantId = raw?.trim().orEmpty()
    if (tenantId.isEmpty()) {
        throw NexusWifNotConfiguredException("nexus: $AZURE_TENANT_ID_ENV is not set")
    }
    val badShape = tenantId.length > MAX_AZURE_ID_LENGTH ||
        tenantId.startsWith('.') ||
        tenantId.endsWith('.') ||
        tenantId.contains("..")
    if (badShape || tenantId.any { !isTenantIdChar(it) }) {
        throw NexusWifNotConfiguredException("nexus: invalid $AZURE_TENANT_ID_ENV")
    }
    return tenantId
}

private fun isTenantIdChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '.'

/**
 * Validates `AZURE_AUTHORITY_HOST`. HTTPS is required in production;
 * [allowLoopbackHttp] is an internal test seam for loopback mock servers.
 */
internal fun validateAzureAuthorityHost(
    raw: String?,
    allowLoopbackHttp: Boolean = false,
): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) {
        throw NexusWifNotConfiguredException("nexus: $AZURE_AUTHORITY_HOST_ENV is not set")
    }
    if (trimmed.any { it.isISOControl() }) {
        throw NexusWifNotConfiguredException("nexus: invalid $AZURE_AUTHORITY_HOST_ENV")
    }
    val uri = runCatching { URI(trimmed) }.getOrNull()
        ?: throw NexusWifNotConfiguredException(
            "nexus: invalid $AZURE_AUTHORITY_HOST_ENV: it does not parse as a URL"
        )
    rejectUnsafeAuthorityComponents(uri, trimmed)
    val host = uri.host
    val rawAuthority = uri.rawAuthority
    if (uri.isOpaque || host.isNullOrEmpty() || rawAuthority.isNullOrEmpty()) {
        throw NexusWifNotConfiguredException("nexus: invalid $AZURE_AUTHORITY_HOST_ENV: missing host")
    }
    val scheme = uri.scheme?.lowercase()
    val schemeAllowed = scheme == "https" ||
        (scheme == "http" && allowLoopbackHttp && isLoopbackHost(host))
    if (!schemeAllowed) {
        throw NexusWifNotConfiguredException("nexus: $AZURE_AUTHORITY_HOST_ENV must use https")
    }
    return "$scheme://$rawAuthority"
}

private fun rejectUnsafeAuthorityComponents(uri: URI, trimmed: String) {
    val reason = when {
        uri.rawUserInfo != null -> "credentials in the URL are not allowed"
        uri.rawQuery != null || '?' in trimmed -> "a query string is not allowed"
        uri.rawFragment != null || '#' in trimmed -> "a fragment is not allowed"
        !uri.rawPath.isNullOrEmpty() && uri.rawPath != "/" -> "a path is not allowed"
        else -> null
    }
    if (reason != null) {
        throw NexusWifNotConfiguredException("nexus: invalid $AZURE_AUTHORITY_HOST_ENV: $reason")
    }
}

/**
 * Hardened HTTP client for Entra ID `client_assertion` token exchanges:
 * refuses redirects (so `client_assertion` is never forwarded), keeps no cookies,
 * and bounds every request to [ENTRA_TOKEN_TIMEOUT_MS].
 */
internal fun buildEntraTokenClient(engine: HttpClientEngine? = null): HttpClient =
    newHttpClient(engine) {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = ENTRA_TOKEN_TIMEOUT_MS
            connectTimeoutMillis = ENTRA_TOKEN_TIMEOUT_MS
        }
    }

/**
 * Exchanges the AKS Workload Identity projected JWT from [federatedTokenFile] at
 * Entra ID's v2.0 token endpoint for an Entra ID access token scoped to
 * `<audience>/.default`. Re-reads [federatedTokenFile] on every refresh so kubelet
 * token rotation is picked up automatically.
 */
internal fun azureEntraPayloadProvider(
    federatedTokenFile: Path,
    config: EntraEndpointConfig,
    entraClient: HttpClient,
    ownsClient: Boolean = false,
): ExchangePayloadProvider {
    val endpoint = "${config.authorityHost}/${config.tenantId}/oauth2/v2.0/token"
    val scope = "${config.audience.trimEnd('/')}/.default"
    return object : ExchangePayloadProvider {
        override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential {
            val assertion = validateOidcToken(readTokenFile(federatedTokenFile))
            val accessToken = exchangeEntraToken(entraClient, endpoint, config.clientId, assertion, scope)
            return ExchangeCredential.Oidc(accessToken)
        }

        override fun close() {
            if (ownsClient) {
                entraClient.close()
            }
        }
    }
}

private suspend fun exchangeEntraToken(
    client: HttpClient,
    endpoint: String,
    clientId: String,
    assertion: String,
    scope: String,
): String {
    val formParameters = Parameters.build {
        append("grant_type", "client_credentials")
        append("client_id", clientId)
        append("client_assertion_type", ENTRA_CLIENT_ASSERTION_TYPE)
        append("client_assertion", assertion)
        append("scope", scope)
    }
    val body = try {
        client.preparePost(endpoint) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            setBody(FormDataContent(formParameters))
        }.execute { resp ->
            if (resp.status != HttpStatusCode.OK) {
                throw NexusWifTokenExchangeFailedException(
                    "nexus: Azure Entra ID token endpoint returned ${resp.status.value}"
                )
            }
            resp.readBounded("Azure Entra ID token", MAX_METADATA_BYTES)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: NexusWifTokenExchangeFailedException) {
        throw e
    } catch (e: Exception) {
        throw NexusWifTokenExchangeFailedException("nexus: Azure Entra ID token exchange failed", e)
    }

    val parsed = try {
        entraJson.decodeFromString(AzureTokenResponse.serializer(), body)
    } catch (_: Exception) {
        // Omit the parse exception cause so raw response bytes cannot leak.
        throw NexusWifTokenExchangeFailedException("nexus: decoding Azure Entra ID token response failed")
    }
    val token = parsed.accessToken?.trim().orEmpty()
    if (token.isEmpty()) {
        throw NexusWifTokenExchangeFailedException("nexus: Azure Entra ID returned empty access_token")
    }
    return token
}
