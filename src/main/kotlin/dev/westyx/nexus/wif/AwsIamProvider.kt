// Aws4Signer is marked @Deprecated in AWS SDK for Java v2, but it is the ONLY
// public signer that lets us pin the signed header set AND the clock, which is
// what reproduces the deterministic SigV4 known-answer vectors exactly (the
// modern AwsV4HttpSigner injects an extra x-amz-content-sha256 signed header and
// so cannot match the Go reference vectors). It remains fully supported.
@file:Suppress("DEPRECATION")

package dev.westyx.nexus.wif

import dev.westyx.nexus.NexusWifNotConfiguredException
import dev.westyx.nexus.NexusWifTokenExchangeFailedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import software.amazon.awssdk.auth.credentials.AwsCredentials
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.signer.Aws4Signer
import software.amazon.awssdk.auth.signer.params.Aws4SignerParams
import software.amazon.awssdk.http.ContentStreamProvider
import software.amazon.awssdk.http.SdkHttpFullRequest
import software.amazon.awssdk.http.SdkHttpMethod
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain
import java.time.Clock

// The signed-request pattern: the SDK SigV4-signs a GetCallerIdentity request
// with the workload's IAM credentials and never sends it to AWS. Nexus replays
// the signed headers against a pinned STS endpoint, and a valid signature proves
// the caller's IAM role. This is the WIF path for AWS compute with IAM
// credentials but no OIDC token.
//
// The AWS SDK for Java v2 is compileOnly; [requireAwsSdk] reports its absence.

internal const val AWS_IAM_SERVER_ID_HEADER = "X-Nexus-Server-ID"
internal const val AWS_STS_BODY = "Action=GetCallerIdentity&Version=2011-06-15"
internal const val AWS_STS_SERVICE = "sts"

private const val AWS_SDK_COORDINATES =
    "software.amazon.awssdk:auth and software.amazon.awssdk:regions"

private val AWS_REGION_REGEX = Regex("^[a-z]{2}(-[a-z]+)+-\\d+$")

@Serializable
internal data class AwsStsRequest(
    val headers: Map<String, String>,
    val body: String,
) {
    override fun toString(): String = "AwsStsRequest(headers=${headers.keys}, body=***)"
}

@Serializable
internal data class AwsIamExchangeRequest(
    val provider: String,
    @SerialName("aws_sts_request") val awsStsRequest: AwsStsRequest,
) {
    override fun toString(): String = "AwsIamExchangeRequest(provider=$provider, awsStsRequest=$awsStsRequest)"
}

/**
 * The signed X-Nexus-Server-ID is [baseHost], the same Host the exchange is
 * addressed to, so a captured signed request is valid for this ONE service.
 *
 * Credentials resolve once (the provider caches and refreshes rotating ones);
 * each refresh signs a FRESH request so the SigV4 timestamp stays in STS's window.
 */
internal suspend fun awsIamPayloadProvider(configRegion: String?, baseHost: String): ExchangePayloadProvider {
    requireAwsSdk()

    val serverId = baseHost.trim()
    if (serverId.isEmpty()) {
        throw NexusWifNotConfiguredException(
            "nexus: the aws_iam provider could not derive the server-id from the BaseURL host"
        )
    }

    val region = resolveRegion(configRegion)

    // Owns an IMDS client and a refresh thread, so it is closed with the client.
    val credentialsProvider = DefaultCredentialsProvider.create()

    return object : ExchangePayloadProvider {
        override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential = withContext(Dispatchers.IO) {
            signAwsIamPayload(credentialsProvider.resolveCredentials(), region, serverId)
        }

        override fun close() {
            runCatching { credentialsProvider.close() }
        }
    }
}

/**
 * SigV4-signs a GetCallerIdentity request bound to the Nexus server-id and
 * returns it as the exchange credential. [clock] is injectable so tests can pin
 * the timestamp for known-answer verification.
 */
internal fun signAwsIamPayload(
    credentials: AwsCredentials,
    region: String,
    serverId: String,
    clock: Clock = Clock.systemUTC(),
): ExchangeCredential.AwsIam {
    val host = "$AWS_STS_SERVICE.$region.amazonaws.com"
    val bodyBytes = AWS_STS_BODY.toByteArray(Charsets.UTF_8)

    // Set BEFORE signing, so the server-id is inside the signature and a captured
    // request cannot be replayed against a different Nexus deployment.
    val request = SdkHttpFullRequest.builder()
        .method(SdkHttpMethod.POST)
        .protocol("https")
        .host(host)
        .encodedPath("/")
        .putHeader("Host", host)
        .putHeader("Content-Type", "application/x-www-form-urlencoded")
        .putHeader("Content-Length", bodyBytes.size.toString())
        .putHeader(AWS_IAM_SERVER_ID_HEADER, serverId)
        .contentStreamProvider(ContentStreamProvider.fromByteArray(bodyBytes))
        .build()

    val params = Aws4SignerParams.builder()
        .awsCredentials(credentials)
        .signingName(AWS_STS_SERVICE)
        .signingRegion(Region.of(region))
        .signingClockOverride(clock)
        .build()

    val signed = try {
        Aws4Signer.create().sign(request, params)
    } catch (e: Exception) {
        throw NexusWifTokenExchangeFailedException("nexus: signing STS GetCallerIdentity request failed", e)
    }

    // Host must be in the replayed header map explicitly; the backend requires it.
    val headers = LinkedHashMap<String, String>(signed.headers().size + 1)
    signed.headers().forEach { (name, values) ->
        values.firstOrNull()?.let { headers[name] = it }
    }
    headers["Host"] = host

    return ExchangeCredential.AwsIam(headers, AWS_STS_BODY)
}

/**
 * Resolves and validates the AWS region: the explicit credential field wins, then the standard
 * AWS region provider chain (env, shared config, EC2 IMDS) on [Dispatchers.IO].
 */
internal suspend fun resolveRegion(configRegion: String?): String {
    val raw = configRegion?.trim()?.takeIf { it.isNotEmpty() }
        ?: withContext(Dispatchers.IO) {
            runCatching { DefaultAwsRegionProviderChain.builder().build().region?.id() }.getOrNull()
        }
        ?: throw NexusWifNotConfiguredException(
            "nexus: no AWS region configured for the aws_iam provider - set " +
                "WifCredential.AwsIam(region = ...) or the standard AWS region configuration " +
                "(AWS_REGION, shared config, or EC2 IMDS)"
        )
    if (!AWS_REGION_REGEX.matches(raw)) {
        throw NexusWifNotConfiguredException(
            "nexus: invalid AWS region for the aws_iam provider - must match ^[a-z]{2}(-[a-z]+)+-\\d+$ (e.g. eu-central-1)"
        )
    }
    return raw
}

/** Names the Maven coordinates when the optional AWS SDK is absent at runtime. */
internal fun requireAwsSdk() {
    try {
        Class.forName("software.amazon.awssdk.auth.signer.Aws4Signer")
    } catch (_: ClassNotFoundException) {
        throw NexusWifNotConfiguredException(
            "nexus: the aws_iam WIF provider requires the AWS SDK for Java v2 on the classpath. " +
                "Add the optional dependencies $AWS_SDK_COORDINATES to use provider=\"aws_iam\"."
        )
    }
}
