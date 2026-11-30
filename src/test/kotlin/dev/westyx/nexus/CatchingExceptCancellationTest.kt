package dev.westyx.nexus

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The metadata probes and the quarantine-body read route their failures through
 * [catchingExceptCancellation]; a plain `runCatching` there would swallow a
 * [CancellationException] and leave a cancelled coroutine running.
 */
class CatchingExceptCancellationTest {

    @Test
    fun `a non-cancellation failure yields null`() = runTest {
        assertNull(catchingExceptCancellation<Int> { error("boom") })
    }

    @Test
    fun `a successful block returns its value`() = runTest {
        assertEquals(7, catchingExceptCancellation { 7 })
    }

    @Test
    fun `a CancellationException propagates rather than being swallowed`() = runTest {
        assertFailsWith<CancellationException> {
            catchingExceptCancellation<Int> { throw CancellationException("cancelled") }
        }
    }

    @Test
    fun `cancelling a coroutine mid-block cancels it, not returns null`() = runTest {
        val deferred = async {
            catchingExceptCancellation {
                delay(Long.MAX_VALUE) // suspends until cancelled
                "unreachable"
            }
        }
        deferred.cancel()
        assertTrue(deferred.isCancelled, "the block's cancellation must cancel the coroutine")
    }
}
