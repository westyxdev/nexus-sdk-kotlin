package dev.westyx.nexus.openfeature

import dev.openfeature.sdk.ErrorCode
import dev.openfeature.sdk.ImmutableContext
import dev.openfeature.sdk.Reason
import dev.openfeature.sdk.Value
import dev.westyx.nexus.NexusAbAddonNotAvailableException
import dev.westyx.nexus.NexusClient
import dev.westyx.nexus.NexusEnvironmentDisabledException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Tests for the per-user targeted boolean evaluation (roadmap E8).
 *
 * MockK controls the [NexusClient] so no HTTP server is needed; `coEvery` stands in for the
 * `suspend` [NexusClient.evaluateAB].
 */
class NexusProviderTargetingTest {

    private val client: NexusClient = mockk()

    private fun targeted(user: String = "user-1", vararg attributes: Pair<String, Value>) =
        ImmutableContext(user, attributes.toMap())

    // -------------------------------------------------------------------------
    // The targeted path
    // -------------------------------------------------------------------------

    @Test
    fun `a targeting key selects a per-user evaluation and reports TARGETING_MATCH`() {
        every { client.findFlag("dark-mode") } returns false
        every { client.getAllFlags() } returns mapOf("dark-mode" to false)
        coEvery { client.evaluateAB(any(), any(), any()) } returns mapOf("dark-mode" to true)

        val result = NexusProvider(client).getBooleanEvaluation("dark-mode", false, targeted())

        // The snapshot says false; this user is in the cohort, so the answer is true.
        assertEquals(true, result.value)
        assertEquals(Reason.TARGETING_MATCH.toString(), result.reason)
        assertEquals("true", result.variant)
        assertNull(result.errorCode)
        coVerify(exactly = 1) { client.evaluateAB(listOf("dark-mode"), "user-1", emptyMap()) }
    }

    @Test
    fun `no targeting key never reaches the backend`() {
        every { client.findFlag("dark-mode") } returns true

        val result = NexusProvider(client).getBooleanEvaluation("dark-mode", false, null)

        assertEquals(Reason.STATIC.toString(), result.reason)
        coVerify(exactly = 0) { client.evaluateAB(any(), any(), any()) }
    }

    @Test
    fun `an empty targeting key is treated as no targeting key`() {
        every { client.findFlag("dark-mode") } returns true

        val result = NexusProvider(client)
            .getBooleanEvaluation("dark-mode", false, ImmutableContext(""))

        assertEquals(Reason.STATIC.toString(), result.reason)
        coVerify(exactly = 0) { client.evaluateAB(any(), any(), any()) }
    }

