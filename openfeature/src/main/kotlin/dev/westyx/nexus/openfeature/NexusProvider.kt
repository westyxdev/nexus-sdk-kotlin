package dev.westyx.nexus.openfeature

import dev.openfeature.sdk.ErrorCode
import dev.openfeature.sdk.EvaluationContext
import dev.openfeature.sdk.FeatureProvider
import dev.openfeature.sdk.Hook
import dev.openfeature.sdk.Metadata
import dev.openfeature.sdk.MutableStructure
import dev.openfeature.sdk.ProviderEvaluation
import dev.openfeature.sdk.Reason
import dev.openfeature.sdk.Value
import dev.westyx.nexus.NexusAbAddonNotAvailableException
import dev.westyx.nexus.NexusClient
import dev.westyx.nexus.NexusEnvironmentDisabledException
import dev.westyx.nexus.NexusServiceLockedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * OpenFeature [FeatureProvider] backed by a Westyx Nexus [NexusClient].
 *
 * The provider wraps an already-initialized client. The client must have completed its
 * initial sync before being passed here; the provider opens no connection of its own.
 *
 * Flags (boolean) are resolved via [NexusClient.findFlag], so a flag that does not exist
 * is reported as [ErrorCode.FLAG_NOT_FOUND] rather than being reported as "off".
 * Configs (string / numeric / object) are resolved from [NexusClient.getJson], which
 * hands over the JSON value unchanged - the provider does the typing itself, so no
 * conversion happens twice and none of them rounds.
 *
 * **A boolean evaluation may perform one network call.** When the [EvaluationContext]
 * carries a targeting key, the provider asks the backend how the flag resolves for that
 * user, so AB tests, cohort rules and percentage rollouts apply - which is the whole point
 * of passing a targeting key. Results are memoised per targeting key, one round trip covers
 * every flag in the snapshot, and concurrent evaluations for one user coalesce, so a request
 * reading several flags still costs at most one call. An evaluation with no targeting key is
 * a pure cache read, as is every config resolution: a config has no per-user dimension in
 * Nexus, so there is no such thing as a targeted config value.
 *
 * **The targeted path blocks the calling thread.** [getBooleanEvaluation] is synchronous in
 * the OpenFeature API while [NexusClient.evaluateAB] is a `suspend` function, so the bridge
 * runs it in [runBlocking] on [Dispatchers.IO]. The IO dispatcher is deliberate: the call
 * must not occupy a thread from the caller's own dispatcher, which on a saturated
 * [Dispatchers.Default] could otherwise deadlock. Calling this from inside a coroutine still
 * blocks that coroutine's thread - the OpenFeature Java API offers no suspending entry
 * point - so use [NexusClient.evaluateAB] directly if you need a non-blocking targeted
 * evaluation.
 *
 * Only string context attributes are sent. The backend's cohort matcher compares string
 * values with `eq` / `neq` / `in`, so a non-string attribute cannot participate in a rule;
 * one is dropped and logged at debug level rather than stringified, because a coerced value
 * that matches nothing is harder to diagnose than an absent one.
 */
