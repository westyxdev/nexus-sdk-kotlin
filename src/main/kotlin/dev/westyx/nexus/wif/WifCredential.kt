package dev.westyx.nexus.wif

/**
 * The WIF provider vocabulary. [wire] is the exact string the backend
 * understands; the identifier is its mechanical SCREAMING_SNAKE form, so a
 * stack trace maps back to the wire value without a table.
 *
 * [AUTO] is SDK-local: it names a discovery strategy and is never sent.
 */
public enum class WifProvider(public val wire: String) {
    /** The projected Kubernetes service-account token. */
    KUBERNETES("kubernetes"),

    /** The AWS IRSA web-identity token file. */
    AWS("aws"),

    /** A SigV4-signed STS `GetCallerIdentity` request. Never auto-detected. */
    AWS_IAM("aws_iam"),

    /** A GCE instance identity token from the metadata server. */
    GCP("gcp"),

    /** An Azure workload-identity or managed-identity token. */
    AZURE("azure"),

    /** A Nexus session token already issued by `westyx dev setup`. */
    DEVELOPER("developer"),

    /** Probe the environment and pick the first provider that matches. */
    AUTO("auto"),
    ;

    override fun toString(): String = wire

    public companion object {
        private val byWire: Map<String, WifProvider> = entries.associateBy(WifProvider::wire)

        /**
         * Parses a wire string, or returns null when it names no known provider.
         *
         * The nullable return is the point: an unknown value is handled at the
         * caller's boundary rather than becoming an undefined enum inside the SDK.
         */
        public fun fromWire(value: String): WifProvider? = byWire[value]
    }
}

/**
 * Which workload credential the SDK should present.
 *
 * Each case carries exactly the data that case needs, so an option cannot be
 * set where it has no meaning: no audience on [Kubernetes], no AWS region
 * outside [AwsIam], and no way to combine a built-in provider with a [Custom] one.
 */
public sealed interface WifCredential {
    /**
     * The wire provider this credential selects, or null when the payload is
     * entirely caller-supplied ([Custom]). [Auto] reports [WifProvider.AUTO],
     * which is never sent - what it resolves to is discovered at runtime.
     */
    public val provider: WifProvider?

    /** The projected Kubernetes service-account token. */
    public data object Kubernetes : WifCredential {
        override val provider: WifProvider get() = WifProvider.KUBERNETES
    }

    /** The AWS IRSA web-identity token file named by `$AWS_WEB_IDENTITY_TOKEN_FILE`. */
    public data object Aws : WifCredential {
        override val provider: WifProvider get() = WifProvider.AWS
    }

    /**
     * A Nexus session token already issued by `westyx dev setup` and stored on
     * this machine. Discovered ambiently; there is nothing to configure.
     */
    public data object Developer : WifCredential {
        override val provider: WifProvider get() = WifProvider.DEVELOPER
    }

    /** A GCE instance identity token from the metadata server. */
    public data class Gcp(
        public val audience: String = DEFAULT_WIF_AUDIENCE,
    ) : WifCredential {
        override val provider: WifProvider get() = WifProvider.GCP
    }

    /**
     * A SigV4-signed STS `GetCallerIdentity` request, for AWS compute with IAM
     * credentials but no OIDC token. Requires the AWS SDK for Java v2 on the
     * classpath. Never auto-detected.
     *
     * [region] pins the STS endpoint (`sts.<region>.amazonaws.com`); null
     * resolves it from the standard AWS configuration chain.
     */
    public data class AwsIam(
        public val region: String? = null,
    ) : WifCredential {
        override val provider: WifProvider get() = WifProvider.AWS_IAM
    }

    /**
     * The AKS Workload Identity projected token file when
     * `$AZURE_FEDERATED_TOKEN_FILE` is set, otherwise an IMDS managed-identity
     * token for [audience].
     *
     * [audience] is your app registration's Application ID URI
     * (`api://<client-id>`). On AKS Workload Identity, setting [audience]
     * exchanges the projected federated JWT at Entra ID's v2.0 token endpoint
     * (`$AZURE_AUTHORITY_HOST`, `$AZURE_TENANT_ID`, `$AZURE_CLIENT_ID`) for an
     * Entra ID access token scoped to `<audience>/.default`; leaving it null
     * sends the projected file directly. IMDS has no valid default, so
     * [audience] is required there.
     */
    public data class Azure(
        public val audience: String? = null,
    ) : WifCredential {
        init {
            audience?.let {
                require(isValidAzureApiAudience(it)) {
                    "WifCredential.Azure audience must be your app registration's Application ID " +
                        "URI (api://<client-id>) with no whitespace, query string, or fragment"
                }
            }
        }

        override val provider: WifProvider get() = WifProvider.AZURE
    }

    /**
     * Probe the environment and use the first credential that is actually
     * present. [audience] is used by the two probed paths that request one: GCP,
     * and Azure IMDS - which needs an `api://<client-id>` value and refuses the
     * generic default, so reaching it through [Auto] means setting one here.
     */
    public data class Auto(
        public val audience: String = DEFAULT_WIF_AUDIENCE,
    ) : WifCredential {
        override val provider: WifProvider get() = WifProvider.AUTO
    }

    /**
     * A credential the SDK does not implement: [source] produces the whole
     * exchange payload, so a non-OIDC credential can be expressed.
     *
     * Not a data class: a generated `toString()` would splice a caller-supplied
     * provider's own into `NexusConfig.toString()`, which is redacted by design.
     */
    public class Custom(
        public val source: ExchangePayloadProvider,
        public val audience: String? = null,
    ) : WifCredential {
        override val provider: WifProvider? get() = null

        override fun toString(): String = "WifCredential.Custom"
    }
}
