package dev.westyx.nexus.openfeature

import dev.openfeature.sdk.ErrorCode
import dev.openfeature.sdk.ImmutableContext
import dev.openfeature.sdk.Reason
import dev.openfeature.sdk.Value
import dev.westyx.nexus.NexusClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SecurityAudit2611OpenFeatureTest {

    private val client: NexusClient = mockk()

    @Test
    fun `same targetingKey with different attributes does not share cached cohort result`() {
        every { client.findFlag("pro-feature") } returns false
        every { client.getAllFlags() } returns mapOf("pro-feature" to false)
        coEvery { client.evaluateAB(any(), "user-1", mapOf("plan" to "free")) } returns mapOf("pro-feature" to false)
        coEvery { client.evaluateAB(any(), "user-1", mapOf("plan" to "pro")) } returns mapOf("pro-feature" to true)

        val provider = NexusProvider(client)
        try {
            val freeRes = provider.getBooleanEvaluation(
                "pro-feature", false, ImmutableContext("user-1", mapOf("plan" to Value("free"))),
            )
            val proRes = provider.getBooleanEvaluation(
                "pro-feature", false, ImmutableContext("user-1", mapOf("plan" to Value("pro"))),
            )
            assertEquals(false, freeRes.value)
            assertEquals(Reason.TARGETING_MATCH.toString(), freeRes.reason)
            assertEquals(true, proRes.value)
            assertEquals(Reason.TARGETING_MATCH.toString(), proRes.reason)

            // Re-evaluating the same (targetingKey, attributes) hits the cache.
            val cachedPro = provider.getBooleanEvaluation(
                "pro-feature", false, ImmutableContext("user-1", mapOf("plan" to Value("pro"))),
            )
            assertEquals(true, cachedPro.value)
            assertEquals(Reason.CACHED.toString(), cachedPro.reason)
            coVerify(exactly = 1) { client.evaluateAB(any(), "user-1", mapOf("plan" to "free")) }
            coVerify(exactly = 1) { client.evaluateAB(any(), "user-1", mapOf("plan" to "pro")) }
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `high-cardinality eviction stays bounded at maxKeys in O(1) per insert`() {
        val memo = TargetingMemo(ttl = 60.seconds, maxKeys = 100, addonSuppression = 5.minutes)
        try {
            repeat(2_000) { i ->
                memo.store("user-$i", mapOf("f" to true))
            }
            assertEquals(100, memo.size())
        } finally {
            memo.close()
        }
    }

    @Test
    fun `holdServiceLocked and holdEnvironment re-warn after window expires`() {
        val now = AtomicLong(1_000L)
        val memo = TargetingMemo(
            ttl = 60.seconds,
            maxKeys = 10,
            addonSuppression = 5.minutes,
            now = { now.get() },
        )
        try {
            assertTrue(memo.holdServiceLocked())
            assertFalse(memo.holdServiceLocked())
            now.addAndGet(5.minutes.inWholeMilliseconds)
            assertTrue(memo.holdServiceLocked(), "must re-warn on new episode after expiry")

            assertTrue(memo.holdEnvironment())
            assertFalse(memo.holdEnvironment())
            now.addAndGet(5.minutes.inWholeMilliseconds)
            assertTrue(memo.holdEnvironment(), "must re-warn on new episode after expiry")
        } finally {
            memo.close()
        }
    }

    @Test
    fun `fetchOnce with empty keys does not clear suppression or cache emptyMap`() = runBlocking {
        val memo = TargetingMemo(ttl = 60.seconds, maxKeys = 10, addonSuppression = 5.minutes)
        try {
            memo.suppressAddon()
            var called = false
            val res = memo.fetchOnce("u1", emptyList(), emptyMap()) { _, _, _ ->
                called = true
                emptyMap()
            }
            assertEquals(emptyMap(), res)
            assertFalse(called)
            assertTrue(memo.addonSuppressed(), "empty keys must not clear addon suppression")
            assertEquals(0, memo.size())
        } finally {
            memo.close()
        }
    }

    @Test
    fun `getBooleanEvaluation propagates JVM Error instead of swallowing it`() {
        every { client.findFlag("f") } returns true
        every { client.getAllFlags() } returns mapOf("f" to true)
        coEvery { client.evaluateAB(any(), any(), any()) } throws AssertionError("fatal jvm error")

        val provider = NexusProvider(client)
        try {
            assertFailsWith<AssertionError> {
                provider.getBooleanEvaluation("f", false, ImmutableContext("u1"))
            }
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `deeply nested JSON returns PARSE_ERROR instead of StackOverflowError`() {
        var nested: kotlinx.serialization.json.JsonElement = JsonPrimitive("leaf")
        repeat(MAX_JSON_DEPTH + 10) {
            nested = JsonObject(mapOf("a" to nested))
        }
        every { client.getJson("deep") } returns nested
        val provider = NexusProvider(client)
        try {
            val res = provider.getObjectEvaluation("deep", Value("fallback"), null)
            assertEquals(ErrorCode.PARSE_ERROR, res.errorCode)
            assertEquals("fallback", res.value.asString())
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `getBooleanEvaluation after shutdown does not hang and falls back to STALE`() {
        every { client.findFlag("f") } returns true
        every { client.getAllFlags() } returns mapOf("f" to true)
        coEvery { client.evaluateAB(any(), any(), any()) } returns mapOf("f" to false)
        val provider = NexusProvider(client)
        provider.shutdown()

        val res = provider.getBooleanEvaluation("f", false, ImmutableContext("u1"))
        assertEquals(true, res.value)
        assertEquals("STALE", res.reason)
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `whole-number decimal beyond 2^53 stays lossless, huge exponent does not OOM, and non-finite double is TYPE_MISMATCH`() {
        every { client.getJson("big-dec") } returns JsonObject(
            mapOf(
                "id" to JsonUnquotedLiteral("9007199254740993.0"),
                "huge" to JsonUnquotedLiteral("1e999999999"),
                "maxExp" to JsonUnquotedLiteral("1E2147483647"),
            )
        )
        every { client.getJson("nan-val") } returns JsonUnquotedLiteral("NaN")
        val provider = NexusProvider(client)
        try {
            val obj = provider.getObjectEvaluation("big-dec", Value(""), null)
            val structure = assertNotNull(obj.value.asStructure())
            assertEquals("9007199254740993", structure.getValue("id").asString())
            assertEquals("1e999999999", structure.getValue("huge").asString())
            assertEquals("1E2147483647", structure.getValue("maxExp").asString())

            val dbl = provider.getDoubleEvaluation("nan-val", 1.5, null)
            assertEquals(ErrorCode.TYPE_MISMATCH, dbl.errorCode)
            assertEquals(1.5, dbl.value)
        } finally {
            provider.shutdown()
        }
    }
}
