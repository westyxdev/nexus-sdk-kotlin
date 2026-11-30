package dev.westyx.nexus

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class SyncResponse(
    @SerialName("synced_at") val syncedAt: String,
    @SerialName("key_type") val keyType: String,
    @SerialName("service_kind") val serviceKind: String? = null,
    val configs: Map<String, ConfigEntry> = emptyMap(),
    val secrets: Map<String, SecretEntry> = emptyMap(),
    val flags: Map<String, FlagEntry> = emptyMap(),
    // Kept as raw JSON: a malformed entry must be skipped, never fail the sync.
    val errors: JsonElement? = null,
) {
    override fun toString(): String =
        "SyncResponse(keyType=$keyType, serviceKind=$serviceKind, " +
            "configs=${configs.size}, secrets=${secrets.size}, flags=${flags.size})"
}

/**
 * One config value.
 *
 * [value] stays a [JsonElement] rather than being narrowed to a Kotlin type at
 * decode time. That is what keeps a large integer exact: a JSON number is held
 * as text until a caller names the type it wants, so `9007199254740993` reaches
 * [NexusClient.getLong] undamaged instead of being rounded on the way in by a
 * `Double`.
 */
@Serializable
internal data class ConfigEntry(
    val value: JsonElement,
    val source: String,
)

@Serializable
internal data class SecretEntry(
    val value: String,
    val version: Int,
    val type: String = "text",
    val source: String,
) {
    override fun toString(): String =
        "SecretEntry(version=$version, type=$type, source=$source, value=***)"
}

@Serializable
internal data class FlagEntry(
    @SerialName("is_active") val isActive: Boolean,
    val source: String,
)

@Serializable
internal data class EvaluateABRequest(
    val keys: List<String>,
    @SerialName("user_id") val userId: String,
    val attributes: Map<String, String> = emptyMap(),
)

@Serializable
internal data class EvaluateABResponse(
    val results: Map<String, Boolean>,
)

@Serializable
internal data class SetSecretRequest(
    val key: String,
    val value: String,
    val type: String,
) {
    override fun toString(): String = "SetSecretRequest(key=$key, type=$type, value=***)"
}

@Serializable
internal data class TokenExchangeResponse(
    @SerialName("session_token") val token: String,
    @SerialName("expires_in") val expiresIn: Int,
    @SerialName("service_kind") val serviceKind: String? = null,
    @SerialName("wif_provider") val wifProvider: String? = null,
) {
    override fun toString(): String =
        "TokenExchangeResponse(expiresIn=$expiresIn, serviceKind=$serviceKind, " +
            "wifProvider=$wifProvider, token=***)"
}

@Serializable
internal data class QuarantineBody(
    val error: String,
    val reason: String,
    @SerialName("expires_at") val expiresAt: String,
)

/**
 * A resource the last sync reported it did not deliver - a secret with no value yet
 * (`secret_not_set`), a config whose `{{secret:KEY}}` reference does not resolve
 * (`config_unresolved_secret`). The resource reads as absent.
 */
public data class SyncError(
    /** The server's reason code. */
    public val code: String,
    /** `secret` or `config`. */
    public val resourceType: String,
    /** The key of the resource left out. */
    public val key: String,
    /** The secret a config referenced, or null. */
    public val secret: String? = null,
    /** A human-readable explanation, possibly empty. */
    public val detail: String = "",
)

private const val MAX_SYNC_ERRORS = 200

/** Only well-formed entries are kept: a malformed `errors` array must never fail a sync. */
internal fun parseSyncErrors(raw: JsonElement?): List<SyncError> {
    val array = raw as? JsonArray ?: return emptyList()
    return array.asSequence()
        .mapNotNull { it as? JsonObject }
        .mapNotNull { item ->
            val code = item.text("code") ?: return@mapNotNull null
            val type = item.text("resource_type") ?: return@mapNotNull null
            val key = item.text("key") ?: return@mapNotNull null
            SyncError(code, type, key, item.text("secret"), item.text("detail").orEmpty())
        }
        .take(MAX_SYNC_ERRORS)
        .toList()
}

private fun JsonObject.text(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
