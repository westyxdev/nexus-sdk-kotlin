package dev.westyx.nexus.wif

/**
 * What the SDK knows about the exchange it is about to perform.
 *
 * Not a data class, so a field can be added without breaking `copy$default` or
 * `componentN` for consumers that already implement [ExchangePayloadProvider].
 */
public class ExchangeContext(
    /**
     * The base URL's host. A credential bound to one deployment - the
     * SigV4-signed STS request is - signs this so a captured request is valid
     * for this single service.
     */
    public val serverId: String,
    /** The audience the credential should be issued for, when one applies. */
    public val audience: String? = null,
)

/**
 * The credential an [ExchangePayloadProvider] hands the SDK; the SDK writes the token-exchange body.
 *
 * Sealed: the server accepts exactly these shapes. `toString` renders neither a token nor a signature.
 */
public sealed interface ExchangeCredential {
    /** A workload OIDC token (Kubernetes, GitHub Actions, GitLab CI, Azure, GCP). A blank one is a missing credential. */
    public class Oidc(token: String) : ExchangeCredential {
        public val token: String = token.trim().also {
            if (it.isEmpty()) throw dev.westyx.nexus.NexusWifNotConfiguredException()
        }

        override fun toString(): String = "Oidc(token=***)"
    }

    /** A SigV4-signed STS `GetCallerIdentity` request - its headers (`Host` included) and body - which Nexus replays. */
    public class AwsIam(headers: Map<String, String>, public val body: String) : ExchangeCredential {
        public val headers: Map<String, String> = LinkedHashMap(headers)

        override fun toString(): String = "AwsIam(headers=${headers.keys})"
    }
}

/**
 * Produces the credential for `POST /v1/auth/token-exchange`.
 *
 * The SDK's extension point for a credential it does not implement. It returns an
 * [ExchangeCredential] - an OIDC token or a signed `aws_iam` request - and the SDK writes
 * the body; the built-in `aws_iam` provider is implemented against this same interface.
 *
 * Invoked once per session refresh, so a time-bounded credential is rebuilt
 * rather than cached past its validity window. Cancellation stays in the
 * caller's scope - no coroutine scope is created here.
 *
 * Override [close] when the provider owns something; `aws_iam` owns an AWS
 * credentials provider with its own IMDS client and refresh thread.
 */
public interface ExchangePayloadProvider : AutoCloseable {
    public suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential

    override fun close() { /* no-op default; override when the provider owns a resource */ }
}

/**
 * Adapts a plain OIDC-token supplier. Returning null or blank raises
 * [dev.westyx.nexus.NexusWifNotConfiguredException] - the SDK never falls
 * through to an unauthenticated request.
 */
public fun oidcTokenProvider(token: suspend () -> String?): ExchangePayloadProvider =
    object : ExchangePayloadProvider {
        override suspend fun resolveCredential(context: ExchangeContext): ExchangeCredential = oidcPayload(token())
    }