    /**
     * The backend answers `false` for a key it does not know, which is indistinguishable from
     * "exists and off". Sending an unknown key would therefore override the caller's `true`
     * default while reporting a successful targeted evaluation, so the existence check has to
     * come first, before any request.
     */
    @Test
    fun `a flag absent from the snapshot is FLAG_NOT_FOUND and sends nothing`() {
        every { client.findFlag("missing") } returns null

        val result = NexusProvider(client).getBooleanEvaluation("missing", true, targeted())

        assertEquals(true, result.value)
        assertEquals(Reason.DEFAULT.toString(), result.reason)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, result.errorCode)
        coVerify(exactly = 0) { client.evaluateAB(any(), any(), any()) }
    }

    @Test
    fun `one request evaluates every known flag, and the second read is CACHED`() {
        every { client.findFlag(any()) } returns false
        every { client.getAllFlags() } returns mapOf("a" to false, "b" to false, "c" to false)
        coEvery { client.evaluateAB(any(), any(), any()) } returns
            mapOf("a" to true, "b" to true, "c" to false)
        val provider = NexusProvider(client)

        val first = provider.getBooleanEvaluation("a", false, targeted())
        val second = provider.getBooleanEvaluation("b", false, targeted())

        assertEquals(true, first.value)
        assertEquals(Reason.TARGETING_MATCH.toString(), first.reason)
        assertEquals(true, second.value)
        assertEquals(Reason.CACHED.toString(), second.reason)
        coVerify(exactly = 1) { client.evaluateAB(listOf("a", "b", "c"), "user-1", emptyMap()) }
    }

    @Test
    fun `a snapshot larger than the 200-key cap is split into successive calls`() {
        val flags = (0 until 250).associate { "flag-$it" to false }
        every { client.findFlag(any()) } returns false
        every { client.getAllFlags() } returns flags
        val sent = mutableListOf<List<String>>()
        coEvery { client.evaluateAB(capture(sent), any(), any()) } answers
            { sent.last().associateWith { true } }

        val result = NexusProvider(client).getBooleanEvaluation("flag-249", false, targeted())

        assertEquals(true, result.value)
        assertEquals(Reason.TARGETING_MATCH.toString(), result.reason)
        assertEquals(listOf(200, 50), sent.map { it.size })
    }

    // -------------------------------------------------------------------------
    // Attributes
    // -------------------------------------------------------------------------

    @Test
    fun `string attributes are sent and the targeting key is not sent as one`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        val attributes = slot<Map<String, String>>()
        coEvery { client.evaluateAB(any(), any(), capture(attributes)) } returns mapOf("a" to true)

        NexusProvider(client).getBooleanEvaluation(
            "a", false,
            targeted("user-1", "plan" to Value("pro"), "region" to Value("eu")),
        )

        assertEquals(mapOf("plan" to "pro", "region" to "eu"), attributes.captured)
    }

    /**
     * The backend's cohort matcher compares string values with eq / neq / in, so a non-string
     * attribute cannot participate in a rule. Stringifying it here would send something that
     * matches nothing while looking like it should - harder to diagnose than an absent
     * attribute.
     */
    @Test
    fun `non-string attributes are dropped rather than coerced`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        val attributes = slot<Map<String, String>>()
        coEvery { client.evaluateAB(any(), any(), capture(attributes)) } returns mapOf("a" to true)

        NexusProvider(client).getBooleanEvaluation(
            "a", false,
            targeted(
                "user-1",
                "plan" to Value("pro"),
                "age" to Value(30),
                "beta" to Value(true),
                "score" to Value(1.5),
                "tags" to Value(listOf(Value("x"))),
            ),
        )

        assertEquals(mapOf("plan" to "pro"), attributes.captured)
    }

    // -------------------------------------------------------------------------
    // Failure handling
    // -------------------------------------------------------------------------

    /**
     * The specification requires that evaluation not throw and that an abnormal execution
     * return the *default*. Reporting an error here would hand back the caller's default for a
     * flag that is genuinely on, because of one failed request. The snapshot value with STALE
     * is honest: real, but not freshly targeted.
     */
    @Test
    fun `a failed request serves the snapshot as STALE with no error`() {
        every { client.findFlag("a") } returns true
        every { client.getAllFlags() } returns mapOf("a" to true)
        coEvery { client.evaluateAB(any(), any(), any()) } throws IOException("connection reset")

        val result = NexusProvider(client).getBooleanEvaluation("a", false, targeted())

        assertEquals(true, result.value)
        assertEquals("STALE", result.reason)
        assertNull(result.errorCode)
        // A normal-execution resolution must not populate the error-message field, and a STALE
        // fallback is a normal execution.
        assertNull(result.errorMessage)
    }

    @Test
    fun `a failure is not memoised, so the next evaluation retries`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        var attempt = 0
        coEvery { client.evaluateAB(any(), any(), any()) } answers {
            attempt++
            if (attempt == 1) throw IOException("boom") else mapOf("a" to true)
        }
        val provider = NexusProvider(client)

        val first = provider.getBooleanEvaluation("a", false, targeted())
        val second = provider.getBooleanEvaluation("a", false, targeted())

        assertEquals("STALE", first.reason)
        assertEquals(Reason.TARGETING_MATCH.toString(), second.reason)
        assertEquals(true, second.value)
    }

    /**
     * The flag was in the snapshot a moment ago and is missing from the response, so the
     * snapshot value is the honest answer while not being authoritative for this user - which
     * is what STALE means. Reading the absence as a targeted `false` would invent a result the
     * backend never gave.
     */
    @Test
    fun `a key missing from the response is not read as a targeted false`() {
        every { client.findFlag("a") } returns true
        every { client.getAllFlags() } returns mapOf("a" to true)
        coEvery { client.evaluateAB(any(), any(), any()) } returns emptyMap()

        val result = NexusProvider(client).getBooleanEvaluation("a", false, targeted())

        assertEquals(true, result.value)
        assertEquals("STALE", result.reason)
    }

    // -------------------------------------------------------------------------
    // The AB add-on gate
    // -------------------------------------------------------------------------

    /**
     * For a project without the add-on the snapshot *is* authoritative, so this is STATIC
     * rather than STALE, and the consumer sees no error for a feature they have deliberately
     * not bought.
     */
    @Test
    fun `an inactive add-on serves the snapshot as STATIC and suppresses further calls`() {
        every { client.findFlag("a") } returns true
        every { client.getAllFlags() } returns mapOf("a" to true)
        val calls = AtomicInteger()
        coEvery { client.evaluateAB(any(), any(), any()) } answers {
            calls.incrementAndGet()
            throw NexusAbAddonNotAvailableException()
        }
        val provider = NexusProvider(client)

        val first = provider.getBooleanEvaluation("a", false, targeted())
        assertEquals(true, first.value)
        assertEquals(Reason.STATIC.toString(), first.reason)
        assertNull(first.errorCode)
        assertEquals(1, calls.get())

        // Inside the window nothing is sent, for any user - the add-on is a project-level fact,
        // not a per-user one.
        provider.getBooleanEvaluation("a", false, targeted())
        provider.getBooleanEvaluation("a", false, targeted("user-2"))
        assertEquals(1, calls.get())
    }

    @Test
    fun `a switched-off environment serves the snapshot as STALE and holds further calls`() {
        every { client.findFlag("a") } returns true
        every { client.getAllFlags() } returns mapOf("a" to true)
        val calls = AtomicInteger()
        coEvery { client.evaluateAB(any(), any(), any()) } answers {
            calls.incrementAndGet()
            throw NexusEnvironmentDisabledException("evaluateAB")
        }
        val provider = NexusProvider(client)

        val first = provider.getBooleanEvaluation("a", false, targeted())
        assertEquals(true, first.value)
        assertEquals("STALE", first.reason)
        assertNull(first.errorCode)
        // A second identity inside the window must not call a switched-off environment.
        assertEquals("STALE", provider.getBooleanEvaluation("a", false, targeted("user-2")).reason)
        assertEquals(1, calls.get())
    }

    @Test
    fun `the suppression is a throttle, not a latch - it expires and any success clears it`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        var addonActive = false
        coEvery { client.evaluateAB(any(), any(), any()) } answers {
            if (addonActive) mapOf("a" to true) else throw NexusAbAddonNotAvailableException()
        }
        // A window short enough to elapse without the test sleeping on the real 5 minutes.
        val provider = NexusProvider(
            client,
            NexusProviderOptions(addonSuppression = 20.milliseconds),
        )

        provider.getBooleanEvaluation("a", false, targeted())
        addonActive = true
        Thread.sleep(40)

        val recovered = provider.getBooleanEvaluation("a", false, targeted())
        assertEquals(Reason.TARGETING_MATCH.toString(), recovered.reason)
        assertEquals(true, recovered.value)

        // Gone, not merely lapsed: a later evaluation for a new user reaches the backend
        // without waiting out another window.
        val other = provider.getBooleanEvaluation("a", false, targeted("user-2"))
        assertEquals(Reason.TARGETING_MATCH.toString(), other.reason)
    }

    // -------------------------------------------------------------------------
    // The memo
    // -------------------------------------------------------------------------

    @Test
    fun `a targeted result expires with the TTL`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        coEvery { client.evaluateAB(any(), any(), any()) } returns mapOf("a" to true)
        val provider = NexusProvider(client, NexusProviderOptions(targetingTtl = 20.milliseconds))

        provider.getBooleanEvaluation("a", false, targeted())
        Thread.sleep(40)
        provider.getBooleanEvaluation("a", false, targeted())

        coVerify(exactly = 2) { client.evaluateAB(any(), any(), any()) }
    }

    @Test
    fun `results are kept per targeting key`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        coEvery { client.evaluateAB(any(), any(), any()) } answers
            { mapOf("a" to (secondArg<String>() == "user-1")) }
        val provider = NexusProvider(client)

        assertEquals(true, provider.getBooleanEvaluation("a", false, targeted()).value)
        assertEquals(false, provider.getBooleanEvaluation("a", false, targeted("user-2")).value)
        coVerify(exactly = 2) { client.evaluateAB(any(), any(), any()) }
    }

    /**
     * A provider is an application-lifetime singleton, so an unbounded per-user memo is a
     * memory leak with a slow fuse. At the cap an entry is evicted, which is observable as the
     * evicted user needing a fresh call inside what would otherwise be its TTL.
     */
    @Test
    fun `the memo evicts at its cap instead of growing without bound`() {
        every { client.findFlag("a") } returns true
        every { client.getAllFlags() } returns mapOf("a" to true)
        coEvery { client.evaluateAB(any(), any(), any()) } returns mapOf("a" to true)
        val provider = NexusProvider(client, NexusProviderOptions(maxTargetingKeys = 1))

        provider.getBooleanEvaluation("a", false, targeted("user-1"))
        provider.getBooleanEvaluation("a", false, targeted("user-2"))
        // user-1 is gone even though its TTL has not elapsed, so this is a call, not a hit.
        val evicted = provider.getBooleanEvaluation("a", false, targeted("user-1"))

        assertEquals(Reason.TARGETING_MATCH.toString(), evicted.reason)
        coVerify(exactly = 3) { client.evaluateAB(any(), any(), any()) }
    }

    /**
     * The control for the test above: the same sequence under a cap that accommodates both
     * users must serve user-1 from the memo. Without this, an eviction test passes just as
     * happily against a memo that stores nothing at all.
     */
    @Test
    fun `both users are kept when the cap accommodates them`() {
        every { client.findFlag("a") } returns true
        every { client.getAllFlags() } returns mapOf("a" to true)
        coEvery { client.evaluateAB(any(), any(), any()) } returns mapOf("a" to true)
        val provider = NexusProvider(client, NexusProviderOptions(maxTargetingKeys = 2))

        provider.getBooleanEvaluation("a", false, targeted("user-1"))
        provider.getBooleanEvaluation("a", false, targeted("user-2"))
        val revisited = provider.getBooleanEvaluation("a", false, targeted("user-1"))

        assertEquals(Reason.CACHED.toString(), revisited.reason)
        coVerify(exactly = 2) { client.evaluateAB(any(), any(), any()) }
    }

    /**
     * Eight threads evaluate for one user at once while the first request is still in flight.
     * Without the in-flight guard each one starts its own request.
     */
    @Test
    fun `concurrent evaluations for one targeting key make a single request`() {
        every { client.findFlag("a") } returns false
        every { client.getAllFlags() } returns mapOf("a" to false)
        val gate = CountDownLatch(1)
        val calls = AtomicInteger()
        coEvery { client.evaluateAB(any(), any(), any()) } answers {
            calls.incrementAndGet()
            gate.await(5, TimeUnit.SECONDS)
            mapOf("a" to true)
        }
        val provider = NexusProvider(client)
        val threads = 8
        val ready = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)

        try {
            val futures = (0 until threads).map {
                pool.submit<Boolean> {
                    ready.countDown()
                    provider.getBooleanEvaluation("a", false, targeted()).value
                }
            }
            ready.await(5, TimeUnit.SECONDS)
            // Give every thread a moment to reach the memo before the request completes.
            Thread.sleep(50)
            gate.countDown()
            assertTrue(futures.all { it.get(5, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, calls.get())
    }

    // -------------------------------------------------------------------------
    // Options
    // -------------------------------------------------------------------------

    @Test
    fun `an unusable option is rejected at construction, not at the first evaluation`() {
        assertFailsWith<IllegalArgumentException> {
            NexusProviderOptions(targetingTtl = 0.seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            NexusProviderOptions(targetingTtl = (-1).seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            NexusProviderOptions(maxTargetingKeys = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            NexusProviderOptions(addonSuppression = (-1).minutes)
        }
    }

    @Test
    fun `the defaults are the documented ones`() {
        val options = NexusProviderOptions()
        assertEquals(30.seconds, options.targetingTtl)
        assertEquals(10_000, options.maxTargetingKeys)
        assertEquals(5.minutes, options.addonSuppression)
    }
}