public class NexusProvider(
    private val client: NexusClient,
    options: NexusProviderOptions = NexusProviderOptions(),
) : FeatureProvider {

    private val log = options.logger

    private val memo = TargetingMemo(
        ttl = options.targetingTtl,
        maxKeys = options.maxTargetingKeys,
        addonSuppression = options.addonSuppression,
    )

    override fun getMetadata(): Metadata = Metadata { "Nexus" }

    override fun getProviderHooks(): List<Hook<*>> = emptyList()

    override fun shutdown() {
        memo.close()
    }

    // -------------------------------------------------------------------------
    // Boolean
    // -------------------------------------------------------------------------

    /**
     * Resolves a boolean flag, per user when the evaluation context carries a targeting key.
     *
     * The order is deliberate and each step exists for a reason:
     *
     * 1. A flag absent from the snapshot is [ErrorCode.FLAG_NOT_FOUND], decided locally.
     *    That also keeps an unknown key away from the AB endpoint, which answers `false` for
     *    a flag the project does not have - indistinguishable from "exists and off", and it
     *    would override the caller's default while claiming a successful targeted evaluation.
     * 2. No targeting key means nothing to target on: the snapshot value, [Reason.STATIC].
     * 3. A live memo entry is [Reason.CACHED], which is what that reason exists for.
     * 4. Otherwise one request evaluates every known flag for this user, and the answer is
     *    [Reason.TARGETING_MATCH].
     *
     * `SPLIT` is never reported: the endpoint returns booleans only, so a rollout bucket and
     * a cohort match are indistinguishable here, and [Reason.TARGETING_MATCH] - "the result
     * of a dynamic evaluation, such as a rule or specific user-targeting" - covers both.
     */
    override fun getBooleanEvaluation(
        key: String, defaultValue: Boolean, ctx: EvaluationContext?,
    ): ProviderEvaluation<Boolean> {
        val snapshotValue = client.findFlag(key) ?: return flagNotFound(defaultValue, key)

        val targetingKey = ctx?.targetingKey
        if (targetingKey.isNullOrEmpty()) return boolean(snapshotValue, Reason.STATIC.toString())

        // For a project without the AB Testing add-on the snapshot *is* authoritative, so
        // this is STATIC rather than STALE - there is nothing stale about it.
        if (memo.addonSuppressed()) return boolean(snapshotValue, Reason.STATIC.toString())
        // Retrying cannot succeed until the environment is switched back on or unlocked.
        if (memo.environmentHeld() || memo.serviceLockedHeld()) return boolean(snapshotValue, STALE_REASON)

        val attributes = attributesFrom(ctx)
        memo.lookup(targetingKey, key, attributes)?.let { return boolean(it, Reason.CACHED.toString()) }

        // Every known flag is evaluated in one request rather than only the one being asked
        // for: an application typically reads several flags while handling a request, and one
        // round trip for all of them is the difference between this being affordable and not.
        val keys = client.getAllFlags().keys.toList()

        return try {
            val results = runBlocking(Dispatchers.IO) {
                memo.fetchOnce(targetingKey, keys, attributes) { chunk, user, attrs ->
                    client.evaluateAB(chunk, user, attrs)
                }
            }
            val targeted = results[key]
            if (targeted == null) {
                // The flag was in the snapshot a moment ago and is not in the response. The
                // snapshot value is the honest answer and it is not authoritative for this
                // user, which is exactly what STALE means.
                boolean(snapshotValue, STALE_REASON)
            } else {
                boolean(targeted, Reason.TARGETING_MATCH.toString())
            }
        } catch (e: NexusAbAddonNotAvailableException) {
            memo.suppressAddon()
            log.debug("AB Testing add-on is not active; serving the synced snapshot for {}", key, e)
            boolean(snapshotValue, Reason.STATIC.toString())
        } catch (_: NexusEnvironmentDisabledException) {
            if (memo.holdEnvironment()) {
                log.warn("The environment is switched off; targeted evaluations serve the synced snapshot (first seen for {})", key)
            }
            boolean(snapshotValue, STALE_REASON)
        } catch (_: NexusServiceLockedException) {
            if (memo.holdServiceLocked()) {
                log.warn("The service is locked (423); targeted evaluations serve the synced snapshot (first seen for {})", key)
            }
            boolean(snapshotValue, STALE_REASON)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            log.debug("Targeted evaluation interrupted; serving the synced snapshot for {}", key, e)
            boolean(snapshotValue, STALE_REASON)
        } catch (e: Exception) {
            // Deliberately not an error resolution. The specification requires that
            // evaluation not throw and that an abnormal execution returns the *default*
            // value - so reporting an error here would hand back the caller's default for a
            // flag that is genuinely on, because of one failed request. The snapshot value
            // with STALE is honest and strictly better. JVM Errors propagate untouched.
            log.debug("Targeted evaluation failed; serving the synced snapshot for {}", key, e)
            boolean(snapshotValue, STALE_REASON)
        }
    }

    /**
     * Extracts the attribute map the backend can actually match on.
     *
     * The targeting key is a distinguished field carried separately as the user id, so
     * forwarding it as an attribute too would let a cohort rule be written against an
     * attribute the SDK only sends by accident.
     */
    private fun attributesFrom(ctx: EvaluationContext): Map<String, String> {
        val attributes = LinkedHashMap<String, String>()
        ctx.asMap().forEach { (name, value) ->
            when {
                name == null || value == null -> Unit
                name == EvaluationContext.TARGETING_KEY -> Unit
                value.isString -> value.asString()?.let { attributes[name] = it }
                else -> log.debug(
                    "Dropping non-string evaluation-context attribute '{}'; the backend matches " +
                        "cohort rules on string values only",
                    name,
                )
            }
        }
        return attributes
    }

    /**
     * Builds a successful boolean resolution.
     *
     * Per the specification the error-message field must not be populated in normal
     * execution, so nothing here sets one - including the STALE path, which is a success.
     * The variant is the value's string form, which is what every SDK in the suite reports.
     */
    private fun boolean(value: Boolean, reason: String): ProviderEvaluation<Boolean> =
        ProviderEvaluation.builder<Boolean>()
            .value(value)
            .reason(reason)
            .variant(value.toString())
            .build()

    // -------------------------------------------------------------------------
    // String
    // -------------------------------------------------------------------------

    override fun getStringEvaluation(
        key: String, defaultValue: String, ctx: EvaluationContext?,
    ): ProviderEvaluation<String> {
        val json = client.getJson(key) ?: return flagNotFound(defaultValue, key)
        val primitive = json as? JsonPrimitive ?: return typeMismatch(defaultValue, key)
        if (!primitive.isString) return typeMismatch(defaultValue, key)
        return success(primitive.content, primitive.content)
    }

    // -------------------------------------------------------------------------
    // Double
    // -------------------------------------------------------------------------

    override fun getDoubleEvaluation(
        key: String, defaultValue: Double, ctx: EvaluationContext?,
    ): ProviderEvaluation<Double> {
        val json = client.getJson(key) ?: return flagNotFound(defaultValue, key)
        val number = unquotedNumber(json) ?: return typeMismatch(defaultValue, key)
        val value = number.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return typeMismatch(defaultValue, key)
        return success(value, value.toString())
    }

    // -------------------------------------------------------------------------
    // Integer
    // -------------------------------------------------------------------------

    /**
     * Resolves an integer config.
     *
     * The value must be an exact `Int`. A **fractional** value and one **outside
     * `Int` range** are both reported as [ErrorCode.TYPE_MISMATCH] rather than
     * narrowed: `3.14` is not `3`, and `Int.MAX_VALUE` for `9007199254740993` is
     * a wrong answer presented as a successful evaluation, with no way for the
     * caller to tell. A whole-numbered value such as `5.0` **is** an integer,
     * because JSON has a single number type. Read a config too large for an `Int`
     * through [NexusClient.getLong], which carries it exactly.
     */
    override fun getIntegerEvaluation(
        key: String, defaultValue: Int, ctx: EvaluationContext?,
    ): ProviderEvaluation<Int> {
        val json = client.getJson(key) ?: return flagNotFound(defaultValue, key)
        val number = unquotedNumber(json) ?: return typeMismatch(defaultValue, key)
        number.toIntOrNull()?.let { return success(it, it.toString()) }
        // A BigDecimal holds the value exactly, so "is this an integer?" and
        // "does it fit?" are one question - and asking it without going through a
        // Double avoids both the precision loss and the silent truncation that
        // Double.toInt() performs.
        val exact = number.toBigDecimalOrNull() ?: return typeMismatch(defaultValue, key)
        val value = try {
            exact.intValueExact()
        } catch (_: ArithmeticException) {
            return typeMismatch(defaultValue, key)
        }
        return success(value, value.toString())
    }

    // -------------------------------------------------------------------------
    // Object
    // -------------------------------------------------------------------------

    /**
     * Resolves an object config into a structured OpenFeature [Value].
     *
     * A JSON object becomes a [MutableStructure] and a JSON array a list of
     * [Value], recursively. Returning the serialized JSON text instead - as this
     * provider used to - technically type-checked, but it pushed the parsing back
     * onto the application and made `value.asStructure()` return null for every
     * composite config, which is the one thing an object evaluation is for.
     */
    override fun getObjectEvaluation(
        key: String, defaultValue: Value, ctx: EvaluationContext?,
    ): ProviderEvaluation<Value> {
        val json = client.getJson(key) ?: return flagNotFound(defaultValue, key)
        val converted = try {
            toValue(json, depth = 0)
        } catch (_: JsonDepthExceededException) {
            return ProviderEvaluation.builder<Value>()
                .value(defaultValue)
                .reason(Reason.ERROR.toString())
                .errorCode(ErrorCode.PARSE_ERROR)
                .errorMessage("Config '$key' exceeds maximum nesting depth ($MAX_JSON_DEPTH)")
                .build()
        }
        return ProviderEvaluation.builder<Value>()
            .value(converted)
            .reason(Reason.STATIC.toString())
            .build()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Returns the textual form of an unquoted JSON primitive, or null when the
     * value is a quoted string or a composite type.
     *
     * Keeping the number as text is deliberate: it is the caller's requested type
     * that decides how it is parsed, so no value is narrowed on the way through.
     */
    private fun unquotedNumber(json: JsonElement): String? {
        val primitive = json as? JsonPrimitive ?: return null
        return if (primitive.isString) null else primitive.content
    }

    private fun <T> success(value: T, variant: String): ProviderEvaluation<T> =
        ProviderEvaluation.builder<T>()
            .value(value)
            .reason(Reason.STATIC.toString())
            .variant(variant)
            .build()

    private fun <T> flagNotFound(default: T, key: String): ProviderEvaluation<T> =
        ProviderEvaluation.builder<T>()
            .value(default)
            .reason(Reason.DEFAULT.toString())
            .errorCode(ErrorCode.FLAG_NOT_FOUND)
            .errorMessage("Flag '$key' not found")
            .build()

    private fun <T> typeMismatch(default: T, key: String): ProviderEvaluation<T> =
        ProviderEvaluation.builder<T>()
            .value(default)
            .reason(Reason.ERROR.toString())
            .errorCode(ErrorCode.TYPE_MISMATCH)
            .errorMessage("Config '$key' type mismatch")
            .build()

    private class JsonDepthExceededException : RuntimeException()

    private companion object {
        /**
         * The OpenFeature STALE reason: the value is real but not authoritative here.
         *
         * A literal because [Reason] in the Java SDK does not define it. The specification
         * permits a reason outside its enumerated set.
         */
        private const val STALE_REASON = "STALE"

        /** Cap on integer digits before calling BigDecimal.toBigIntegerExact() to prevent OOM on 1e999999999. */
        private const val MAX_EXACT_INT_DIGITS = 400

        /** Recursively converts a JSON value into an OpenFeature [Value] with a hard depth cap. */
        fun toValue(json: JsonElement, depth: Int): Value {
            if (depth > MAX_JSON_DEPTH) throw JsonDepthExceededException()
            return when (json) {
                is JsonObject -> Value(
                    MutableStructure().apply {
                        json.forEach { (name, child) -> add(name, toValue(child, depth + 1)) }
                    }
                )
                is JsonArray -> Value(json.map { toValue(it, depth + 1) })
                JsonNull -> Value()
                is JsonPrimitive -> primitiveToValue(json)
            }
        }

        fun primitiveToValue(primitive: JsonPrimitive): Value = when {
            primitive.isString -> Value(primitive.content)
            primitive.content == "true" -> Value(true)
            primitive.content == "false" -> Value(false)
            else -> numericPrimitiveToValue(primitive.content)
        }

        private fun numericPrimitiveToValue(raw: String): Value {
            raw.toIntOrNull()?.let { return Value(it) }
            val bd = raw.toBigDecimalOrNull()
            if (bd != null) {
                val stripped = bd.stripTrailingZeros()
                val integerDigits = stripped.precision().toLong() - stripped.scale().toLong()
                if (stripped.scale() <= 0 && integerDigits <= MAX_EXACT_INT_DIGITS.toLong()) {
                    val exactInt = runCatching { stripped.intValueExact() }.getOrNull()
                    if (exactInt != null) return Value(exactInt)
                    return Value(stripped.toBigIntegerExact().toString())
                }
                val d = raw.toDoubleOrNull()
                if (d != null && d.isFinite()) return Value(d)
            }
            return Value(raw)
        }
    }
}

/** Maximum nesting depth allowed when converting JSON structures to OpenFeature [Value]. */
internal const val MAX_JSON_DEPTH: Int = 64
